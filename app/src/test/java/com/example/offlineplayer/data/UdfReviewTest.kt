package com.example.offlineplayer.data

import androidx.lifecycle.viewModelScope
import com.example.offlineplayer.download.DownloadFiles
import com.example.offlineplayer.download.MediaDownloads
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.Operation
import com.example.offlineplayer.media.json
import com.example.offlineplayer.playback.PlaybackLibrary
import com.example.offlineplayer.state.LibraryAction
import com.example.offlineplayer.state.LibraryActionExecutor
import com.example.offlineplayer.testing.*
import com.example.offlineplayer.ui.list.LibraryViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.Instant

// Диагностические проверки ожидаемого поведения на существующих подменах проекта.
@OptIn(ExperimentalCoroutinesApi::class)
class UdfReviewTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val temporary = TemporaryFolder()
    private val now = Instant.ofEpochSecond(1_700_000_000)
    private val video = media("original").copy(
        changedAt = now.minusSeconds(30), localFileName = "movie.mp4",
        downloadStatus = DownloadStatus.Completed
    )
    private val api = FakeMediaApi(listOf(video.toStorageObject("phone")))
    private val cache = FakeMediaCache(listOf(video))
    private fun TestScope.repository(): DefaultMediaRepository = DefaultMediaRepository(
        cache, api, DeviceIdStore(temporary.newFile(), main.dispatcher, backgroundScope),
        PendingDeletions(temporary.newFile(), main.dispatcher),
        { now.plusMillis(testScheduler.currentTime) }, backgroundScope
    )

    @Test fun undoBeforeDeadlineWhilePatchIsSlow() = runTest {
        val repo = repository()
        val gate = CompletableDeferred<Unit>()
        api.beforePatch = { gate.await() }
        val refresh = repo.submit(Intent.Refresh)
        runCurrent()
        assertFalse(refresh.isCompleted)
        repo.submit(Intent.Delete(video.id, "d")).await()
        advanceTimeBy(4999)
        repo.submit(Intent.Restore("d")).await()
        gate.complete(Unit)
        refresh.await()
        advanceTimeBy(10000)
        assertEquals(video.id, cache.items.single().id)
        assertEquals(video.localFileName, cache.items.single().localFileName)
        assertTrue(cache.pending().none { it.status in setOf("offer", "delete", "clean") })
    }

    @Test fun exactlyAtDeadlineExpiryWins() = runTest {
        val repo = repository()
        repo.submit(Intent.Delete(video.id, "d")).await()
        advanceTimeBy(5000)
        val undo = repo.submit(Intent.Restore("d"))
        runCurrent()
        assertTrue(runCatching { undo.await() }.exceptionOrNull() is Conflict)
        assertTrue(cache.items.isEmpty())
        assertEquals(1, cache.pending().count { it.status == "clean" })
        assertTrue(api.serverObjects.isEmpty())
    }

    @Test fun expiryRecoversAfterTemporaryWriteFailure() = runTest {
        val repo = repository()
        repo.submit(Intent.Delete(video.id, "d")).await()
        cache.beforeCommit = { throw IOException("temporary disk failure") }
        advanceTimeBy(5100)
        assertEquals("finalizing", repo.work.value.single().status)
        cache.beforeCommit = {}
        advanceTimeBy(60000)
        repo.refreshFromBackend()
        runCurrent()
        val late = runCatching { repo.submit(Intent.Restore("d")).await() }.exceptionOrNull()
        assertTrue(late is Conflict)
        assertTrue(cache.items.isEmpty())
        assertFalse("Expired Undo is still visible", repo.work.value.any { it.status == "offer" })
        assertTrue(api.serverObjects.isEmpty())
    }

    @Test fun undoPreservesNewerMetadataFromOtherDevice() = runTest {
        val repo = repository()
        repo.refreshFromBackend()
        repo.submit(Intent.Delete(video.id, "d")).await()
        advanceTimeBy(1000)
        val edited = video.copy(title = "tablet", changedAt = now.plusSeconds(1))
        api.serverObjects = listOf(edited.toStorageObject("tablet"))
        advanceTimeBy(1000)
        repo.submit(Intent.Restore("d")).await()
        runCurrent()
        assertEquals("tablet", cache.items.single().title)
        assertEquals("tablet", api.serverObjects.single().toSavedMediaOrNull()?.title)
    }

    @Test fun refreshIndicatorEndsOnTransportCancellation() = runTest {
        val repo = repository()
        api.beforePatch = { throw CancellationException("transport") }
        val downloads = MediaDownloads(repo, FakeVideoDownloader(),
            DownloadFiles(temporary.root, main.dispatcher), backgroundScope, {})
        val vm = LibraryViewModel(repo, downloads, LibraryActionExecutor())
        try {
            runCurrent()
            assertTrue("sync reached PATCH", "sync" in api.calls)
            assertEquals(SyncState.Idle, repo.syncState.value)
            assertEquals(SyncState.Idle, vm.state.value.sync)
            assertFalse("isRefreshing=true after transport cancellation", vm.state.value.isRefreshing)
        } finally { vm.viewModelScope.cancel() }
    }

    @Test fun seekAfterReplayOnSameScreenIsPersisted() = runTest {
        // Проверяем события сессии. Декодирование реального файла покрывает PlaybackDeviceTest.
        temporary.newFile("movie.mp4").writeBytes(byteArrayOf(1))
        val repo = repository()
        val library = PlaybackLibrary(repo, DownloadFiles(temporary.root, main.dispatcher), backgroundScope)
        val source = library.open(video.id, library.requestOpen())
        val token = source.session.token
        library.save(token, 5000, 8, PositionEvent.Pause)
        runCurrent()
        assertEquals(5, cache.items.single().position.progressSeconds)
        library.save(token, 8104, 8, PositionEvent.Ended)
        runCurrent()
        assertEquals(0, cache.items.single().position.progressSeconds)
        library.save(token, 0, 8, PositionEvent.Seek)
        library.save(token, 3000, 8, PositionEvent.Pause)
        runCurrent()
        assertEquals(3, cache.items.single().position.progressSeconds)
    }

    @Test fun lateFailureOfFirstRefreshIsIgnoredAfterSecondSuccess() = runTest {
        val repo = FakeMediaRepository(listOf(video)).apply {
            refreshDelays = listOf(2000L, 200L)
        }
        val downloads = MediaDownloads(repo, FakeVideoDownloader(),
            DownloadFiles(temporary.root, main.dispatcher), backgroundScope, {})
        val vm = LibraryViewModel(repo, downloads, LibraryActionExecutor())
        val events = mutableListOf<Any>()
        backgroundScope.launch { vm.events.collect { events.add(it) } }
        try {
            runCurrent()
            vm.onAction(LibraryAction.Refresh)
            advanceTimeBy(300)
            assertEquals(2, vm.state.value.refreshRequestId)
            assertFalse(vm.state.value.isRefreshing)
            repo.failRefresh = true
            advanceTimeBy(2000)
            assertTrue(events.isEmpty())
            assertFalse(vm.state.value.isRefreshing)
            assertEquals(video, vm.state.value.items.single())
        } finally {
            vm.viewModelScope.cancel()
            repo.scope.cancel()
        }
    }

    @Test fun pendingDeleteIsVisibleWhileQueueIsBlocked() = runTest {
        val repo = repository()
        val downloads = MediaDownloads(repo, FakeVideoDownloader(),
            DownloadFiles(temporary.root, main.dispatcher), backgroundScope, {})
        val vm = LibraryViewModel(repo, downloads, LibraryActionExecutor())
        val gate = CompletableDeferred<Unit>()
        try {
            runCurrent()
            cache.beforeCommit = { gate.await() }
            val barrier = backgroundScope.launch { repo.checkpoint(video.id, "movie.mp4", 2, 8) }
            runCurrent()
            assertFalse(barrier.isCompleted)
            val before = vm.state.value
            assertEquals(video.id, before.items.single().id)
            vm.onAction(LibraryAction.DeleteMedia(video.id, "d"))
            advanceTimeBy(1000)
            val after = vm.state.value
            assertEquals(Intent.Delete(video.id, "d"), after.pending.single())
            assertTrue(after.visibleItems.isEmpty())
            assertTrue("No observable state change for one second after Delete", before != after)
        } finally {
            gate.complete(Unit)
            runCurrent()
            vm.viewModelScope.cancel()
        }
    }

    @Test fun previousRoomV2SnapshotCanStillBeRestored() = runTest {
        cache.transaction {
            cache.delete(video.id)
            cache.record(Operation("old", "offer", cache.nextVersion(), video.id.toString(),
                video.generation, now.toEpochMilli() + 5000, video.json.toString()))
        }
        val repo = repository()
        repo.submit(Intent.Restore("old")).await()
        advanceTimeBy(6000)
        val restored = requireNotNull(repo.getMedia(video.id))
        assertEquals(video.changedAt, restored.changedAt)
        assertEquals(video.localFileName, restored.localFileName)
        assertTrue(cache.pending().none { it.status == "clean" })
    }

    @Test fun hiddenRowCannotBeUpdatedOrOpenedUntilUndo() = runTest {
        val repo = repository()
        repo.submit(Intent.Delete(video.id, "d")).await()
        assertEquals(video, cache.get(video.id))
        assertNull(repo.getMedia(video.id))
        val session = Session(video.id, video.generation, "movie.mp4", "test")
        assertTrue(runCatching { repo.open(session) }.exceptionOrNull() is IOException)
        val edit = Intent.Edit(EditFields(video, video.copy(title = "stale")))
        assertTrue(runCatching { repo.submit(edit).await() }.exceptionOrNull() is Conflict)
        repo.submit(Intent.Restore("d")).await()
        assertEquals(video.title, repo.open(session).title)
    }
}
