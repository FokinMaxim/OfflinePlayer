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
import kotlinx.coroutines.launch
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
        val api: FakeMediaApi = FakeMediaApi()
    ) {
        private val idFile = File.createTempFile("device", ".id").apply { delete(); deleteOnExit() }
        private val deletionsFile = File.createTempFile("deletions", ".txt").apply { delete(); deleteOnExit() }
        var now: Instant = Instant.ofEpochSecond(1_700_000_000)

        /** Переживает пересоздание репозитория — как база переживает перезапуск приложения. */
        private val cache = FakeMediaCache(initial)

        var repository: DefaultMediaRepository = create()
            private set

        /** Новый экземпляр поверх того же хранилища — как после перезапуска приложения. */
        fun restart() {
            repository = create()
        }

        private fun create(): DefaultMediaRepository {
            val io = StandardTestDispatcher(scope.testScheduler)
            return DefaultMediaRepository(
                cache = cache,
                api = api,
                deviceIdStore = DeviceIdStore(idFile, io),
                pendingDeletions = PendingDeletions(deletionsFile, io),
                clock = { now },
                syncScope = scope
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
        s.repository.delete(video.id)
        assertTrue(s.onDisk().isEmpty())
        s.repository.save(video)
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
    @Test fun `1 delete after GET cannot return in two cycles`() = runTest {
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
}
