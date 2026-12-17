package com.example.offlineplayer.testing

import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.download.RemoteVideoInfo
import com.example.offlineplayer.download.VideoDownloader
import com.example.offlineplayer.download.VideoNotFoundException
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.CompletableDeferred
import com.example.offlineplayer.network.MediaApi
import com.example.offlineplayer.network.OutdatedRevisionException
import com.example.offlineplayer.network.StorageObjectDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.UUID

fun media(title: String, downloadedAtMillis: Long = 1_000) = SavedMedia(
    url = URI.create("https://youtu.be/$title"),
    title = title,
    downloadedAt = Instant.ofEpochMilli(downloadedAtMillis)
)

/**
 * Кэш медиатеки в памяти: то же хранилище, что в приложении даёт база, но без неё.
 * Один экземпляр переживает пересоздание репозитория — как база переживает перезапуск.
 */
class FakeMediaCache(initial: List<SavedMedia> = emptyList()) : MediaCache {
    private val state = MutableStateFlow(initial)

    /** Что сейчас «на диске» — для проверок из тестов. */
    val items: List<SavedMedia> get() = state.value

    override fun observeAll(): Flow<List<SavedMedia>> = state

    override suspend fun loadAll(): List<SavedMedia> = state.value

    override suspend fun get(id: UUID): SavedMedia? = state.value.firstOrNull { it.id == id }

    override suspend fun saveAll(items: List<SavedMedia>) {
        state.value = items
    }

    override suspend fun put(media: SavedMedia) {
        state.update { list -> list.filterNot { it.id == media.id } + media }
    }

    override suspend fun delete(id: UUID): Boolean {
        val had = state.value.any { it.id == id }
        state.update { list -> list.filterNot { it.id == id } }
        return had
    }
}

/**
 * Сервер в памяти с той же логикой PATCH, что у настоящего: объекты, которых нет в запросе,
 * удаляются; при совпадении id побеждает версия с бо́льшим changed_at, при равенстве — серверная.
 */
class FakeMediaApi(var serverObjects: List<StorageObjectDto> = emptyList()) : MediaApi {
    val calls = mutableListOf<String>()
    var beforePatch: suspend () -> Unit = {}
    var failSync = false
    var syncDelayMillis = 0L
    /** Сколько ближайших PATCH отклонить как «ревизия устарела». */
    var outdatedRevisions = 0
    /** Что «другое устройство» успеет записать на сервер, когда PATCH отклонён. */
    var otherDeviceWrites: List<StorageObjectDto> = emptyList()
    /** Что клиент отправил последним PATCH. */
    var lastSent: List<StorageObjectDto> = emptyList()

    override suspend fun fetchAll(): List<StorageObjectDto> {
        calls += "fetchAll"
        if (failSync) throw IOException("offline")
        return serverObjects
    }

    override suspend fun sync(objects: List<StorageObjectDto>): List<StorageObjectDto> {
        calls += "sync"
        beforePatch()
        delay(syncDelayMillis)
        if (failSync) throw IOException("offline")
        if (outdatedRevisions > 0) {
            outdatedRevisions--
            serverObjects = serverObjects + otherDeviceWrites
            throw OutdatedRevisionException()
        }
        lastSent = objects
        val serverById = serverObjects.associateBy { it.id }
        serverObjects = objects.map { client ->
            serverById[client.id]?.takeIf { it.changedAt >= client.changedAt } ?: client
        }
        return serverObjects
    }
}

/**
 * Репозиторий в памяти для тестов ViewModel. n-е обновление ждёт [refreshDelays][n] мс
 * и падает, если [failRefresh]. [cancelledRefreshes] считает обновления, прерванные отменой.
 */
class FakeMediaRepository(initial: List<SavedMedia> = emptyList()) : MediaRepository {
    val items = MutableStateFlow(initial)
    var refreshDelays: List<Long> = emptyList()
    var failRefresh = false
    var failDelete = false
    var failSave = false
    var failGetMedia = false
    var saveCalls = 0
    var cancelledRefreshes = 0
    private var refreshCalls = 0

    private val syncErrorChannel = Channel<IOException>(Channel.BUFFERED)
    override val syncErrors: Flow<IOException> = syncErrorChannel.receiveAsFlow()

    /** Имитирует ошибку фоновой синхронизации. */
    suspend fun failBackgroundSync(e: IOException) = syncErrorChannel.send(e)

    override fun observeLibrary(): Flow<List<SavedMedia>> = items

    override suspend fun getMedia(id: UUID): SavedMedia? {
        if (failGetMedia) throw IOException("disk failed")
        return items.value.firstOrNull { it.id == id }
    }

    override suspend fun save(media: SavedMedia) {
        saveCalls++
        if (failSave) throw IOException("disk full")
        items.update { list -> list.filterNot { it.id == media.id } + media }
    }

    override suspend fun updateDownload(id: UUID, status: DownloadStatus, localFileName: String?) {
        items.update { list ->
            list.map { media ->
                if (media.id == id) media.copy(downloadStatus = status, localFileName = localFileName) else media
            }
        }
    }

    override suspend fun checkpoint(id: UUID, fileName: String, seconds: Int, duration: Int?) {
        items.update { list ->
            list.map { media ->
                if (media.id == id && media.localFileName == fileName) {
                    media.copy(position = media.position.copy(
                        progressSeconds = seconds, durationSeconds = duration ?: media.position.durationSeconds
                    ))
                } else media
            }
        }
    }

    override suspend fun delete(id: UUID) {
        if (failDelete) throw IOException("disk")
        items.update { list -> list.filterNot { it.id == id } }
    }

    override suspend fun refreshFromBackend() {
        val call = refreshCalls++
        try {
            delay(refreshDelays.getOrElse(call) { 0 })
        } catch (e: CancellationException) {
            cancelledRefreshes++
            throw e
        }
        if (failRefresh) throw IOException("offline")
    }
}

/**
 * Загрузчик, который ничего не качает: загрузка останавливается внутри [download], пока тест
 * сам её не завершит ([finish], [fail]) — так проверяется, что в один момент идёт ровно одна.
 */
class FakeVideoDownloader : VideoDownloader {
    /** Чем закончится текущая загрузка записи. Новый вызов [download] ставит новое ожидание. */
    private val results = mutableMapOf<UUID, CompletableDeferred<String>>()
    private val progressSinks = mutableMapOf<UUID, (Int) -> Unit>()

    val startedIds = mutableListOf<UUID>()
    /** Чьи загрузки отменили: пауза, удаление карточки или смерть области корутин. */
    val canceledIds = mutableListOf<UUID>()
    /** Какой записи заказали только звук. */
    val audioOnlyById = mutableMapOf<UUID, Boolean>()
    var updateCalls = 0
    /** Какие ссылки проверяли — по порядку. */
    val checkedUrls = mutableListOf<String>()
    /** Что вернёт [fetchInfo]; null — ролик не найден. */
    var info: RemoteVideoInfo? = RemoteVideoInfo(title = "Ролик", durationSeconds = 60)
    /** Чем [fetchInfo] сломается вместо ответа — так ведёт себя чужой процесс под нами. */
    var infoFailure: Throwable? = null

    override suspend fun fetchInfo(url: String): RemoteVideoInfo {
        checkedUrls += url
        infoFailure?.let { throw it }
        return info ?: throw VideoNotFoundException("Ролик не найден")
    }

    override suspend fun download(
        id: UUID,
        url: String,
        audioOnly: Boolean,
        onProgress: (Int) -> Unit
    ): String {
        startedIds += id
        audioOnlyById[id] = audioOnly
        progressSinks[id] = onProgress
        val result = CompletableDeferred<String>()
        results[id] = result
        try {
            return result.await()
        } catch (e: CancellationException) {
            // Настоящий клиент на отмене убивает процесс yt-dlp; здесь достаточно это заметить.
            canceledIds += id
            throw e
        }
    }

    /** Если задано, [updateTools] ждёт, пока тест его не отпустит: обновление идёт небыстро. */
    var updateGate: CompletableDeferred<Unit>? = null

    override suspend fun updateTools() {
        updateCalls++
        updateGate?.await()
    }

    /** Загрузка удалась и дала файл [fileName]. */
    fun finish(id: UUID, fileName: String) {
        results.getValue(id).complete(fileName)
    }

    /** Загрузка сорвалась понятной ошибкой. */
    fun fail(id: UUID, error: IOException) {
        results.getValue(id).completeExceptionally(error)
    }

    /** Загрузчик сломался непредвиденно — так ведёт себя чужой процесс под нами. */
    fun crash(id: UUID, error: RuntimeException) {
        results.getValue(id).completeExceptionally(error)
    }

    /** Загрузчик сообщил проценты — как сделал бы yt-dlp по ходу работы. */
    fun reportProgress(id: UUID, percent: Int) {
        progressSinks.getValue(id)(percent)
    }
}
