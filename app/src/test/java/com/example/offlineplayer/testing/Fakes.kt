package com.example.offlineplayer.testing

import com.example.offlineplayer.data.*
import com.example.offlineplayer.media.Operation
import com.example.offlineplayer.network.ObjectsResponse
import kotlinx.coroutines.*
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
    private val visibleRows = MutableStateFlow(initial)
    private var inTransaction = false
    private fun publishRows() {
        if (inTransaction) return
        val hidden = journal.values.filter { it.status == "offer" }.map { it.uid }.toSet()
        visibleRows.value = state.value.filterNot { it.id.toString() in hidden }
    }
    val journal = mutableMapOf<String, Operation>()
    var beforeCommit: suspend () -> Unit = {}
    override suspend fun operation(token: String) = journal[token]
    override suspend fun record(op: Operation) { journal[op.token] = op }
    override suspend fun forget(token: String) { journal.remove(token) }
    override suspend fun pending() = journal.values.filterNot { it.status in listOf("counter","done","marker") }.sortedBy { it.version }
    override suspend fun <T> transaction(block: suspend () -> T): T {
        val old = journal.toMap()
        val rows = state.value
        inTransaction = true
        return try { block().also { beforeCommit() } }
        catch (t: Throwable) {
            state.value = rows
            journal.clear()
            journal.putAll(old)
            throw t
        } finally {
            inTransaction = false
            publishRows()
        }
    }

    /** Что сейчас «на диске» — для проверок из тестов. */
    val items: List<SavedMedia> get() = state.value

    override fun observeAll(): Flow<List<SavedMedia>> = visibleRows

    override suspend fun loadAll(): List<SavedMedia> = state.value

    override suspend fun get(id: UUID): SavedMedia? = state.value.firstOrNull { it.id == id }

    override suspend fun saveAll(items: List<SavedMedia>) {
        state.value = items
        publishRows()
    }

    override suspend fun put(media: SavedMedia) {
        state.update { list -> list.filterNot { it.id == media.id } + media }
        publishRows()
    }

    override suspend fun delete(id: UUID): Boolean {
        val had = state.value.any { it.id == id }
        state.update { list -> list.filterNot { it.id == id } }
        publishRows()
        return had
    }
}

/**
 * Сервер в памяти с той же логикой PATCH, что у настоящего: объекты, которых нет в запросе,
 * удаляются; при совпадении id побеждает версия с бо́льшим changed_at, при равенстве — серверная.
 */
class FakeMediaApi(var serverObjects: List<StorageObjectDto> = emptyList()) : MediaApi {
    val calls = mutableListOf<String>()
    var afterGet: suspend () -> Unit = {}
    var afterPatch: suspend () -> Unit = {}
    var beforePatch: suspend () -> Unit = {}
    var failSync = false
    var syncDelayMillis = 0L
    /** Сколько ближайших PATCH отклонить как «ревизия устарела». */
    var outdatedRevisions = 0
    /** Что «другое устройство» успеет записать на сервер, когда PATCH отклонён. */
    var otherDeviceWrites: List<StorageObjectDto> = emptyList()
    /** Что клиент отправил последним PATCH. */
    var lastSent: List<StorageObjectDto> = emptyList()

    override suspend fun fetchAll(): ObjectsResponse {
        calls += "fetchAll"
        if (failSync) throw IOException("offline")
        val response = ObjectsResponse(serverObjects, calls.size.toLong())
        afterGet()
        return response
    }

    override suspend fun sync(objects: List<StorageObjectDto>, revision: Long): ObjectsResponse {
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
        afterPatch()
        return ObjectsResponse(serverObjects, calls.size.toLong())
    }
}

/**
 * Репозиторий в памяти для тестов ViewModel. n-е обновление ждёт [refreshDelays][n] мс
 * и падает, если [failRefresh]. [cancelledRefreshes] считает обновления, прерванные отменой.
 */
class FakeMediaRepository(initial: List<SavedMedia> = emptyList()) : MediaRepository {
    val items = MutableStateFlow(initial)
    override val work = MutableStateFlow<List<Operation>>(emptyList())
    override val syncState = MutableStateFlow<SyncState>(SyncState.Idle)
    private val deleted = mutableMapOf<String, SavedMedia>()
    var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override fun submit(intent: Intent): Deferred<Unit> = scope.async {
        when (intent) {
            Intent.Refresh -> refreshFromBackend()
            is Intent.Create -> {
                save(intent.item)
                start(Attempt(intent.item.id, intent.item.generation, UUID.randomUUID().toString()))
            }
            is Intent.Edit -> {
                val current = getMedia(intent.fields.id) ?: throw Conflict()
                val changed = intent.fields.apply(current)
                if (current.sameSource(changed)) save(changed) else {
                    val item = changed.copy(generation = current.generation + 1,
                        downloadStatus = DownloadStatus.Queued, localFileName = null)
                    save(item)
                    work.value += Operation("clean", "clean", 0, current.id.toString(), current.generation,
                        payload = current.localFileName)
                    start(Attempt(item.id, item.generation, UUID.randomUUID().toString()))
                }
            }
            is Intent.Delete -> {
                val item = getMedia(intent.id) ?: throw Conflict()
                delete(intent.id)
                deleted[intent.token] = item
                work.value += Operation(intent.token, "offer", 1, item.id.toString())
            }
            is Intent.Restore -> {
                save(deleted.getValue(intent.token))
                work.value = work.value.filterNot { it.token == intent.token }
            }
            is Intent.Start -> start(intent.attempt)
            is Intent.Pause -> finish(intent.attempt, DownloadStatus.Queued, null)
            is Intent.Resolve, is Intent.Expire -> Unit
        }
    }
    private fun start(a: Attempt) {
        work.value += Operation("download:${a.id}", "waiting", 0, a.id.toString(), a.generation, payload = a.token)
    }
    override suspend fun begin(attempt: Attempt): SavedMedia? {
        val item = getMedia(attempt.id) ?: return null
        work.value = work.value.map { if (it.payload == attempt.token) it.copy(status = "running") else it }
        updateDownload(item.id, DownloadStatus.Downloading, null)
        return item
    }
    override suspend fun finish(attempt: Attempt, status: DownloadStatus, file: String?) {
        if (work.value.none { it.payload == attempt.token }) return
        work.value = work.value.filterNot { it.payload == attempt.token }
        updateDownload(attempt.id, status, file)
    }
    override suspend fun canRemove(task: Operation) = task in work.value && items.value.none { it.localFileName == task.payload }
    override suspend fun cleaned(task: Operation) { work.value -= task }
    override suspend fun open(session: Session) = requireNotNull(getMedia(session.id))
    override suspend fun checkpoint(event: Checkpoint) {
        checkpoint(event.session.id, event.session.file, event.seconds, event.duration)
    }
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

    var failSubscription = false
    override fun observeLibrary(): Flow<List<SavedMedia>> = kotlinx.coroutines.flow.flow {
        if (failSubscription) {
            failSubscription = false
            throw IOException("read failed")
        }
        items.collect { emit(it) }
    }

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
    var checkGate: CompletableDeferred<Unit>? = null
    var infoFailure: Throwable? = null

    override suspend fun fetchInfo(url: String): RemoteVideoInfo {
        checkedUrls += url
        checkGate?.await()
        infoFailure?.let { throw it }
        return info ?: throw VideoNotFoundException("Ролик не найден")
    }

    override suspend fun download(
        attempt: Attempt,
        url: String,
        audioOnly: Boolean,
        onProgress: (Int) -> Unit
    ): String {
        val id = attempt.id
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
