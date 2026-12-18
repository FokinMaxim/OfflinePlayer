package com.example.offlineplayer.data

import com.example.offlineplayer.media.*
import com.example.offlineplayer.network.MediaApi
import com.example.offlineplayer.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.UUID

/**
 * Компонент. Вход — намерения UI, ответы загрузчика, плеера и сети.
 * Выход — квитанции локальной фиксации, Flow Room и состояния фоновой работы.
 * Конфигурация — ёмкость и окно Undo. Зависимости — кэш, часы, транспорт и область приложения.
 */
class DefaultMediaRepository(
    private val cache: MediaCache,
    api: MediaApi,
    deviceIdStore: DeviceIdStore,
    pendingDeletions: PendingDeletions,
    private val clock: () -> Instant,
    private val syncScope: CoroutineScope,
    capacity: Int = 64,
    private val undoMillis: Long = 5000,
    private val files: com.example.offlineplayer.download.DownloadFiles? = null,
    computation: CoroutineDispatcher? = null
) : MediaRepository {
    private val queue = CommandQueue(syncScope, capacity)
    private val errors = Channel<IOException>(Channel.UNLIMITED)
    override val syncErrors = errors.receiveAsFlow()
    private val pending = MutableStateFlow<List<Operation>>(emptyList())
    override val work = pending.asStateFlow()
    private val sync = LibrarySync(cache, queue, api, deviceIdStore, pendingDeletions, clock,
        syncScope, computation ?: kotlin.coroutines.EmptyCoroutineContext, ::publish) { errors.trySend(it) }
    override val syncState = sync.state.asStateFlow()
    private val timers = mutableMapOf<String, Long>()
    private val finalizing = mutableSetOf<String>()
    private val retry = mutableMapOf<String, Operation>()
    private var playing: Session? = null
    private var lastNumber = 0L
    private var ended = false

    init {
        queue.offer {
            val rows = cache.transaction {
                val rows = cache.loadAll()
                for (item in rows.filter { it.downloadStatus == DownloadStatus.Downloading }) {
                    val op = cache.operation("download:${item.id}")
                    cache.put(item.copy(downloadStatus = DownloadStatus.Queued))
                    if (op != null && files != null) cache.record(op.copy(status = "recover"))
                    else cache.forget("download:${item.id}")
                }
                rows
            }
            publish()
            rows.filter { it.downloadStatus == DownloadStatus.Completed }.forEach(::verify)
            files?.let { storage ->
                for (op in pending.value.filter { it.status == "recover" }) {
                    syncScope.launch(CoroutineName("recover-file")) {
                        try {
                            val name = storage.published(op.attempt())
                            finish(op.attempt(), if (name == null) DownloadStatus.Queued else DownloadStatus.Completed, name)
                        } catch (e: IOException) { errors.trySend(e) }
                    }
                }
            }
        }.invokeOnCompletion { if (it is IOException) errors.trySend(it) }
    }

    private fun verify(item: SavedMedia) {
        val storage = files ?: return
        syncScope.launch(CoroutineName("verify-file")) {
            try {
                if (item.localFileName != null && storage.readable(item.localFileName)) return@launch
                queue.send {
                    change(false) {
                        val current = cache.visible(item.id) ?: return@change
                        if (current.generation == item.generation && current.localFileName == item.localFileName &&
                            current.downloadStatus == DownloadStatus.Completed) {
                            cache.put(current.copy(downloadStatus = DownloadStatus.Failed, localFileName = null))
                            errors.trySend(MissingFile())
                        }
                    }
                }
            } catch (e: IOException) { errors.trySend(e) }
        }
    }

    override fun observeLibrary() = cache.observeAll()
    override suspend fun getMedia(id: UUID) = queue.send { cache.visible(id) }

    override fun submit(intent: Intent): Deferred<Unit> {
        val accepted = clock().toEpochMilli()
        if (intent != Intent.Refresh) return queue.offer { execute(intent, accepted) }
        val result = CompletableDeferred<Unit>()
        queue.offer {
            sync.request(true).invokeOnCompletion { cause ->
                if (cause == null) result.complete(Unit) else result.completeExceptionally(cause)
            }
        }.invokeOnCompletion { if (it != null) result.completeExceptionally(it) }
        return result
    }

    override suspend fun refreshFromBackend() {
        queue.send { sync.request(true) }.await()
    }

    override suspend fun save(media: SavedMedia) = queue.send {
        change {
            val current = cache.visible(media.id)
            if (current == null && (media.localVersion != 0L || cache.operation("create:${media.id}") != null ||
                    cache.pending().any { it.uid == media.id.toString() })) throw Conflict()
            val next = current?.let { EditFields(it, media).apply(it) } ?: media
            write(current, next)
        }
    }

    override suspend fun delete(id: UUID) = queue.send {
        execute(Intent.Delete(id, UUID.randomUUID().toString()), clock().toEpochMilli())
    }

    private suspend fun execute(intent: Intent, accepted: Long) {
        when (intent) {
            is Intent.Create -> change {
                val key = "create:${intent.item.id}"
                if (cache.operation(key) != null) return@change
                if (cache.visible(intent.item.id) != null || cache.pending().any { it.uid == intent.item.id.toString() })
                    throw Conflict()
                write(null, intent.item)
            }
            is Intent.Edit -> change {
                if (cache.operation(intent.token) != null) return@change
                val current = cache.visible(intent.fields.id) ?: throw Conflict("Запись удалена")
                write(current, intent.fields.apply(current))
                cache.record(Operation(intent.token, "done", cache.version()))
            }
            is Intent.Delete -> deletion(DeleteAction.DeleteRequested(intent.id, intent.token), intent.token)
            is Intent.Restore -> deletion(DeleteAction.UndoRequested(intent.token, accepted), intent.token)
            is Intent.Expire -> deletion(DeleteAction.UndoExpired(intent.token, accepted), intent.token)
            is Intent.Resolve -> change { resolve(intent) }
            is Intent.Start -> change(false) {
                val a = intent.attempt
                val item = cache.visible(a.id) ?: return@change
                val receipt = "attempt:${a.token}"
                if (cache.operation(receipt) != null) return@change
                if (item.generation != a.generation || item.downloadStatus == DownloadStatus.Completed ||
                    cache.operation("download:${a.id}") != null) return@change
                cache.schedule(item, a.token)
                cache.record(Operation(receipt, "done", cache.version()))
            }
            is Intent.Pause -> change(false) {
                val a = intent.attempt
                if (cache.operation("download:${a.id}")?.attempt() == a) {
                    cache.forget("download:${a.id}")
                    cache.visible(a.id)?.let { cache.put(it.copy(downloadStatus = DownloadStatus.Queued)) }
                }
            }
            Intent.Refresh -> error("Обновление имеет отдельную квитанцию")
        }
    }

    private suspend fun write(current: SavedMedia?, value: SavedMedia) {
        val number = cache.nextVersion()
        val replaced = current != null && !current.sameSource(value)
        val stamp = current?.changedAt?.epochSecond?.let { maxOf(clock(), Instant.ofEpochSecond(it + 1)) } ?: clock()
        val item = value.copy(changedAt = stamp, localVersion = number).let {
            if (replaced) it.copy(generation = number, position = Position(), positionVersion = 0,
                downloadStatus = DownloadStatus.Queued, localFileName = null)
            else if (current == null) it.copy(generation = number) else it
        }
        if (current == null) cache.record(Operation("create:${item.id}", "done", number))
        if (replaced) cache.retire(current, number)
        cache.put(item)
        if ((current == null || replaced) && item.downloadStatus != DownloadStatus.Completed)
            cache.schedule(item, UUID.randomUUID().toString())
        val key = "dirty:${item.id}"
        val status = if (replaced || cache.operation(key)?.status in setOf("source", "sourceConflict")) "source" else "dirty"
        cache.record(Operation(key, status, number, item.id.toString()))
    }

    private suspend fun change(send: Boolean = true, block: suspend () -> Unit) {
        cache.transaction(block)
        publish()
        if (send) sync.request(false)
    }

    private suspend fun deletion(action: DeleteAction, token: String) {
        if (action is DeleteAction.UndoExpired && pending.value.any {
            it.token == token && it.status == "offer" && action.received >= it.deadline
        }) {
            finalizing.add(token)
            pending.value = pending.value.map { if (it.token == token) it.copy(status = "finalizing") else it }
        }
        var step: Deletion = Deletion.Idle
        val result = try {
            cache.transaction {
                val active = retry[token] ?: cache.operation(token)
                if (active != null && action is DeleteAction.DeleteRequested) return@transaction null
                val initial = active?.takeIf { it.status == "offer" }?.let { Deletion.Available(it) } ?: Deletion.Idle
                step = reduceDeletion(initial, action)
                when (val stage = step) {
                    is Deletion.Deleting -> {
                        val item = cache.visible(stage.id) ?: throw Conflict("Запись уже удалена")
                        val number = cache.nextVersion()
                        // Живая строка и её время правки остаются неизменными до конца окна.
                        val offer = Operation(token, "offer", number, item.id.toString(), item.generation,
                            clock().toEpochMilli() + undoMillis)
                        cache.forget("download:${item.id}")
                        cache.record(offer)
                        DeleteAction.DeleteCommitted(offer)
                    }
                    is Deletion.Restoring -> {
                        val item = stage.offer.snapshot()
                        val number = cache.nextVersion()
                        // У прежних версий v2 строка была только в JSON журнала.
                        if (stage.offer.payload != null) {
                            if (cache.get(item.id) != null) throw Conflict()
                            val source = JSONObject(stage.offer.payload).optBoolean("sourcePending")
                            cache.record(Operation("dirty:${item.id}", if (source) "source" else "dirty",
                                number, item.id.toString()))
                        }
                        cache.put(item.copy(localVersion = number))
                        cache.record(stage.offer.copy(status = "done", payload = "restored"))
                        DeleteAction.RestoreCommitted
                    }
                    is Deletion.Finalizing -> {
                        val item = stage.offer.snapshot()
                        if (stage.offer.payload == null) cache.delete(item.id)
                        cache.forget("dirty:${item.id}")
                        cache.retire(item, cache.nextVersion())
                        cache.record(stage.offer.copy(status = "delete", payload = null))
                        DeleteAction.Finalized
                    }
                    Deletion.Idle, is Deletion.Available -> {
                        if (action is DeleteAction.UndoRequested && active?.payload != "restored")
                            throw Conflict("Срок отмены истёк")
                        return@transaction null
                    }
                }
            }
        } catch (e: IOException) {
            val stage = step
            if (stage is Deletion.Restoring) {
                val renewed = stage.offer.copy(deadline = clock().toEpochMilli() + undoMillis)
                retry[token] = renewed
                try { cache.transaction { cache.record(renewed) } } catch (_: IOException) { /* повтор остаётся в памяти */ }
                transition(stage, DeleteAction.RestoreFailed(renewed))
            } else if (stage is Deletion.Deleting) transition(stage, DeleteAction.DeleteFailed)
            throw e
        }
        if (result == null) return
        val stage = step
        retry.remove(token)
        transition(stage, result)
        if (stage is Deletion.Restoring) cache.visible(stage.offer.id)?.takeIf { it.downloadStatus == DownloadStatus.Completed }?.let(::verify)
        if (result !is DeleteAction.DeleteCommitted) sync.request(false)
    }

    private suspend fun transition(stage: Deletion, action: DeleteAction) {
        val next = reduceDeletion(stage, action)
        if (next is Deletion.Available) scheduleExpiry(next.offer)
        publish()
    }

    private suspend fun Operation.snapshot(): SavedMedia {
        if (payload == null) {
            val item = cache.get(id)?.takeIf { it.generation == generation } ?: throw Conflict()
            return if (item.downloadStatus == DownloadStatus.Downloading)
                item.copy(downloadStatus = DownloadStatus.Queued) else item
        }
        val json = JSONObject(payload)
        val item = SavedMedia.parse(json) ?: throw IOException("Не удалось восстановить запись")
        return item.copy(generation = generation, positionVersion = json.optLong("positionVersion"),
            downloadStatus = if (item.downloadStatus == DownloadStatus.Downloading) DownloadStatus.Queued else item.downloadStatus)
    }

    private suspend fun publish() {
        val ops = cache.pending().map { retry[it.token] ?: it }
        playing?.let { session ->
            if (ops.any { it.uid == session.id.toString() && it.generation == session.generation &&
                    (it.status == "offer" || it.status == "clean") }) playing = null
        }
        finalizing.retainAll(ops.filter { it.status == "offer" }.map { it.token }.toSet())
        pending.value = ops.map { if (it.token in finalizing) it.copy(status = "finalizing") else it }
        ops.filter { it.status == "offer" }.forEach(::scheduleExpiry)
        timers.keys.retainAll(ops.map { it.token }.toSet())
    }

    private fun scheduleExpiry(op: Operation) {
        if (timers.put(op.token, op.deadline) == op.deadline) return
        syncScope.launch(CoroutineName("undo-${op.token}")) {
            delay((op.deadline - clock().toEpochMilli()).coerceAtLeast(0))
            var backoff = 1000L
            while (isActive) {
                try {
                    queue.send {
                        if (timers[op.token] == op.deadline)
                            execute(Intent.Expire(op.token), maxOf(clock().toEpochMilli(), op.deadline))
                    }
                    break
                } catch (e: IOException) {
                    if (backoff == 1000L) errors.trySend(FinalizeFailed(e))
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000L)
                }
            }
        }
    }

    private suspend fun resolve(intent: Intent.Resolve) {
        val op = cache.operation(intent.token) ?: return
        if (op.status == "legacyJson") {
            if (intent.keep) for (item in JSONArray(op.payload).parseSavedMediaList()) {
                if (cache.visible(item.id) == null && cache.pending().none { it.uid == item.id.toString() })
                    cache.put(item.copy(localVersion = cache.nextVersion()))
            }
            cache.record(Operation("json", "marker", 0))
        } else if (op.status == "sourceConflict") {
            val item = cache.visible(op.id) ?: return
            val remote = op.payload?.let { SavedMedia.parse(JSONObject(it)) }
            val version = cache.nextVersion()
            if (intent.keep) {
                val stamp = maxOf(clock(), item.changedAt.plusSeconds(1),
                    remote?.changedAt?.plusSeconds(1) ?: Instant.EPOCH)
                cache.put(item.copy(localVersion = version, changedAt = stamp))
                cache.record(op.copy(status = "source", version = version, payload = null))
            } else {
                cache.retire(item, version)
                if (remote == null) cache.delete(op.id)
                else cache.put(remote.copy(generation = version, localVersion = version, position = Position()))
                cache.forget(op.token)
            }
        } else if (op.status == "conflict") {
            if (!intent.keep) {
                cache.visible(op.id)?.let { cache.retire(it, cache.nextVersion()) }
                cache.delete(op.id)
            }
            cache.record(op.copy(status = if (intent.keep) "done" else "delete", version = cache.nextVersion()))
        }
    }

    override suspend fun begin(attempt: Attempt) = queue.send {
        val item = cache.transaction {
            val key = "download:${attempt.id}"
            val op = cache.operation(key) ?: return@transaction null
            val media = cache.visible(attempt.id) ?: return@transaction null
            if (op.attempt() != attempt || media.generation != attempt.generation || op.status != "waiting")
                return@transaction null
            cache.record(op.copy(status = "running"))
            media.copy(downloadStatus = DownloadStatus.Downloading).also { cache.put(it) }
        }
        publish()
        item
    }

    override suspend fun finish(attempt: Attempt, status: DownloadStatus, file: String?) = queue.send {
        change(false) {
            val op = cache.operation("download:${attempt.id}")
            val item = cache.visible(attempt.id)
            if (item != null && item.generation == attempt.generation && op?.attempt() == attempt) {
                cache.put(item.copy(downloadStatus = status, localFileName = file))
                cache.forget(op.token)
            } else if (file != null && item?.localFileName != file && !reservedByUndo(file)) {
                cache.record(Operation("file:$file", "orphan", cache.nextVersion(), attempt.id.toString(),
                    attempt.generation, payload = file))
            }
        }
    }

    private suspend fun reservedByUndo(name: String) = cache.pending().any {
        it.status == "offer" && it.snapshot().localFileName == name
    }

    override suspend fun canRemove(task: Operation) = queue.send {
        cache.transaction {
            val name = task.payload
            task.status in setOf("clean", "orphan") && cache.operation(task.token) == task &&
                (name == null || (!reservedByUndo(name) && cache.loadAll().none { it.localFileName == name }))
        }
    }

    override suspend fun cleaned(task: Operation) = queue.send {
        change(false) { if (cache.operation(task.token) == task) cache.forget(task.token) }
    }

    override suspend fun updateDownload(id: UUID, status: DownloadStatus, localFileName: String?) = queue.send {
        change(false) {
            val item = cache.visible(id) ?: return@change
            if (cache.operation("download:$id") == null)
                cache.put(item.copy(downloadStatus = status, localFileName = localFileName))
        }
    }

    override suspend fun open(session: Session) = queue.send {
        val item = cache.visible(session.id) ?: throw IOException("Запись удалена из медиатеки")
        if (item.generation != session.generation || item.localFileName != session.file ||
            item.downloadStatus != DownloadStatus.Completed) throw IOException("Скачанный файл недоступен")
        if (playing != session) {
            playing = session
            lastNumber = 0L
            ended = false
        }
        item
    }

    override suspend fun checkpoint(event: Checkpoint) = queue.send {
        val s = event.session
        if (playing == s && (!ended || event.kind == PositionEvent.Replay) && event.number > lastNumber) {
            storePosition(s.id, s.file, if (event.ended) 0 else event.seconds, event.duration, s.generation)
            lastNumber = event.number
            ended = event.ended
        }
    }

    override suspend fun checkpoint(id: UUID, fileName: String, seconds: Int, duration: Int?) = queue.send {
        storePosition(id, fileName, seconds, duration, null)
    }

    private suspend fun storePosition(id: UUID, file: String, seconds: Int, duration: Int?, generation: Long?) {
        cache.transaction {
            val item = cache.visible(id) ?: return@transaction
            if (item.localFileName != file || generation != null && generation != item.generation) return@transaction
            val position = Position(seconds, duration ?: item.position.durationSeconds)
            if (position != item.position) cache.put(item.copy(position = position, positionVersion = cache.nextVersion()))
        }
    }
}
