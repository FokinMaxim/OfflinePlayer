package com.example.offlineplayer.data

import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.network.MediaApi
import com.example.offlineplayer.network.OutdatedRevisionException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Instant
import java.util.UUID

/** Сколько раз пробовать синхронизацию, если ревизия устаревает между GET и PATCH. */
private const val MAX_SYNC_ATTEMPTS = 3

/**
 * Репозиторий поверх кэша и сервера.
 *
 * Своей копии списка репозиторий не держит: источник правды — кэш, он же и рассылает новую
 * выдачу подписчикам после каждой записи. Поэтому подписчики никогда не видят того, чего нет
 * на диске. [writeMutex] остался ради [localVersion] и ради того, чтобы «прочитать-изменить-
 * записать» в [updateDownload] не разъехалось с одновременной правкой.
 *
 * Синхронизация (PATCH, «верим серверу»). PATCH удаляет на сервере всё, чего нет в запросе,
 * поэтому запрос собирается из свежего списка сервера:
 * 1. GET — что сейчас на сервере (и его ревизия);
 * 2. отправляем свои записи + записи сервера, которых у нас нет и которые мы не удаляли
 *    ([pendingDeletions]): их добавили на другом устройстве, или это объекты другого приложения;
 * 3. сервер сливает версии по времени изменения, его ответом заменяется кэш.
 * Если между GET и PATCH данные изменили с другого устройства (устаревшая ревизия) —
 * цикл повторяется с новыми данными.
 *
 * Синхронизации идут строго по одной ([syncMutex]). Пока шёл запрос, пользователь мог
 * что-то поменять — тогда ответ сервера устарел, его не применяем: правка уже запросила
 * следующую синхронизацию, она и отправит свежий список.
 *
 * После [save] и [delete] синхронизация запускается в [syncScope] — области уровня приложения,
 * а не экрана: редактор закрывается сразу после записи на диск, а отправка на сервер
 * переживает его закрытие.
 *
 * Компонент:
 * - Вход: вызовы [MediaRepository].
 * - Выход: [observeLibrary], [syncErrors]; запросы через [api]; [IOException] от диска или сети.
 * - Конфигурация: нет.
 * - Зависимости: [cache], [api], [deviceIdStore], [pendingDeletions], [clock], [syncScope].
 */
class DefaultMediaRepository(
    private val cache: MediaCache,
    private val api: MediaApi,
    private val deviceIdStore: DeviceIdStore,
    private val pendingDeletions: PendingDeletions,
    private val clock: () -> Instant,
    private val syncScope: CoroutineScope
) : MediaRepository {

    private val log = LoggerFactory.getLogger(DefaultMediaRepository::class.java)

    private val writeMutex = Mutex()
    private val syncMutex = Mutex()

    // Растёт при каждой локальной правке; трогается только под [writeMutex].
    private var localVersion = 0L

    private val _syncErrors = Channel<IOException>(Channel.BUFFERED)
    override val syncErrors: Flow<IOException> = _syncErrors.receiveAsFlow()

    override fun observeLibrary(): Flow<List<SavedMedia>> = cache.observeAll()

    override suspend fun getMedia(id: UUID): SavedMedia? = cache.get(id)

    override suspend fun save(media: SavedMedia) {
        changeLocally {
            // Время правки ставит репозиторий: по нему сервер решит, чья версия новее.
            val previous = cache.get(media.id)
            // Пока редактор был открыт, фоновый плеер мог сохранить новую позицию.
            val position = previous?.takeIf { it.url == media.url }?.position ?: media.position
            cache.put(media.copy(position = position, changedAt = nextChangeTime(previous)))
            pendingDeletions.remove(setOf(media.id.toString()))     // «Отменить» после удаления
        }
        requestSync()
    }

    /**
     * Сервер сравнивает время в целых секундах, и при равенстве побеждает его версия.
     * Две правки за одну секунду дали бы одинаковое время — и вторая проиграла бы первой,
     * уже отправленной. Поэтому новое время всегда хотя бы на секунду позже предыдущего.
     */
    private fun nextChangeTime(previous: SavedMedia?): Instant {
        val now = clock()
        val previousSecond = previous?.changedAt?.epochSecond ?: return now
        return maxOf(now, Instant.ofEpochSecond(previousSecond + 1))
    }

    override suspend fun updateDownload(id: UUID, status: DownloadStatus, localFileName: String?) {
        writeMutex.withLock {
            val media = cache.get(id) ?: return@withLock
            cache.put(media.copy(downloadStatus = status, localFileName = localFileName))
            // localVersion не трогаем: ответ сервера эти поля не перетирает (applyServerList
            // подставляет местные), и отбрасывать из-за смены статуса целую синхронизацию незачем.
        }
    }

    /** Записываем позицию в Room; на сервер она уйдёт при очередной обычной синхронизации. */
    override suspend fun checkpoint(id: UUID, fileName: String, seconds: Int, duration: Int?) {
        writeMutex.withLock {
            val current = cache.get(id) ?: return
            if (current.localFileName != fileName) return
            val position = current.position.copy(progressSeconds = seconds, durationSeconds = duration ?: current.position.durationSeconds)
            if (position == current.position) return
            cache.put(current.copy(position = position, changedAt = nextChangeTime(current)))
        }
    }

    override suspend fun delete(id: UUID) {
        changeLocally {
            cache.delete(id)
            pendingDeletions.add(id.toString())
        }
        requestSync()
    }

    override suspend fun refreshFromBackend() = sync()

    /** Локальная правка кэша: под замком и со счётчиком, по которому синхронизация поймёт гонку. */
    private suspend fun changeLocally(change: suspend () -> Unit) {
        writeMutex.withLock {
            change()
            localVersion++
        }
    }

    /** Синхронизация в фоне; ошибка — в [syncErrors]. Отмена не ловится и не считается ошибкой. */
    private fun requestSync() {
        syncScope.launch(CoroutineName("sync-library")) {
            try {
                sync()
            } catch (e: IOException) {
                log.warn("background sync failed", e)
                _syncErrors.send(e)
            }
        }
    }

    private suspend fun sync() = syncMutex.withLock {
        for (attempt in 1..MAX_SYNC_ATTEMPTS) {
            try {
                syncOnce()
                return@withLock
            } catch (e: OutdatedRevisionException) {
                // Между GET и PATCH данные изменили с другого устройства: собираем запрос заново.
                if (attempt == MAX_SYNC_ATTEMPTS) throw e
                log.info("sync: revision outdated, attempt {} of {}", attempt + 1, MAX_SYNC_ATTEMPTS)
            }
        }
    }

    /** GET → собрать полный набор → PATCH → применить ответ. Вызывать под [syncMutex]. */
    private suspend fun syncOnce() {
        val remote = api.fetchAll()
        val deleted = pendingDeletions.all()
        val (snapshot, snapshotVersion) = writeMutex.withLock { cache.loadAll() to localVersion }
        val deviceId = deviceIdStore.get()

        val localIds = snapshot.mapTo(HashSet()) { it.id.toString() }
        val keptFromServer = remote.filter { it.id !in localIds && it.id !in deleted }
        val result = api.sync(snapshot.map { it.toStorageObject(deviceId) } + keptFromServer)

        pendingDeletions.remove(deleted)                                         // сервер их удалил
        applyServerList(result.mapNotNull { it.toSavedMediaOrNull() }, snapshot.associateBy { it.id }, snapshotVersion)
    }

    /** «Верим серверу»: заменяет кэш его списком, если с момента отправки не было локальных правок. */
    private suspend fun applyServerList(remote: List<SavedMedia>, sent: Map<UUID, SavedMedia>, snapshotVersion: Long) {
        writeMutex.withLock {
            if (localVersion != snapshotVersion) {
                log.info("sync: local changes during request, result skipped")
                return
            }
            val localById = cache.loadAll().associateBy { it.id }
            // Статус загрузки и скачанный файл — свойства этого телефона: на сервер они не уходят,
            // и ответ сервера их не знает. Сохраняем свои, иначе синхронизация «забудет» файл.
            val merged = remote.map { media ->
                localById[media.id]?.let {
                    // Сохранение позиции во время PATCH не отменяет обновления других карточек.
                    val moved = it.url == media.url && it.position != sent[it.id]?.position
                    media.copy(
                        downloadStatus = it.downloadStatus,
                        localFileName = it.localFileName,
                        position = if (moved) it.position else media.position,
                        changedAt = if (moved) maxOf(it.changedAt, media.changedAt.plusSeconds(1)) else media.changedAt
                    )
                } ?: media
            }
            cache.saveAll(merged)
            log.info("sync: {} records after merge", merged.size)
        }
    }
}
