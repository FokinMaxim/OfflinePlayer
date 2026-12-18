package com.example.offlineplayer.download

import com.example.offlineplayer.data.*
import com.example.offlineplayer.media.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.UUID

data class ActiveDownload(val id: UUID, val title: String, val percent: Int)
enum class Protection { Idle, Starting, Foreground, Denied, TimedOut }

/**
 * Компонент. Вход — устойчивые заявки Room и команды списка. Выход — события конкретной попытки.
 * Конфигурация — один процесс. Зависимости — репозиторий, загрузчик, файлы и служба.
 * collectLatest дожидается остановки старого процесса до запуска следующего.
 */
class MediaDownloads(
    private val repository: MediaRepository,
    private val downloader: VideoDownloader,
    private val files: DownloadFiles,
    private val scope: CoroutineScope,
    private val onWork: () -> Unit,
    private val requireForeground: Boolean = false,
    private val release: suspend (UUID, Long) -> Unit = { _, _ -> }
) {
    private val log = LoggerFactory.getLogger(MediaDownloads::class.java)
    private val desired = mutableMapOf<UUID, Pair<String, Attempt?>>()
    private val requests = repository.work.map { tasks ->
        tasks.filter { it.status == "waiting" || it.status == "running" }.map { it.attempt() }
    }.distinctUntilChanged()
    private val running = MutableStateFlow<Attempt?>(null)
    private val _progress = MutableStateFlow<Map<UUID, Int>>(emptyMap())
    val progress = _progress.asStateFlow()
    private val _active = MutableStateFlow<ActiveDownload?>(null)
    val active = _active.asStateFlow()
    private var updated = false
    private val service = MutableStateFlow(Protection.Idle)
    private val refused = MutableStateFlow<Set<Attempt>>(emptySet())
    val protection = service.asStateFlow()
    private val messages = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    val errors = messages.receiveAsFlow()
    val busy = combine(requests, running) { list, active -> list.isNotEmpty() || active != null }
        .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        scope.launch(CoroutineName("download-worker")) {
            combine(requests, protection, refused) { list, state, rejected ->
                if (state == Protection.Foreground) list.firstOrNull { it !in rejected } else null
            }.distinctUntilChanged().collectLatest { a ->
                if (a == null) return@collectLatest
                running.value = a
                try {
                    run(a)
                } finally {
                    running.value = null
                    _active.value = null
                    _progress.value = emptyMap()
                }
            }
        }
        scope.launch(CoroutineName("download-service")) {
            // Если B пришла, пока отказанные заявки A ещё снимаются в Room, busy
            // может остаться true. Для B всё равно нужно новое подтверждение службы.
            combine(busy, requests, running, refused) { active, list, attempt, rejected ->
                if (active && (list.any { it !in rejected } || (attempt != null && attempt !in rejected)))
                    rejected else null
            }.distinctUntilChanged().collectLatest { demand ->
                if (demand == null) {
                    if (service.value == Protection.Foreground || service.value == Protection.Starting)
                        service.value = Protection.Idle
                    return@collectLatest
                }
                service.value = Protection.Starting
                try {
                    onWork()
                    if (!requireForeground) foreground()
                    if (withTimeoutOrNull(10_000) { protection.first { it != Protection.Starting } } == null)
                        timedOut()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    log.warn("Запуск службы отклонён", e)
                    denied()
                }
            }
        }
        scope.launch(CoroutineName("file-removal")) {
            repository.work.collect { tasks ->
                for (task in tasks.filter { it.status == "clean" || it.status == "orphan" }) {
                    try {
                        running.first { it?.id != task.id || it.generation != task.generation }
                        if (!repository.canRemove(task)) continue
                        if (task.status == "clean") release(task.id, task.generation)
                        files.delete(task.payload, task.id, task.generation, task.status == "clean")
                        repository.cleaned(task)
                    } catch (e: IOException) {
                        log.warn("Не удалось удалить файл, повтор при следующем запуске", e)
                    }
                }
            }
        }
    }

    private fun requested(id: UUID): Attempt? {
        desired[id]?.let { return it.second }
        return repository.work.value.firstOrNull { it.token == "download:$id" }?.attempt()
    }

    fun toggle(media: SavedMedia) {
        if (requested(media.id) != null) stop(media.id) else enqueue(media)
    }

    fun enqueue(media: SavedMedia) {
        if (media.downloadStatus == DownloadStatus.Completed || requested(media.id) != null) return
        val attempt = Attempt(media.id, media.generation, UUID.randomUUID().toString())
        dispatch(attempt, true)
    }

    fun stop(id: UUID) { requested(id)?.let { dispatch(it, false) } }

    fun stopAll() {
        (repository.work.value.filter { it.status in listOf("waiting","running") }.map { it.id } +
            desired.keys).distinct().forEach(::stop)
    }

    fun foreground() {
        service.compareAndSet(Protection.Starting, Protection.Foreground)
    }

    fun denied() = suspendQueue(Protection.Denied)
    fun timedOut() = suspendQueue(Protection.TimedOut)

    private fun suspendQueue(reason: Protection) {
        service.value = reason
        messages.trySend("Служба загрузки недоступна. Возобновите скачивание вручную")
        val attempts = repository.work.value.filter { it.status == "running" || it.status == "waiting" }
        refused.value = attempts.map { it.attempt() }.toSet()
        scope.launch(CoroutineName("stop-unprotected-downloads")) {
            for (op in attempts) {
                try { repository.finish(op.attempt(), DownloadStatus.Queued, null) }
                catch (e: IOException) { log.warn("Не удалось приостановить загрузку", e) }
            }
        }
    }

    private fun dispatch(attempt: Attempt, start: Boolean) {
        val key = UUID.randomUUID().toString()
        desired[attempt.id] = key to attempt.takeIf { start }
        val receipt = repository.submit(if (start) Intent.Start(attempt) else Intent.Pause(attempt))
        scope.launch(CoroutineName("download-receipt")) {
            try { receipt.await() }
            catch (e: IOException) { messages.trySend(e.message ?: "Заявка не принята") }
            finally { if (desired[attempt.id]?.first == key) desired.remove(attempt.id) }
        }
    }

    private fun current(a: Attempt) = running.value == a && service.value == Protection.Foreground &&
        repository.work.value.any { it.status == "running" && it.attempt() == a }

    private suspend fun run(a: Attempt) {
        var file: String? = null
        var status = DownloadStatus.Queued
        try {
            val item = repository.begin(a) ?: return
            _active.value = ActiveDownload(item.id, item.title, 0)
            if (!updated) {
                try { downloader.updateTools() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { log.warn("Обновление утилиты недоступно", e) }
                updated = true
            }
            file = downloader.download(a, item.url.toString(), item.isOnlyAudio) { percent ->
                if (current(a)) {
                    _active.update { if (current(a)) ActiveDownload(a.id, item.title, percent) else it }
                    _progress.update { if (current(a)) mapOf(a.id to percent) else it }
                }
            }
            status = DownloadStatus.Completed
        } catch (e: CancellationException) {
            throw e
        } catch (_: DownloadCanceledException) {
            status = DownloadStatus.Queued
        } catch (e: Exception) {
            status = DownloadStatus.Failed
            if (e is VideoSourceException && current(a)) messages.trySend(e.userMessage)
            log.warn("Загрузка не удалась", e)
        } finally {
            withContext(NonCancellable) {
                try { repository.finish(a, status, file) }
                catch (e: IOException) { log.warn("Задание останется в Room до перезапуска", e) }
            }
        }
    }
}
