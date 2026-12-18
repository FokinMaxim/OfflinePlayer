package com.example.offlineplayer.data

import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.network.StorageObjectDto
import com.example.offlineplayer.testing.FakeMediaApi
import com.example.offlineplayer.testing.FakeMediaCache
import com.example.offlineplayer.testing.media
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.*
import com.example.offlineplayer.media.Operation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultMediaRepositoryTest {

    private class Setup(
        private val scope: TestScope,
        initial: List<SavedMedia> = emptyList(),
        val api: FakeMediaApi = FakeMediaApi(),
        val storage: com.example.offlineplayer.download.DownloadFiles? = null
    ) {
        private val idFile = File.createTempFile("device", ".id").apply { delete(); deleteOnExit() }
        val deletionsFile = File.createTempFile("deletions", ".txt").apply { delete(); deleteOnExit() }
        var now: Instant = Instant.ofEpochSecond(1_700_000_000)

        /** Переживает пересоздание репозитория — как база переживает перезапуск приложения. */
        val cache = FakeMediaCache(initial)

        private var appJob: Job? = null
        var repository: DefaultMediaRepository = create()
            private set

        /** Новый экземпляр поверх того же хранилища — как после перезапуска приложения. */
        fun restart() {
            appJob?.cancel()
            repository = create()
        }

        private fun create(): DefaultMediaRepository {
            val io = StandardTestDispatcher(scope.testScheduler)
            val app = kotlinx.coroutines.CoroutineScope(io + kotlinx.coroutines.SupervisorJob())
            appJob = app.coroutineContext[Job]
            scope.backgroundScope.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion {
                app.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
            return DefaultMediaRepository(
                cache = cache,
                api = api,
                deviceIdStore = DeviceIdStore(idFile, io, app),
                pendingDeletions = PendingDeletions(deletionsFile, io),
                clock = { now },
                files = storage,
                syncScope = app
            )
        }

        fun onDisk(): List<SavedMedia> = cache.items
        fun serverTitles(): Set<String> = api.serverObjects.mapNotNull { it.toSavedMediaOrNull()?.title }.toSet()
    }

    private suspend fun DefaultMediaRepository.current() = observeLibrary().first()

    @Test
    fun `checkpoint survives reopening and finish resets only progress`() = runTest {
        val item = media("video").copy(localFileName = "video.mp4")
        val setup = Setup(this, listOf(item))
        setup.repository.checkpoint(item.id, "video.mp4", 12, 45)
        setup.restart()
        assertEquals(12, setup.repository.getMedia(item.id)?.position?.progressSeconds)
        setup.repository.checkpoint(item.id, "old.mp4", 4, null)
        assertEquals(12, setup.repository.getMedia(item.id)?.position?.progressSeconds)
        setup.repository.checkpoint(item.id, "video.mp4", 0, null)
        assertEquals(com.example.offlineplayer.media.Position(0, 45), setup.onDisk().single().position)
        assertTrue(setup.api.calls.isEmpty())
    }

    @Test
    fun `checkpoint during PATCH preserves both playback and the server response`() = runTest {
        val item = media("video").copy(localFileName = "video.mp4")
        val setup = Setup(this, listOf(item))
        setup.api.serverObjects = listOf(media("remote").toStorageObject("other"))
        setup.api.syncDelayMillis = 100
        launch { setup.repository.refreshFromBackend() }
        advanceTimeBy(50)
        setup.repository.checkpoint(item.id, "video.mp4", 12, 45)
        advanceUntilIdle()

        assertEquals(setOf("remote", "video"), setup.onDisk().map { it.title }.toSet())
        assertEquals(12, setup.repository.getMedia(item.id)?.position?.progressSeconds)
        setup.repository.save(item.copy(title = "renamed"))
        assertEquals(12, setup.repository.getMedia(item.id)?.position?.progressSeconds)
    }

    @Test
    fun `subscriber first gets the cache content`() = runTest {
        val a = media("a")
        val setup = Setup(this, initial = listOf(a))

        assertEquals(listOf(a), setup.repository.current())
    }

    @Test
    fun `save is visible at once, stamped with the clock, and then sent to the server`() = runTest {
        val setup = Setup(this)
        val b = media("b")

        setup.repository.save(b)
        assertEquals(listOf("b"), setup.repository.current().map { it.title })   // до сети
        assertEquals(setup.now, setup.onDisk().single().changedAt)

        advanceUntilIdle()                                                       // фоновая синхронизация
        assertEquals(setOf("b"), setup.serverTitles())
        val sent = setup.api.lastSent.single()
        assertEquals(setup.now.epochSecond, sent.changedAt)
        assertTrue(sent.lastUpdatedBy.isNotBlank())
    }

    @Test
    fun `second edit within the same second gets a later change time`() = runTest {
        val setup = Setup(this)
        val a = media("a")

        setup.repository.save(a)
        setup.repository.save(a.copy(title = "a-edited"))                        // часы не сдвинулись

        val first = setup.now.epochSecond
        assertEquals(first + 1, setup.repository.current().single().changedAt.epochSecond)
        advanceUntilIdle()
        assertEquals(setOf("a-edited"), setup.serverTitles())                   // правка не проиграла серверу
    }

    @Test
    fun `delete removes the record locally and on the server`() = runTest {
        val a = media("a")
        val setup = Setup(this, initial = listOf(a))
        setup.repository.refreshFromBackend()
        assertEquals(setOf("a"), setup.serverTitles())

        setup.repository.delete(a.id)
        advanceUntilIdle()

        assertEquals(emptyList<SavedMedia>(), setup.repository.current())
        assertEquals(emptySet<String>(), setup.serverTitles())
    }

    @Test
    fun `offline save stays on the phone, reports once, and goes out with the next sync`() = runTest {
        val setup = Setup(this)
        val errors = mutableListOf<IOException>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { setup.repository.syncErrors.toList(errors) }
        setup.api.failSync = true

        setup.repository.save(media("b"))
        advanceUntilIdle()
        assertEquals(1, errors.size)
        assertEquals(listOf("b"), setup.onDisk().map { it.title })

        setup.api.failSync = false
        setup.repository.refreshFromBackend()
        assertEquals(setOf("b"), setup.serverTitles())
    }

    @Test
    fun `failed refresh keeps the cache and throws`() = runTest {
        val a = media("a")
        val setup = Setup(this, initial = listOf(a))
        setup.api.failSync = true

        try {
            setup.repository.refreshFromBackend()
            fail("IOException expected")
        } catch (e: IOException) {
            // ожидаемо: сервер недоступен
        }

        assertEquals(listOf(a), setup.repository.current())
        assertEquals(listOf(a), setup.onDisk())
    }

    @Test
    fun `refresh trusts the server but keeps the local download status and file`() = runTest {
        val local = media("a").copy(downloadStatus = DownloadStatus.Completed, localFileName = "a.mp4")
        val setup = Setup(this, initial = listOf(local))
        val newerOnServer = local.copy(title = "a-from-tablet", changedAt = Instant.ofEpochSecond(1_800_000_000))
        val onlyOnServer = media("from-tablet")
        setup.api.serverObjects = listOf(newerOnServer, onlyOnServer).map { it.toStorageObject("tablet") }

        setup.repository.refreshFromBackend()

        val byTitle = setup.repository.current().associateBy { it.title }
        assertEquals(setOf("a-from-tablet", "from-tablet"), byTitle.keys)
        assertEquals(DownloadStatus.Completed, byTitle.getValue("a-from-tablet").downloadStatus)
        assertEquals("a.mp4", byTitle.getValue("a-from-tablet").localFileName)
        assertEquals(byTitle.keys, setup.onDisk().map { it.title }.toSet())
    }

    @Test
    fun `objects of another app are sent back untouched`() = runTest {
        val todo = StorageObjectDto("todo-1", JsonPrimitive("купить молоко"), 1, 1, "web")
        val setup = Setup(this, api = FakeMediaApi(serverObjects = listOf(todo)))

        setup.repository.save(media("b"))
        advanceUntilIdle()

        assertTrue(todo in setup.api.serverObjects)                              // не удалён на сервере
        assertEquals(listOf("b"), setup.repository.current().map { it.title })   // и не показан у нас
    }

    @Test
    fun `new device does not wipe records it has never seen`() = runTest {
        val fromTablet = media("from-tablet").toStorageObject("tablet")
        val setup = Setup(this, api = FakeMediaApi(serverObjects = listOf(fromTablet)))   // телефон пуст

        setup.repository.save(media("from-phone"))
        advanceUntilIdle()

        assertEquals(setOf("from-tablet", "from-phone"), setup.serverTitles())
        assertEquals(setOf("from-tablet", "from-phone"), setup.repository.current().map { it.title }.toSet())
    }

    @Test
    fun `delete made offline survives a restart and reaches the server`() = runTest {
        val a = media("a")
        val setup = Setup(this, initial = listOf(a))
        setup.repository.refreshFromBackend()
        setup.api.failSync = true

        setup.repository.delete(a.id)
        advanceUntilIdle()
        setup.restart()                                                          // приложение перезапустили
        setup.api.failSync = false
        setup.repository.refreshFromBackend()

        assertEquals(emptySet<String>(), setup.serverTitles())                  // запись не воскресла
        assertEquals(emptyList<SavedMedia>(), setup.repository.current())
    }

    @Test
    fun `outdated revision rebuilds the request from fresh server data`() = runTest {
        val setup = Setup(this)
        setup.repository.save(media("from-phone"))
        setup.api.outdatedRevisions = 1
        setup.api.otherDeviceWrites = listOf(media("written-meanwhile").toStorageObject("tablet"))

        advanceUntilIdle()

        assertEquals(setOf("from-phone", "written-meanwhile"), setup.serverTitles())
    }

    @Test
    fun `server answer is not applied over an edit made during the request`() = runTest {
        val setup = Setup(this)
        setup.api.syncDelayMillis = 1_000
        val refresh = launch { setup.repository.refreshFromBackend() }
        advanceTimeBy(500)                                                       // запрос в полёте

        setup.repository.save(media("typed-meanwhile"))
        refresh.join()

        assertEquals(listOf("typed-meanwhile"), setup.repository.current().map { it.title })
        advanceUntilIdle()                                                       // следующая синхронизация
        assertEquals(setOf("typed-meanwhile"), setup.serverTitles())
    }
    @Test fun `UNDO-01 late PATCH after local undo and two refreshes`() = runTest {
        val video = media("v").copy(downloadStatus = DownloadStatus.Completed,
            localFileName = "v.mp4", position = com.example.offlineplayer.media.Position(13, 45))
        val s = Setup(this, listOf(video))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        s.api.beforePatch = { gate.await() }
        val refresh = launch { s.repository.refreshFromBackend() }
        testScheduler.runCurrent()
        s.repository.submit(Intent.Delete(video.id, "undo")).await()
        assertEquals(1, s.onDisk().size)
        assertTrue(s.repository.current().isEmpty())
        s.repository.submit(Intent.Restore("undo")).await()
        assertEquals(video.id, s.onDisk().single().id)
        gate.complete(Unit)
        refresh.join()
        advanceUntilIdle()
        s.restart()
        repeat(2) { s.repository.refreshFromBackend() }
        val actual = s.onDisk().single()
        assertEquals(video.id, actual.id)
        assertEquals(video.position, actual.position)
        assertEquals(video.localFileName, actual.localFileName)
        assertEquals(DownloadStatus.Completed, actual.downloadStatus)
    }

    @Test fun `5 edit must keep the completed file`() = runTest {
        val video = media("v")
        val s = Setup(this, listOf(video))
        s.repository.updateDownload(video.id, DownloadStatus.Completed, "v.mp4")
        s.repository.save(video.copy(title = "new"))
        assertEquals("v.mp4", s.onDisk().single().localFileName)
    }

    @Test fun `6 server replacement cannot inherit local bytes`() = runTest {
        val video = media("v").copy(downloadStatus = DownloadStatus.Completed, localFileName = "v.mp4")
        val s = Setup(this, listOf(video))
        s.api.serverObjects = listOf(video.copy(url = media("other").url,
            changedAt = s.now).toStorageObject("tablet"))
        s.repository.refreshFromBackend()
        assertTrue(s.onDisk().single().localFileName == null)
    }

    @Test fun `11 two refreshes share a blocked cycle`() = runTest {
        val s = Setup(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        s.api.beforePatch = { gate.await() }
        repeat(2) { launch { s.repository.refreshFromBackend() } }
        testScheduler.runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, s.api.calls.count { it == "sync" })
    }

    @Test fun `18 ticks cannot advance the server clock`() = runTest {
        val video = media("v").copy(localFileName = "v.mp4")
        val s = Setup(this, listOf(video))
        repeat(30) { s.repository.checkpoint(video.id, "v.mp4", it, 45) }
        assertTrue(s.onDisk().single().changedAt <= s.now)
    }
    @Test fun `1 delete between GET and local snapshot keeps server copy only during offer`() = runTest {
        val video = media("v")
        val s = Setup(this, listOf(video))
        val remote = video.toStorageObject("tablet")
        s.api.serverObjects = listOf(remote)
        val fetched = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        s.api.afterGet = { fetched.complete(Unit); release.await() }
        val cycle = async { s.repository.refreshFromBackend() }
        fetched.await()
        s.repository.submit(Intent.Delete(video.id, "d")).await()
        release.complete(Unit)
        cycle.await()
        assertEquals(1, s.onDisk().size)
        assertTrue(s.repository.current().isEmpty())
        assertEquals(listOf(remote), s.api.lastSent)
        advanceUntilIdle()
        assertEquals(2, s.api.calls.count { it == "sync" })
        assertTrue(s.serverTitles().isEmpty())
        assertTrue(s.onDisk().isEmpty())
    }

    @Test fun `1 delete during PATCH cannot return in two cycles`() = runTest {
        val video = media("v")
        val s = Setup(this, listOf(video))
        s.repository.refreshFromBackend()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        s.api.beforePatch = { gate.await() }
        launch { s.repository.refreshFromBackend() }
        testScheduler.runCurrent()
        s.repository.delete(video.id)
        gate.complete(Unit)
        advanceUntilIdle()
        repeat(2) { s.repository.refreshFromBackend() }
        assertTrue(s.onDisk().isEmpty())
        assertTrue(s.serverTitles().isEmpty())
    }

    @Test fun `three conflicts exhaust exactly three attempts`() = runTest {
        val s = Setup(this)
        s.api.outdatedRevisions = 4
        try {
            s.repository.refreshFromBackend()
            fail("expected conflict")
        } catch (_: com.example.offlineplayer.network.OutdatedRevisionException) {
            assertEquals(3, s.api.calls.count { it == "fetchAll" })
        }
    }

    @Test fun `12 cancelling the screen does not cancel an accepted patch`() = runTest {
        val s = Setup(this, listOf(media("a")))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        s.api.beforePatch = { gate.await() }
        val screen = launch { s.repository.refreshFromBackend() }
        testScheduler.runCurrent()
        screen.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(setOf("a"), s.serverTitles())
    }
    @Test fun `2 and 4 failure at commit rolls back item and deletion`() = runTest {
        val v = media("v").copy(localFileName = "v.mp4", downloadStatus = DownloadStatus.Completed)
        val s = Setup(this, listOf(v))
        testScheduler.runCurrent()
        s.cache.beforeCommit = { throw IOException("disk full") }
        val error = runCatching { s.repository.submit(Intent.Delete(v.id, "d")).await() }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(v, s.repository.getMedia(v.id))
        assertTrue(s.cache.pending().isEmpty())
    }

    @Test fun `UNDO-01 timely tap behind a blocked write prevents expiry even after deadline`() = runTest {
        val v = media("v").copy(localFileName = "v.mp4", downloadStatus = DownloadStatus.Completed)
        val s = Setup(this, listOf(v))
        s.repository.submit(Intent.Delete(v.id, "d")).await()
        val gate = CompletableDeferred<Unit>()
        s.cache.beforeCommit = { gate.await() }
        val barrier = launch { s.repository.checkpoint(v.id, "v.mp4", 2, null) }
        testScheduler.runCurrent()
        s.now = s.now.plusMillis(4999)
        val undo = s.repository.submit(Intent.Restore("d"))
        advanceTimeBy(6000)
        s.now = s.now.plusSeconds(5)
        gate.complete(Unit)
        barrier.join()
        undo.await()
        s.repository.submit(Intent.Expire("d")).await()
        advanceUntilIdle()
        assertEquals("v.mp4", s.onDisk().single().localFileName)
        assertTrue(s.cache.pending().none { it.status in listOf("clean","delete","offer") })
    }

    @Test fun `UNDO-01 storage failure preserves token for a second tap`() = runTest {
        val v = media("v")
        val s = Setup(this, listOf(v))
        s.repository.submit(Intent.Delete(v.id, "d")).await()
        s.cache.beforeCommit = { throw IOException("disk") }
        assertTrue(runCatching { s.repository.submit(Intent.Restore("d")).await() }.isFailure)
        assertEquals(1, s.onDisk().size)
        assertTrue(s.repository.current().isEmpty())
        assertEquals("offer", s.repository.work.value.single().status)
        s.cache.beforeCommit = {}
        s.repository.submit(Intent.Restore("d")).await()
        assertEquals(v.id, s.onDisk().single().id)
    }

    @Test fun `3 old PATCH cannot acknowledge d2 after undo`() = runTest {
        val v = media("v")
        val s = Setup(this, listOf(v))
        s.repository.refreshFromBackend()
        s.repository.submit(Intent.Delete(v.id, "d1")).await()
        val gate = CompletableDeferred<Unit>()
        s.api.beforePatch = { gate.await() }
        val cycle = launch { s.repository.refreshFromBackend() }
        testScheduler.runCurrent()
        s.repository.submit(Intent.Restore("d1")).await()
        s.repository.submit(Intent.Delete(v.id, "d2")).await()
        gate.complete(Unit)
        cycle.join()
        assertEquals("offer", s.cache.operation("d2")?.status)
        s.restart()
        advanceUntilIdle()
        assertTrue(s.serverTitles().isEmpty())
        assertTrue(s.onDisk().isEmpty())
    }

    @Test fun `5 independent edits merge but conflicting field or missing row rejects edit`() = runTest {
        val v = media("v")
        val s = Setup(this, listOf(v))
        fun edit(title: String) = Intent.Edit(EditFields(v, v.copy(title = title)))
        val first = edit("new")
        s.repository.submit(first).await()
        s.repository.submit(first).await()
        s.repository.submit(Intent.Edit(EditFields(v, v.copy(isFavorite = true)))).await()
        assertEquals("new", s.onDisk().single().title)
        assertTrue(s.onDisk().single().isFavorite)
        assertTrue(runCatching { s.repository.submit(edit("other")).await() }.exceptionOrNull() is Conflict)
        s.repository.delete(v.id)
        assertTrue(runCatching { s.repository.submit(edit("lost")).await() }.exceptionOrNull() is Conflict)
    }

    @Test fun `6 7 10 old attempt cannot attach to a new audio source or an undo`() = runTest {
        val s = Setup(this)
        val v = media("v")
        s.repository.submit(Intent.Create(v)).await()
        val a = s.cache.operation("download:${v.id}")?.attempt() ?: error("missing attempt")
        s.repository.begin(a)
        val current = s.onDisk().single()
        s.repository.submit(Intent.Edit(EditFields(current, current.copy(isOnlyAudio = true)))).await()
        val b = requireNotNull(s.cache.operation("download:${v.id}")).attempt()
        assertTrue(a.generation != b.generation)
        s.repository.begin(b)
        for (status in DownloadStatus.entries) s.repository.finish(a, status, null)
        assertEquals(DownloadStatus.Downloading, s.onDisk().single().downloadStatus)
        s.repository.submit(Intent.Delete(v.id, "d")).await()
        s.repository.submit(Intent.Restore("d")).await()
        s.repository.finish(b, DownloadStatus.Completed, "old.mp4")
        assertEquals(DownloadStatus.Queued, s.onDisk().single().downloadStatus)
        assertTrue(s.onDisk().single().localFileName == null)
    }

    @Test fun `15 rewind end stale tick and A B A respect session and number`() = runTest {
        val a = media("a").copy(localFileName = "a.mp4", downloadStatus = DownloadStatus.Completed)
        val b = a.copy(id = media("b").id)
        val s = Setup(this, listOf(a,b))
        val old = Session(a.id, 1, "a.mp4", "first")
        s.repository.open(old)
        suspend fun tick(session: Session, n: Long, seconds: Int, end: Boolean = false) =
            s.repository.checkpoint(Checkpoint(session, n, seconds, 45, if (end) PositionEvent.Ended else PositionEvent.Seek))
        tick(old, 1, 25)
        tick(old, 3, 10)
        tick(old, 2, 15)
        s.repository.open(old.copy(id = b.id, token = "b"))
        val next = old.copy(token = "next")
        assertEquals(10, s.repository.open(next).position.progressSeconds)
        tick(old, 4, 33)
        tick(next, 1, 45, true)
        tick(next, 2, 2)
        assertEquals(com.example.offlineplayer.media.Position(0,45), s.repository.getMedia(a.id)?.position)
    }

    @Test fun `capacity one rejects UI preserves suspended sender and shuts down cleanly`() = runTest {
        val owner = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val queue = CommandQueue(owner, 1)
        val gate = CompletableDeferred<Unit>()
        val first = queue.offer { gate.await() }
        testScheduler.runCurrent()
        val second = queue.offer { 2 }
        assertTrue(runCatching { queue.offer { 3 }.await() }.exceptionOrNull() is Busy)
        val fourth = async { queue.send { 4 } }
        gate.complete(Unit)
        first.await()
        assertEquals(2, second.await())
        assertEquals(4, fourth.await())
        val pending = queue.offer { awaitCancellation() }
        owner.cancel()
        testScheduler.runCurrent()
        assertTrue(pending.isCompleted)
        assertTrue(queue.offer { 5 }.isCancelled)
    }

    @Test fun `capacity one shutdown releases running buffered and suspended commands`() = runTest {
        val owner = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val queue = CommandQueue(owner, 1)
        val running = queue.offer { awaitCancellation() }
        testScheduler.runCurrent()
        val buffered = queue.offer { fail("Команда не должна начаться после остановки") }
        val sender = async { queue.send { fail("Отправитель должен получить отмену") } }
        testScheduler.runCurrent()
        assertTrue(listOf(running, buffered, sender).none { it.isCompleted })
        owner.cancel()
        testScheduler.runCurrent()
        assertTrue(listOf(running, buffered, sender).all { it.isCancelled })
    }

    @Test fun `undo preserves local source conflict when a newer remote version wins`() = runTest {
        val a = media("a")
        val s = Setup(this, listOf(a))
        val changed = a.copy(url = media("b").url)
        s.api.failSync = true
        s.repository.submit(Intent.Edit(EditFields(a, changed))).await()
        advanceUntilIdle()
        s.repository.submit(Intent.Delete(a.id, "d")).await()
        s.api.serverObjects = listOf(a.copy(changedAt = s.now.plusSeconds(5)).toStorageObject("other"))
        s.api.failSync = false
        s.repository.submit(Intent.Restore("d")).await()
        advanceUntilIdle()
        assertEquals(changed.url, s.onDisk().single().url)
        assertTrue(s.repository.work.value.any { it.status == "sourceConflict" })
    }

    @Test fun `response lost after PATCH refresh starts with fresh GET`() = runTest {
        val s = Setup(this)
        s.api.afterPatch = { throw java.net.SocketTimeoutException() }
        s.repository.save(media("late"))
        advanceUntilIdle()
        assertEquals(setOf("late"), s.serverTitles())
        assertEquals("late", s.onDisk().single().title)
        assertTrue(s.cache.pending().any { it.status == "dirty" })
        s.api.afterPatch = {}
        s.restart()
        s.repository.refreshFromBackend()
        assertEquals(listOf("fetchAll","sync","fetchAll","sync"), s.api.calls)
        assertTrue(s.cache.pending().none { it.status == "dirty" })
    }

    @Test fun `server must confirm deletion and local source change`() = runTest {
        val a = media("a")
        val s = Setup(this, listOf(a))
        s.api.serverObjects = listOf(a.toStorageObject("other"))
        s.repository.submit(Intent.Delete(a.id, "d")).await()
        s.api.afterPatch = { s.api.serverObjects = listOf(a.toStorageObject("other")) }
        advanceUntilIdle()
        assertTrue(s.onDisk().isEmpty())
        assertEquals("delete", s.cache.operation("d")?.status)
        s.api.afterPatch = {}
        s.repository.refreshFromBackend()
        assertEquals("done", s.cache.operation("d")?.status)
    }

    @Test fun `6 incompatible server answer retains new source for explicit resolution`() = runTest {
        val a = media("a")
        val s = Setup(this, listOf(a))
        s.api.serverObjects = listOf(a.copy(changedAt = s.now.plusSeconds(5)).toStorageObject("other"))
        val changed = a.copy(url = media("b").url)
        s.repository.submit(Intent.Edit(EditFields(a, changed))).await()
        advanceUntilIdle()
        val conflict = s.repository.work.value.single { it.status == "sourceConflict" }
        assertEquals(changed.url, s.onDisk().single().url)
        s.repository.submit(Intent.Resolve(conflict.token, true)).await()
        advanceUntilIdle()
        assertEquals(changed.url, s.api.serverObjects.single().toSavedMediaOrNull()?.url)
    }

    @Test fun `18 progress follows compatible newer metadata from tablet`() = runTest {
        val a = media("a").copy(localFileName = "v.mp4")
        val s = Setup(this, listOf(a))
        s.api.serverObjects = listOf(a.copy(changedAt = s.now, title = "tablet").toStorageObject("other"))
        repeat(30) { s.repository.checkpoint(a.id, "v.mp4", it, 60) }
        s.repository.refreshFromBackend()
        assertEquals("tablet", s.onDisk().single().title)
        assertEquals(29, s.onDisk().single().position.progressSeconds)
        assertEquals(s.now.epochSecond + 1, s.api.serverObjects.single().changedAt)
    }

    @Test fun `unreadable deletion journal defers HTTP and preserves local video`() = runTest {
        val a = media("a").copy(localFileName = "v.mp4")
        val s = Setup(this, listOf(a))
        s.deletionsFile.writeText("broken")
        assertTrue(runCatching { s.repository.refreshFromBackend() }.isFailure)
        assertTrue(s.api.calls.isEmpty())
        assertEquals(a, s.repository.getMedia(a.id))
        s.deletionsFile.writeText(a.id.toString())
        assertTrue(runCatching { s.repository.refreshFromBackend() }.exceptionOrNull() is Conflict)
        assertTrue("sync" !in s.api.calls)
        val conflict = s.repository.work.value.single { it.status == "conflict" }
        s.repository.submit(Intent.Resolve(conflict.token, true)).await()
        advanceUntilIdle()
        assertEquals(setOf("a"), s.serverTitles())
    }

    @Test fun `9 restart expires A but still offers B and rejects late undo A`() = runTest {
        val a = media("a")
        val b = media("b")
        val s = Setup(this, listOf(a,b))
        s.repository.submit(Intent.Delete(a.id,"a")).await()
        s.now = s.now.plusSeconds(3)
        s.repository.submit(Intent.Delete(b.id,"b")).await()
        s.now = s.now.plusSeconds(2)
        s.restart()
        testScheduler.runCurrent()
        assertTrue(s.repository.work.value.any { it.status == "clean" && it.id == a.id })
        assertTrue(runCatching { s.repository.submit(Intent.Restore("a")).await() }.isFailure)
        s.repository.submit(Intent.Restore("b")).await()
        advanceUntilIdle()
        assertEquals(b.id, s.onDisk().single().id)
    }
    @Test fun `recover file published just before process death without running downloader`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("publish").toFile()
        val files = com.example.offlineplayer.download.DownloadFiles(dir, StandardTestDispatcher(testScheduler))
        val s = Setup(this, storage = files)
        val a = media("a")
        try {
            s.repository.submit(Intent.Create(a)).await()
            val attempt = requireNotNull(s.cache.operation("download:${a.id}")).attempt()
            s.repository.begin(attempt)
            File(files.outputTemplate(attempt).replace("%(ext)s", "mp4")).writeText("video")
            val name = files.publish(attempt)
            s.restart()
            advanceUntilIdle()
            assertEquals(DownloadStatus.Completed, s.onDisk().single().downloadStatus)
            assertEquals(name, s.onDisk().single().localFileName)
            assertTrue(s.cache.operation("download:${a.id}") == null)
            files.resolve(name).delete()
            s.restart()
            advanceUntilIdle()
            assertEquals(DownloadStatus.Failed, s.onDisk().single().downloadStatus)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `delete and position and save commit while PATCH is blocked`() = runTest {
        val a = media("a").copy(localFileName = "a.mp4")
        val b = media("b")
        val s = Setup(this, listOf(a,b))
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        s.api.beforePatch = { entered.complete(Unit); gate.await() }
        val refresh = async { s.repository.refreshFromBackend() }
        entered.await()
        s.repository.checkpoint(a.id, "a.mp4", 13, 30)
        s.repository.submit(Intent.Delete(b.id, "b")).await()
        s.repository.save(media("c"))
        assertTrue(!refresh.isCompleted)
        assertEquals(13, s.repository.getMedia(a.id)?.position?.progressSeconds)
        assertTrue(s.repository.getMedia(b.id) == null)
        assertEquals(setOf("a","c"), s.repository.current().map { it.title }.toSet())
        assertEquals(3, s.onDisk().size)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(setOf("a","c"), s.serverTitles())
    }
    @Test fun `10 15 duplicate finish during offer and late player after undo leave file intact`() = runTest {
        val v = media("v").copy(localFileName = "v.mp4", downloadStatus = DownloadStatus.Completed)
        val s = Setup(this, listOf(v))
        val session = Session(v.id, v.generation, "v.mp4", "old")
        s.repository.open(session)
        s.repository.submit(Intent.Delete(v.id, "d")).await()
        s.repository.finish(Attempt(v.id, v.generation, "old"), DownloadStatus.Completed, "v.mp4")
        assertTrue(s.repository.work.value.none { it.status == "orphan" || it.status == "clean" })
        s.repository.submit(Intent.Restore("d")).await()
        s.repository.checkpoint(Checkpoint(session, 10, 23, 45, PositionEvent.Pause))
        assertEquals(v.position, s.onDisk().single().position)
        assertEquals(v.localFileName, s.onDisk().single().localFileName)
    }

    @Test fun `cancelled transport does not strand next refresh`() = runTest {
        val s = Setup(this)
        s.api.beforePatch = { throw CancellationException() }
        assertTrue(runCatching { s.repository.refreshFromBackend() }.exceptionOrNull() is CancellationException)
        s.api.beforePatch = {}
        s.repository.refreshFromBackend()
        assertEquals(SyncState.Idle, s.repository.syncState.value)
        assertEquals(2, s.api.calls.count { it == "sync" })
    }
}
