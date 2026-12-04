package com.example.offlineplayer.data

import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.MediaStorage
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.network.StorageObjectDto
import com.example.offlineplayer.testing.FakeMediaApi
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
        val file: File = File.createTempFile("repo", ".json").apply { deleteOnExit() }
        private val idFile = File.createTempFile("device", ".id").apply { delete(); deleteOnExit() }
        private val deletionsFile = File.createTempFile("deletions", ".txt").apply { delete(); deleteOnExit() }
        var now: Instant = Instant.ofEpochSecond(1_700_000_000)

        init {
            MediaStorage(file).also { storage -> initial.forEach(storage::add); storage.save() }
        }

        var repository: DefaultMediaRepository = create()
            private set

        /** Новый экземпляр поверх тех же файлов — как после перезапуска приложения. */
        fun restart() {
            repository = create()
        }

        private fun create(): DefaultMediaRepository {
            val io = StandardTestDispatcher(scope.testScheduler)
            return DefaultMediaRepository(
                cache = MediaCache(MediaStorage(file), io),
                api = api,
                deviceIdStore = DeviceIdStore(idFile, io),
                pendingDeletions = PendingDeletions(deletionsFile, io),
                clock = { now },
                syncScope = scope
            )
        }

        fun onDisk(): List<SavedMedia> = MediaStorage(file).also { it.load() }.items
        fun serverTitles(): Set<String> = api.serverObjects.mapNotNull { it.toSavedMediaOrNull()?.title }.toSet()
    }

    private suspend fun DefaultMediaRepository.current() = observeLibrary().first()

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
}
