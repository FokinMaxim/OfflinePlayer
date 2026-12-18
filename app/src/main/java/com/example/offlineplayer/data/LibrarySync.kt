package com.example.offlineplayer.data

import com.example.offlineplayer.media.*
import com.example.offlineplayer.network.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import java.time.Instant
import java.util.UUID

sealed interface SyncState {
    data object Idle : SyncState
    data class Running(val batch: Long, val target: Long) : SyncState
    data class Failed(val failure: IOException, val pending: Long) : SyncState
}

private data class Batch(
    val rows: Map<UUID, SavedMedia>,
    val operations: List<Operation>,
    val version: Long
)
private class Cycle(val id: Long, var target: Long) {
    val result = CompletableDeferred<Unit>()
    var manual = false
}

/**
 * Компонент. Вход — запрос требуемой версии. Выход — результат цикла и состояние сети.
 * Конфигурация — три попытки. Зависимости — очередь, кэш, транспорт, часы и владелец задач.
 * Все изменения полей исполнителя происходят внутри очереди, HTTP и сериализация снаружи.
 */
internal class LibrarySync(
    private val cache: MediaCache,
    private val queue: CommandQueue,
    private val api: MediaApi,
    private val device: DeviceIdStore,
    private val legacy: PendingDeletions,
    private val clock: () -> Instant,
    private val scope: CoroutineScope,
    private val computation: kotlin.coroutines.CoroutineContext,
    private val publish: suspend () -> Unit,
    private val report: (IOException) -> Unit
) {
    val state = MutableStateFlow<SyncState>(SyncState.Idle)
    private var active: Cycle? = null
    private var next: Cycle? = null
    private var sequence = 0L

    suspend fun request(manual: Boolean): Deferred<Unit> {
        val version = cache.version()
        val running = active
        val cycle = when {
            running == null -> Cycle(++sequence, version).also { start(it) }
            version <= running.target -> running
            else -> (next ?: Cycle(++sequence, version).also { next = it }).also { it.target = version }
        }
        if (manual) cycle.manual = true
        return cycle.result
    }

    private fun start(cycle: Cycle) {
        active = cycle
        state.value = SyncState.Running(cycle.id, cycle.target)
        scope.launch(CoroutineName("sync-${cycle.id}")) {
            val error = try {
                runCycle(cycle.id)
                null
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                queue.send {
                    if (active == cycle) {
                        active = null
                        state.value = SyncState.Idle
                        cycle.result.cancel(e)
                        val following = next
                        next = null
                        if (following != null) start(following)
                    }
                }
                throw e
            } catch (e: Exception) {
                if (e is IOException) e else IOException(e)
            }
            queue.send {
                if (active == cycle) {
                    active = null
                    if (error == null) {
                        state.value = SyncState.Idle
                        cycle.result.complete(Unit)
                    } else {
                        state.value = SyncState.Failed(error, cycle.target)
                        if (!cycle.manual && next == null) report(error)
                        cycle.result.completeExceptionally(error)
                    }
                    val following = next
                    next = null
                    if (following != null) start(following)
                }
            }
        }.invokeOnCompletion { error ->
            if (error != null) {
                cycle.result.completeExceptionally(error)
                if (active === cycle) next?.result?.completeExceptionally(error)
            }
        }
    }

    private suspend fun runCycle(id: Long) {
        if (cache.operation("legacyDeletes") == null) {
            val ids = legacy.read()
            queue.send { legacy.commit(cache, ids); publish() }
            legacy.retire()
        }
        val deviceId = device.get()
        repeat(3) { attempt ->
            val remote = api.fetchAll()
            val batch = queue.send {
                check(active?.id == id)
                cache.transaction {
                    Batch(cache.loadAll().associateBy { it.id }, cache.pending(), cache.version())
                }
            }
            val objects = withContext(computation) { buildPatch(batch, remote.objects, deviceId) }
            val reply = try {
                api.sync(objects, remote.revision)
            } catch (e: OutdatedRevisionException) {
                if (attempt == 2) throw e
                return@repeat
            }
            val decoded = withContext(computation) { reply.objects.mapNotNull { it.toSavedMediaOrNull() }.associateBy { it.id } }
            val returned = reply.objects.map { it.id }.toSet()
            queue.send {
                check(active?.id == id)
                val conflict = cache.transaction { apply(batch, decoded, returned) }
                publish()
                if (conflict) throw Conflict("Сервер не подтвердил изменение источника или удаление")
            }
            return
        }
    }

    private fun buildPatch(batch: Batch, remote: List<StorageObjectDto>, device: String): List<StorageObjectDto> {
        val result = remote.associateBy { it.id }.toMutableMap()
        for (op in batch.operations) {
            if (op.status == "delete") {
                if (result[op.uid]?.let { it.toSavedMediaOrNull() == null } == true)
                    throw Conflict("UUID удаления занят другим приложением")
                result.remove(op.uid)
            }
            if (op.status == "sourceConflict") throw Conflict("Выберите версию источника")
            if (op.status == "conflict" || op.status == "legacyJson") throw Conflict("Нужно разрешить конфликт переноса")
        }
        val hidden = batch.operations.filter { it.status == "offer" }.map { it.uid }.toSet()
        for (item in batch.rows.values) {
            if (item.id.toString() in hidden) continue
            val key = item.id.toString()
            val original = result[key]
            val other = original?.toSavedMediaOrNull()
            if (original != null && other == null) throw Conflict("UUID занят другим приложением")
            // Тики не двигают серверные часы. Новые поля второго устройства берём из GET.
            val outbound = if (item.positionVersion > 0) {
                val base = if (other != null && original.changedAt >= item.changedAt.epochSecond) other else item
                if (!base.sameSource(item)) base else base.copy(
                    position = item.position,
                    changedAt = maxOf(clock(), base.changedAt.plusSeconds(1))
                )
            } else item
            result[key] = outbound.toStorageObject(device)
        }
        return result.values.toList()
    }

    private suspend fun apply(batch: Batch, remote: Map<UUID, SavedMedia>, returned: Set<String>): Boolean {
        var conflict = false
        val hidden = cache.pending().filter { it.status in setOf("offer","retry","delete","conflict") }
        val live = cache.loadAll().associateBy { it.id }
        for (op in batch.operations.filter { it.status == "delete" }) {
            if (cache.operation(op.token) != op) continue
            if (op.uid in returned) conflict = true else cache.record(op.copy(status = "done", payload = null))
        }
        for (id in remote.keys + batch.rows.keys) {
            if (hidden.any { it.uid == id.toString() }) continue
            val previous = batch.rows[id]
            val local = live[id]
            if (previous?.localVersion != local?.localVersion) continue
            val server = remote[id]
            if (server == null && id.toString() in returned) throw Conflict("Некорректная запись в ответе сервера")
            val dirty = cache.operation("dirty:$id")
            if (dirty?.status == "source" && (server == null || local == null || !local.sameSource(server))) {
                cache.record(dirty.copy(status = "sourceConflict", payload = server?.json?.toString()))
                conflict = true
                continue
            }
            if (server == null) {
                if (local != null) {
                    cache.retire(local, cache.nextVersion())
                    cache.delete(id)
                }
            } else if (local == null || !local.sameSource(server)) {
                val number = cache.nextVersion()
                if (local != null) cache.retire(local, number)
                cache.put(server.copy(localVersion = number, generation = number,
                    position = if (local == null) server.position else Position()))
            } else {
                val moved = local.positionVersion != previous?.positionVersion
                val merged = server.copy(
                    localFileName = local.localFileName, downloadStatus = local.downloadStatus,
                    generation = local.generation, localVersion = local.localVersion,
                    position = if (moved) local.position else server.position,
                    positionVersion = if (moved) local.positionVersion else 0
                )
                if (merged != local) cache.put(merged.copy(localVersion = cache.nextVersion()))
            }
            if (dirty != null && dirty.version <= batch.version) cache.forget(dirty.token)
        }
        return conflict
    }
}
