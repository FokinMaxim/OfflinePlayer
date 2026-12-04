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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onStart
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
 * Локальные правки: под [writeMutex] сначала меняется кэш, потом публикуется новая версия
 * списка ([library]). Так подписчики никогда не видят того, чего нет на диске.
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

    /** null — кэш ещё не прочитан. */
    private val library = MutableStateFlow<List<SavedMedia>?>(null)
    private val writeMutex = Mutex()
    private val syncMutex = Mutex()

    // Растёт при каждой локальной правке; трогается только под [writeMutex].
    private var localVersion = 0L

    private val _syncErrors = Channel<IOException>(Channel.BUFFERED)
    override val syncErrors: Flow<IOException> = _syncErrors.receiveAsFlow()

    // Первый подписчик запускает чтение кэша; пока оно идёт, подписчики ничего не получают.
    override fun observeLibrary(): Flow<List<SavedMedia>> =
        library.onStart { ensureLoaded() }.filterNotNull()

    override suspend fun getMedia(id: UUID): SavedMedia? = cache.get(id)

    override suspend fun save(media: SavedMedia) {
        changeLocally { list ->
            // Время правки ставит репозиторий: по нему сервер решит, чья версия новее.
            val previous = list.firstOrNull { it.id == media.id }
            val stamped = media.copy(changedAt = nextChangeTime(previous))
            cache.put(stamped)
            pendingDeletions.remove(setOf(stamped.id.toString()))   // «Отменить» после удаления
            list.filterNot { it.id == stamped.id } + stamped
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
            ensureLoaded()
            val list = library.value.orEmpty()
            val media = list.firstOrNull { it.id == id } ?: return@withLock
            val updated = media.copy(downloadStatus = status, localFileName = localFileName)
            cache.put(updated)
            library.value = list.filterNot { it.id == id } + updated
            // localVersion не трогаем: ответ сервера эти поля не перетирает (applyServerList
            // подставляет местные), и отбрасывать из-за смены статуса целую синхронизацию незачем.
        }
    }

    override suspend fun delete(id: UUID) {
        changeLocally { list ->
            cache.delete(id)
            pendingDeletions.add(id.toString())
            list.filterNot { it.id == id }
        }
        requestSync()
    }

    override suspend fun refreshFromBackend() = sync()

    /** Локальная правка: кэш, затем новая версия списка — под одним замком. */
    private suspend fun changeLocally(change: suspend (List<SavedMedia>) -> List<SavedMedia>) {
        writeMutex.withLock {
            ensureLoaded()
            library.value = change(library.value.orEmpty())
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
        ensureLoaded()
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
        val (snapshot, snapshotVersion) = writeMutex.withLock { library.value.orEmpty() to localVersion }
        val deviceId = deviceIdStore.get()

        val localIds = snapshot.mapTo(HashSet()) { it.id.toString() }
        val keptFromServer = remote.filter { it.id !in localIds && it.id !in deleted }
        val result = api.sync(snapshot.map { it.toStorageObject(deviceId) } + keptFromServer)

        pendingDeletions.remove(deleted)                                         // сервер их удалил
        applyServerList(result.mapNotNull { it.toSavedMediaOrNull() }, snapshotVersion)
    }

    /** «Верим серверу»: заменяет кэш его списком, если с момента отправки не было локальных правок. */
    private suspend fun applyServerList(remote: List<SavedMedia>, snapshotVersion: Long) {
        writeMutex.withLock {
            if (localVersion != snapshotVersion) {
                log.info("sync: local changes during request, result skipped")
                return
            }
            val localById = library.value.orEmpty().associateBy { it.id }
            // Статус загрузки и скачанный файл — свойства этого телефона: на сервер они не уходят,
            // и ответ сервера их не знает. Сохраняем свои, иначе синхронизация «забудет» файл.
            val merged = remote.map { media ->
                localById[media.id]?.let {
                    media.copy(downloadStatus = it.downloadStatus, localFileName = it.localFileName)
                } ?: media
            }
            cache.saveAll(merged)
            library.value = merged
            log.info("sync: {} records after merge", merged.size)
        }
    }

    /** Читает кэш в [library], если это ещё не сделано. Безопасно звать из многих корутин сразу. */
    private suspend fun ensureLoaded() {
        if (library.value != null) return
        val items = cache.loadAll()
        // Пока шло чтение, команда под writeMutex могла уже заполнить список — её версия свежее.
        library.compareAndSet(expect = null, update = items)
    }
}
