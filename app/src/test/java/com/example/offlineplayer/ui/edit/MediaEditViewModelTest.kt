package com.example.offlineplayer.ui.edit

import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.download.DownloadFiles
import com.example.offlineplayer.download.MediaDownloads
import com.example.offlineplayer.download.asDownloadError
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.testing.FakeMediaRepository
import com.example.offlineplayer.testing.FakeVideoDownloader
import com.example.offlineplayer.testing.MainDispatcherRule
import com.example.offlineplayer.testing.media
import com.yausername.youtubedl_android.YoutubeDLException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URI
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MediaEditViewModelTest {

    @get:Rule
    val mainRule = MainDispatcherRule()

    private val a = media("a")

    private val downloader = FakeVideoDownloader()
    private val downloadDirectory = File(System.getProperty("java.io.tmpdir"), "editor-vm-${UUID.randomUUID()}")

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

    private fun viewModel(mediaId: UUID?, repository: FakeMediaRepository): MediaEditViewModel {
        downloads(repository)
        return MediaEditViewModel(mediaId, repository, downloader)
    }

    private fun editing(state: MediaEditState) = state as MediaEditState.Editing

    @Test
    fun `new record opens the empty form at once`() = runTest {
        val vm = viewModel(mediaId = null, repository = FakeMediaRepository())

        assertEquals(MediaEditState.Editing(initial = null), vm.state.value)
    }

    @Test
    fun `existing record is loaded by id`() = runTest {
        val vm = viewModel(mediaId = a.id, repository = FakeMediaRepository(listOf(a)))
        assertEquals(MediaEditState.Loading, vm.state.value)

        advanceUntilIdle()

        assertEquals(MediaEditState.Editing(initial = a), vm.state.value)
    }

    @Test
    fun `missing record leads to NotFound`() = runTest {
        val vm = viewModel(mediaId = UUID.randomUUID(), repository = FakeMediaRepository(listOf(a)))

        advanceUntilIdle()

        assertEquals(MediaEditState.NotFound, vm.state.value)
    }

    @Test
    fun `save shows progress, stores the record and reports Saved`() = runTest {
        val repository = FakeMediaRepository()
        val vm = viewModel(mediaId = null, repository = repository)

        vm.save(a)
        assertTrue(editing(vm.state.value).isSaving)

        assertEquals(MediaEditState.Saved, vm.state.first { it == MediaEditState.Saved })
        assertEquals(a.id, repository.items.value.single().id)
        advanceUntilIdle()
        assertEquals(listOf(a.copy(downloadStatus = DownloadStatus.Downloading)), repository.items.value)
    }

    @Test
    fun `double tap on save stores the record once`() = runTest {
        val repository = FakeMediaRepository()
        val vm = viewModel(mediaId = null, repository = repository)

        vm.save(a)
        vm.save(a)
        advanceUntilIdle()

        assertEquals(1, repository.saveCalls)
    }

    @Test
    fun `failed save keeps the form open and reports the error`() = runTest {
        val repository = FakeMediaRepository().apply { failSave = true }
        val vm = viewModel(mediaId = null, repository = repository)

        vm.save(a)

        assertTrue(vm.events.first() is MediaEditEvent.ShowError)
        assertFalse(editing(vm.state.value).isSaving)
    }

    @Test
    fun `the link is checked after a pause, and only the last one`() = runTest {
        val vm = viewModel(mediaId = null, repository = FakeMediaRepository())

        vm.onUrlChanged("https://youtu.be/one")
        advanceTimeBy(400)
        assertTrue("проверка не должна идти, пока ссылку ещё набирают", downloader.checkedUrls.isEmpty())

        vm.onUrlChanged("https://youtu.be/two")
        advanceUntilIdle()

        assertEquals(listOf("https://youtu.be/two"), downloader.checkedUrls)
    }

    @Test
    fun `the found video is reported with its title`() = runTest {
        val vm = viewModel(mediaId = null, repository = FakeMediaRepository())

        vm.onUrlChanged("https://youtu.be/one")
        advanceUntilIdle()

        assertEquals(UrlCheck.Found("Ролик", 60), editing(vm.state.value).urlCheck)
    }

    @Test
    fun `an unknown link is reported as such`() = runTest {
        downloader.info = null
        val vm = viewModel(mediaId = null, repository = FakeMediaRepository())

        vm.onUrlChanged("https://youtu.be/one")
        advanceUntilIdle()

        val check = editing(vm.state.value).urlCheck
        assertEquals(UrlCheck.NotFound("Ролик не найден"), check)
    }

    @Test
    fun `a site verification challenge explains the failure and the next link still works`() = runTest {
        downloader.infoFailure = YoutubeDLException(
            "ERROR: [youtube] abc: Sign in to confirm you’re not a bot. https://example.org/?private=1"
        ).asDownloadError()
        val vm = viewModel(null, FakeMediaRepository())

        vm.onUrlChanged("https://youtu.be/one")
        advanceUntilIdle()

        val check = editing(vm.state.value).urlCheck as UrlCheck.NotFound
        assertTrue(check.message.contains("подтвердить"))
        assertFalse(check.message.contains("private"))
        downloader.infoFailure = null
        vm.onUrlChanged("https://youtu.be/two")
        advanceUntilIdle()
        assertEquals(UrlCheck.Found("Ролик", 60), editing(vm.state.value).urlCheck)
    }

    @Test
    fun `half-typed text is not checked`() = runTest {
        val vm = viewModel(mediaId = null, repository = FakeMediaRepository())

        vm.onUrlChanged("http")
        advanceUntilIdle()

        assertTrue(downloader.checkedUrls.isEmpty())
        assertEquals(UrlCheck.Idle, editing(vm.state.value).urlCheck)
    }

    @Test
    fun `a new record starts downloading right after it is saved`() = runTest {
        val repository = FakeMediaRepository()
        val vm = viewModel(mediaId = null, repository = repository)

        vm.save(a)
        advanceUntilIdle()

        assertEquals(listOf(a.id), downloader.startedIds)
    }

    @Test
    fun `a new link throws away the old file and downloads again`() = runTest {
        val downloaded = a.copy(downloadStatus = DownloadStatus.Completed, localFileName = "a.mp4")
        val repository = FakeMediaRepository(listOf(downloaded))
        val file = File(downloadDirectory.apply { mkdirs() }, "a.mp4").apply { writeText("video") }
        val vm = viewModel(mediaId = a.id, repository = repository)
        advanceUntilIdle()

        vm.save(downloaded.copy(url = URI.create("https://youtu.be/another")))
        advanceUntilIdle()

        assertFalse(file.exists())
        val stored = repository.items.value.single()
        assertEquals(DownloadStatus.Downloading, stored.downloadStatus)
        assertEquals(listOf(a.id), downloader.startedIds)
    }

    @Test
    fun `editing does not take the download status back`() = runTest {
        // Открыли редактор, пока ролик ещё качался...
        val repository = FakeMediaRepository(listOf(a))
        val vm = viewModel(mediaId = a.id, repository = repository)
        advanceUntilIdle()

        // ...а пока правили название, загрузка закончилась.
        repository.updateDownload(a.id, DownloadStatus.Completed, "a.mp4")

        vm.save(a.copy(title = "другое название"))
        advanceUntilIdle()

        val stored = repository.items.value.single()
        assertEquals("другое название", stored.title)
        assertEquals(DownloadStatus.Completed, stored.downloadStatus)
        assertEquals("a.mp4", stored.localFileName)
    }

    @Test
    fun `a broken downloader does not take the link check down with it`() = runTest {
        downloader.infoFailure = IllegalStateException("библиотека сломалась")
        val vm = viewModel(mediaId = null, repository = FakeMediaRepository())

        vm.onUrlChanged("https://youtu.be/one")

        // Падения нет, подписка жива: следующая ссылка проверяется как ни в чём не бывало.
        advanceUntilIdle()
        downloader.infoFailure = null
        vm.onUrlChanged("https://youtu.be/two")
        advanceUntilIdle()

        assertEquals(UrlCheck.Found("Ролик", 60), editing(vm.state.value).urlCheck)
    }

    @Test
    fun `a new link clears the stale answer at once`() = runTest {
        val vm = viewModel(mediaId = null, repository = FakeMediaRepository())
        vm.onUrlChanged("https://youtu.be/one")
        advanceUntilIdle()

        vm.onUrlChanged("https://youtu.be/two")

        assertEquals(UrlCheck.Idle, editing(vm.state.value).urlCheck)
    }

    @Test
    fun `editing a downloaded record does not download it again`() = runTest {
        val downloaded = a.copy(downloadStatus = DownloadStatus.Completed, localFileName = "a.mp4")
        val repository = FakeMediaRepository(listOf(downloaded))
        val vm = viewModel(mediaId = a.id, repository = repository)
        advanceUntilIdle()

        vm.save(downloaded.copy(title = "другое название"))
        advanceUntilIdle()

        assertTrue(downloader.startedIds.isEmpty())
        assertEquals(DownloadStatus.Completed, repository.items.value.single().downloadStatus)
    }
    @Test fun `14 A B A checks A again`() = runTest {
        val vm = viewModel(null, FakeMediaRepository())
        vm.onUrlChanged(a.url.toString())
        advanceUntilIdle()
        vm.onUrlChanged("https://example.org/b")
        advanceTimeBy(10)
        vm.onUrlChanged(a.url.toString())
        advanceUntilIdle()
        assertEquals(2, downloader.checkedUrls.size)
    }
    @Test fun `14 completion A during debounce B cannot repopulate the form`() = runTest {
        val vm = viewModel(null, FakeMediaRepository())
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        downloader.checkGate = gate
        vm.onUrlChanged(a.url.toString())
        advanceTimeBy(801)
        assertEquals(UrlCheck.Checking, editing(vm.state.value).urlCheck)
        vm.onUrlChanged("https://example.org/b")
        gate.complete(Unit)
        advanceTimeBy(400)
        assertEquals(UrlCheck.Idle, editing(vm.state.value).urlCheck)
        advanceUntilIdle()
        assertTrue(editing(vm.state.value).urlCheck is UrlCheck.Found)
    }
}
