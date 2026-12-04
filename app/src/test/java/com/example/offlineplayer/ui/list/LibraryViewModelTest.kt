package com.example.offlineplayer.ui.list

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.offlineplayer.data.DefaultMediaRepository
import com.example.offlineplayer.data.DeviceIdStore
import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.data.PendingDeletions
import com.example.offlineplayer.download.DownloadFiles
import com.example.offlineplayer.download.MediaDownloads
import com.example.offlineplayer.network.AuthException
import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.MediaStorage
import com.example.offlineplayer.state.LibraryAction
import com.example.offlineplayer.state.LibraryActionExecutor
import com.example.offlineplayer.testing.FakeMediaApi
import com.example.offlineplayer.testing.FakeMediaRepository
import com.example.offlineplayer.testing.FakeVideoDownloader
import com.example.offlineplayer.testing.MainDispatcherRule
import com.example.offlineplayer.testing.media
import com.example.offlineplayer.ui.edit.MediaEditEvent
import com.example.offlineplayer.ui.edit.MediaEditViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelTest {

    @get:Rule
    val mainRule = MainDispatcherRule()

    private val a = media("a", 1_000)
    private val b = media("b", 2_000)

    private val downloader = FakeVideoDownloader()
    private val downloadDirectory = File(System.getProperty("java.io.tmpdir"), "library-vm-${UUID.randomUUID()}")

    /** Рабочий цикл очереди бесконечен, поэтому живёт в своей области — её закрывает [cleanUp]. */
    private var queueScope: CoroutineScope? = null

    @After
    fun cleanUp() {
        queueScope?.cancel()
        downloadDirectory.deleteRecursively()
    }

    private fun downloads(repository: MediaRepository): MediaDownloads {
        val scope = CoroutineScope(mainRule.dispatcher + Job())
        queueScope = scope
        return MediaDownloads(
            repository = repository,
            downloader = downloader,
            files = DownloadFiles(downloadDirectory, mainRule.dispatcher),
            scope = scope,
            onWork = { }
        )
    }

    private fun viewModel(repository: FakeMediaRepository) =
        LibraryViewModel(repository, downloads(repository), LibraryActionExecutor())

    /** Подписчик событий, пока идёт тест (как экран, который всё время виден). */
    private fun TestScope.eventsOf(viewModel: LibraryViewModel): List<LibraryEvent> {
        val events = mutableListOf<LibraryEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.events.toList(events) }
        return events
    }

    @Test
    fun `state shows the library from the repository, newest first`() = runTest {
        val vm = viewModel(FakeMediaRepository(listOf(a, b)))
        assertTrue(vm.state.value.isLoading)

        advanceUntilIdle()

        assertEquals(listOf(b, a), vm.state.value.items)
        assertFalse(vm.state.value.isLoading)
    }

    @Test
    fun `opening the library starts a sync`() = runTest {
        val repository = FakeMediaRepository().apply { refreshDelays = listOf(1_000) }
        val vm = viewModel(repository)
        advanceTimeBy(500)

        assertTrue(vm.state.value.isRefreshing)
        advanceUntilIdle()
        assertFalse(vm.state.value.isRefreshing)
    }

    @Test
    fun `failed refresh keeps the items and reports the error exactly once`() = runTest {
        val repository = FakeMediaRepository(listOf(a))
        val vm = viewModel(repository)
        val events = eventsOf(vm)
        advanceUntilIdle()                                 // синхронизация при открытии прошла
        repository.failRefresh = true

        vm.onAction(LibraryAction.RefreshRequested)
        assertTrue(vm.state.value.isRefreshing)
        advanceUntilIdle()

        assertEquals(listOf(a), vm.state.value.items)
        assertFalse(vm.state.value.isRefreshing)
        assertEquals(1, events.size)
        assertTrue(events.single() is LibraryEvent.ShowError)
    }

    @Test
    fun `error is not shown again to a new subscriber after rotation`() = runTest {
        val vm = viewModel(FakeMediaRepository(listOf(a)).apply { failRefresh = true })
        advanceUntilIdle()                                 // синхронизация при открытии упала

        // Ошибка случилась, пока экрана не было (поворот): Channel её дождался.
        val firstScreen = vm.events.first()
        assertTrue(firstScreen is LibraryEvent.ShowError)

        // Экран пересоздан ещё раз: старая ошибка не повторяется.
        val secondScreen = eventsOf(vm)
        advanceUntilIdle()
        assertTrue(secondScreen.isEmpty())
    }

    @Test
    fun `slow answer to the first refresh does not turn the indicator off`() = runTest {
        val repository = FakeMediaRepository().apply { refreshDelays = listOf(0, 200, 2_000) }
        val vm = viewModel(repository)
        advanceUntilIdle()                                 // синхронизация при открытии

        vm.onAction(LibraryAction.RefreshRequested)
        vm.onAction(LibraryAction.RefreshRequested)
        advanceTimeBy(300)                                 // первое закончилось, второе ещё идёт
        assertTrue(vm.state.value.isRefreshing)

        advanceUntilIdle()
        assertFalse(vm.state.value.isRefreshing)
    }

    @Test
    fun `closing the screen cancels the refresh without an error`() = runTest {
        val repository = FakeMediaRepository().apply { refreshDelays = listOf(5_000) }
        val store = ViewModelStore()
        val factory = viewModelFactory { initializer { viewModel(repository) } }
        val vm = ViewModelProvider(store, factory)[LibraryViewModel::class.java]
        val events = eventsOf(vm)

        advanceTimeBy(1_000)                               // синхронизация при открытии ещё идёт
        store.clear()                                      // экран закрыт насовсем → onCleared
        advanceUntilIdle()

        assertEquals(1, repository.cancelledRefreshes)
        assertTrue(events.isEmpty())                       // отмена не превратилась в «ошибку»
    }

    @Test
    fun `delete and undo go through the repository`() = runTest {
        val repository = FakeMediaRepository(listOf(a, b))
        val vm = viewModel(repository)
        advanceUntilIdle()

        vm.onAction(LibraryAction.DeleteClicked(a.id))
        assertEquals(listOf(b), vm.state.value.items)      // строка уехала сразу, до репозитория
        advanceUntilIdle()
        assertEquals(listOf(b), repository.items.value)
        assertEquals(a, vm.state.value.lastDeleted)

        vm.onAction(LibraryAction.UndoDeleteClicked(a))
        advanceUntilIdle()
        assertEquals(listOf(b, a), vm.state.value.items)
        assertNull(vm.state.value.lastDeleted)
    }

    @Test
    fun `a click on the button starts the download and its progress reaches the state`() = runTest {
        val repository = FakeMediaRepository(listOf(a))
        val vm = viewModel(repository)
        advanceUntilIdle()

        vm.onAction(LibraryAction.DownloadClicked(a))
        advanceUntilIdle()
        assertEquals(listOf(a.id), downloader.startedIds)

        downloader.reportProgress(a.id, 42)
        advanceUntilIdle()
        assertEquals(mapOf(a.id to 42), vm.state.value.progressById)
    }

    @Test
    fun `a second click pauses the download`() = runTest {
        val repository = FakeMediaRepository(listOf(a))
        val vm = viewModel(repository)
        advanceUntilIdle()

        vm.onAction(LibraryAction.DownloadClicked(a))
        advanceUntilIdle()

        // Кнопку нажимают на той записи, что сейчас в списке: она уже в статусе «качается».
        vm.onAction(LibraryAction.DownloadClicked(vm.state.value.items.single()))
        advanceUntilIdle()

        assertEquals(listOf(a.id), downloader.canceledIds)
        assertTrue(vm.state.value.progressById.isEmpty())
    }

    @Test
    fun `the file is deleted only when the undo offer is gone`() = runTest {
        val repository = FakeMediaRepository(listOf(a))
        val vm = viewModel(repository)
        advanceUntilIdle()
        val file = File(downloadDirectory.apply { mkdirs() }, "${a.id}.mp4").apply { writeText("video") }

        vm.onAction(LibraryAction.DeleteClicked(a.id))
        advanceUntilIdle()
        assertTrue("отмена вернёт карточку — файл ещё нужен", file.exists())

        vm.onAction(LibraryAction.UndoOfferDismissed(a))
        advanceUntilIdle()
        assertFalse(file.exists())
    }

    @Test
    fun `background sync error is shown once with a clear message`() = runTest {
        val repository = FakeMediaRepository(listOf(a))
        val vm = viewModel(repository)
        val events = eventsOf(vm)
        advanceUntilIdle()

        repository.failBackgroundSync(AuthException())
        advanceUntilIdle()

        val message = (events.single() as LibraryEvent.ShowError).message
        assertTrue(message.contains("токен"))
    }

    @Test
    fun `record saved in the editor appears in the list by itself`() = runTest {
        // Настоящий репозиторий, общий для двух экранов, как в AppGraph.
        val file = File.createTempFile("library-vm", ".json").apply { deleteOnExit() }
        val idFile = File.createTempFile("device", ".id").apply { delete(); deleteOnExit() }
        val deletionsFile = File.createTempFile("deletions", ".txt").apply { delete(); deleteOnExit() }
        val repository = DefaultMediaRepository(
            cache = MediaCache(MediaStorage(file), mainRule.dispatcher),
            api = FakeMediaApi(),
            deviceIdStore = DeviceIdStore(idFile, mainRule.dispatcher),
            pendingDeletions = PendingDeletions(deletionsFile, mainRule.dispatcher),
            clock = { Instant.ofEpochSecond(1_700_000_000) },
            syncScope = backgroundScope
        )
        val queue = downloads(repository)
        val list = LibraryViewModel(repository, queue, LibraryActionExecutor())
        val editor = MediaEditViewModel(
            mediaId = null,
            repository = repository,
            downloader = downloader,
            downloads = queue
        )
        advanceUntilIdle()

        editor.save(a)
        assertEquals(MediaEditEvent.Saved, editor.events.first())

        assertEquals(listOf("a"), list.state.value.items.map { it.title })    // без «Обновить»
    }
}
