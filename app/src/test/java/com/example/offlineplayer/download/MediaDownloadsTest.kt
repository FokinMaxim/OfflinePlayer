package com.example.offlineplayer.download

import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.MediaType
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.testing.FakeMediaRepository
import com.example.offlineplayer.testing.FakeVideoDownloader
import com.example.offlineplayer.testing.media
import com.yausername.youtubedl_android.YoutubeDLException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MediaDownloadsTest {

    private val downloader = FakeVideoDownloader()
    private val directory = File(System.getProperty("java.io.tmpdir"), "offlineplayer-${UUID.randomUUID()}")

    /** Сколько раз очередь просила поднять сервис. */
    private var serviceRequests = 0

    /**
     * Рабочий цикл бесконечен, поэтому живёт не в области теста (иначе runTest ждал бы его
     * завершения) и не в backgroundScope (его работу advanceUntilIdle не исполняет) —
     * в своей, с тем же планировщиком. Её закрывает [cleanUp].
     */
    private var workerScope: CoroutineScope? = null

    @After
    fun cleanUp() {
        workerScope?.cancel()
        directory.deleteRecursively()
    }

    private fun TestScope.downloads(repository: FakeMediaRepository): MediaDownloads {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        repository.scope = scope
        workerScope = scope
        return MediaDownloads(
            repository = repository,
            downloader = downloader,
            files = DownloadFiles(directory, StandardTestDispatcher(testScheduler)),
            scope = scope,
            onWork = { serviceRequests++ }
        )
    }

    private fun FakeMediaRepository.stored(media: SavedMedia) = items.value.first { it.id == media.id }

    @Test
    fun `downloads go one at a time`() = runTest {
        val a = media("a")
        val b = media("b")
        val repository = FakeMediaRepository(listOf(a, b))
        val downloads = downloads(repository)

        downloads.enqueue(a)
        downloads.enqueue(b)
        advanceUntilIdle()

        assertEquals(listOf(a.id), downloader.startedIds)                        // вторая ждёт

        downloader.finish(a.id, "a.mp4")
        advanceUntilIdle()

        assertEquals(listOf(a.id, b.id), downloader.startedIds)
    }

    @Test
    fun `finished download is remembered with its file`() = runTest {
        val a = media("a")
        val repository = FakeMediaRepository(listOf(a))
        val downloads = downloads(repository)

        downloads.enqueue(a)
        advanceUntilIdle()
        assertEquals(DownloadStatus.Downloading, repository.stored(a).downloadStatus)

        downloader.finish(a.id, "a.mp4")
        advanceUntilIdle()

        assertEquals(DownloadStatus.Completed, repository.stored(a).downloadStatus)
        assertEquals("a.mp4", repository.stored(a).localFileName)
        assertNull(downloads.active.value)
        assertEquals(emptyMap<UUID, Int>(), downloads.progress.value)            // проценты не копятся
    }

    @Test
    fun `progress is visible while the download goes`() = runTest {
        val a = media("a")
        val downloads = downloads(FakeMediaRepository(listOf(a)))

        downloads.enqueue(a)
        advanceUntilIdle()
        downloader.reportProgress(a.id, 42)

        assertEquals(mapOf(a.id to 42), downloads.progress.value)
        assertEquals(ActiveDownload(id = a.id, title = "a", percent = 42), downloads.active.value)
    }

    @Test
    fun `the downloader is updated once before the first download`() = runTest {
        val a = media("a")
        val b = media("b")
        val downloads = downloads(FakeMediaRepository(listOf(a, b)))

        downloads.enqueue(a)
        advanceUntilIdle()
        downloader.finish(a.id, "a.mp4")
        downloads.enqueue(b)
        advanceUntilIdle()

        // Обновление дёргает сеть и меняет файл инструмента: один раз за запуск, перед работой.
        assertEquals(1, downloader.updateCalls)
        assertEquals(listOf(a.id, b.id), downloader.startedIds)
    }

    @Test
    fun `pause stops the download and returns the record to the queue`() = runTest {
        val a = media("a")
        val repository = FakeMediaRepository(listOf(a))
        val downloads = downloads(repository)

        downloads.enqueue(a)
        advanceUntilIdle()
        downloads.toggle(repository.stored(a))                                   // статус Downloading
        advanceUntilIdle()

        assertEquals(listOf(a.id), downloader.canceledIds)
        assertEquals(DownloadStatus.Queued, repository.stored(a).downloadStatus)
        assertFalse(downloads.busy.value)
    }

    @Test
    fun `paused download starts over when the user presses play`() = runTest {
        val a = media("a")
        val repository = FakeMediaRepository(listOf(a))
        val downloads = downloads(repository)

        downloads.enqueue(a)
        advanceUntilIdle()
        // Пауза и сразу play: старая загрузка ещё только разматывается после отмены,
        // и её завершение не должно снять уже поставленную новую заявку.
        downloads.stop(a.id)
        downloads.enqueue(a)
        advanceUntilIdle()

        assertEquals(listOf(a.id, a.id), downloader.startedIds)
        assertEquals(DownloadStatus.Downloading, repository.stored(a).downloadStatus)
    }

    @Test
    fun `pause before the download starts is not lost`() = runTest {
        val a = media("a")
        val repository = FakeMediaRepository(listOf(a))
        val downloads = downloads(repository)

        // Пользователь нажал паузу раньше, чем очередь успела дойти до записи: в этот момент
        // процесса yt-dlp ещё нет, и остановить его командой было бы нечем.
        downloads.enqueue(a)
        downloads.stop(a.id)
        advanceUntilIdle()

        assertTrue(downloader.startedIds.isEmpty())
        assertEquals(DownloadStatus.Queued, repository.stored(a).downloadStatus)
        assertFalse(downloads.busy.value)
    }

    @Test
    fun `a record can be paused while yt-dlp is being updated`() = runTest {
        val a = media("a")
        val repository = FakeMediaRepository(listOf(a))
        downloader.updateGate = CompletableDeferred()
        val downloads = downloads(repository)

        downloads.enqueue(a)
        advanceUntilIdle()

        // Обновление ходит в сеть и длится; процесса yt-dlp ещё нет, но запись уже в работе,
        // и пользователь должен видеть это и иметь возможность остановиться.
        assertTrue(downloader.startedIds.isEmpty())
        assertEquals(DownloadStatus.Downloading, repository.stored(a).downloadStatus)

        downloads.toggle(repository.stored(a))
        advanceUntilIdle()

        assertEquals(DownloadStatus.Queued, repository.stored(a).downloadStatus)
        assertFalse(downloads.busy.value)
    }

    @Test
    fun `unavailable format is explained without losing the saved card`() = runTest {
        val item = media("a")
        val repository = FakeMediaRepository(listOf(item))
        val downloads = downloads(repository)
        downloads.enqueue(item)
        advanceUntilIdle()

        downloader.fail(item.id, YoutubeDLException(
            "ERROR: [generic] sample: Requested format is not available. Use --list-formats"
        ).asDownloadError())
        advanceUntilIdle()

        assertEquals(DownloadStatus.Failed, repository.stored(item).downloadStatus)
        assertEquals("Для этой записи нет подходящего формата загрузки", downloads.errors.first())
    }

    @Test
    fun `failed download is marked and starts over on retry`() = runTest {
        val a = media("a")
        val repository = FakeMediaRepository(listOf(a))
        val downloads = downloads(repository)

        downloads.enqueue(a)
        advanceUntilIdle()
        downloader.fail(a.id, DownloadFailedException("нет сети"))
        advanceUntilIdle()

        assertEquals(DownloadStatus.Failed, repository.stored(a).downloadStatus)

        downloads.toggle(repository.stored(a))                                   // «Повторить»
        advanceUntilIdle()

        assertEquals(listOf(a.id, a.id), downloader.startedIds)
    }

    @Test
    fun `a broken downloader does not kill the queue`() = runTest {
        val a = media("a")
        val b = media("b")
        val repository = FakeMediaRepository(listOf(a, b))
        val downloads = downloads(repository)

        downloads.enqueue(a)
        advanceUntilIdle()
        downloader.crash(a.id, IllegalStateException("процесс yt-dlp упал"))
        advanceUntilIdle()

        assertEquals(DownloadStatus.Failed, repository.stored(a).downloadStatus)

        downloads.enqueue(b)                                                     // очередь жива
        advanceUntilIdle()
        assertEquals(listOf(a.id, b.id), downloader.startedIds)
    }

    @Test
    fun `a card deleted meanwhile does not stop the queue`() = runTest {
        val gone = media("gone")
        val b = media("b")
        val repository = FakeMediaRepository(listOf(b))                          // gone уже удалили
        val downloads = downloads(repository)

        downloads.enqueue(gone)
        downloads.enqueue(b)
        advanceUntilIdle()

        assertEquals(listOf(b.id), downloader.startedIds)
    }

    @Test
    fun `removing a card waits for the download and deletes the file`() = runTest {
        val a = media("a")
        val downloads = downloads(FakeMediaRepository(listOf(a)))
        directory.mkdirs()
        val file = File(directory, "${a.id}.mp4").also { it.createNewFile() }

        downloads.enqueue(a)
        advanceUntilIdle()
        downloads.stop(a.id)
        advanceUntilIdle()
        DownloadFiles(directory, StandardTestDispatcher(testScheduler)).delete(file.name, a.id, 1, true)

        assertEquals(listOf(a.id), downloader.canceledIds)                       // сначала остановили
        assertFalse(file.exists())
    }

    @Test
    fun `podcast is downloaded without the video track`() = runTest {
        val podcast = media("p").copy(type = MediaType.Podcast, isOnlyAudio = true)
        val video = media("v")
        val downloads = downloads(FakeMediaRepository(listOf(podcast, video)))

        downloads.enqueue(podcast)
        advanceUntilIdle()
        downloader.finish(podcast.id, "p.m4a")
        downloads.enqueue(video)
        advanceUntilIdle()

        assertEquals(true, downloader.audioOnlyById[podcast.id])
        assertEquals(false, downloader.audioOnlyById[video.id])
    }

    @Test
    fun `download interrupted by a restart waits for the user`() = runTest {
        // Процесс yt-dlp не пережил смерть приложения, а статус в кэше остался «качается».
        val interrupted = media("a").copy(downloadStatus = DownloadStatus.Downloading)
        val cache = com.example.offlineplayer.testing.FakeMediaCache(listOf(interrupted))
        val io = StandardTestDispatcher(testScheduler)
        val repository = com.example.offlineplayer.data.DefaultMediaRepository(
            cache, com.example.offlineplayer.testing.FakeMediaApi(),
            com.example.offlineplayer.data.DeviceIdStore(File(directory, "device"), io, backgroundScope),
            com.example.offlineplayer.data.PendingDeletions(File(directory, "pending"), io),
            { java.time.Instant.EPOCH }, backgroundScope
        )
        MediaDownloads(repository, downloader, DownloadFiles(directory, io), backgroundScope, {})
        testScheduler.runCurrent()
        assertEquals(DownloadStatus.Queued, repository.getMedia(interrupted.id)?.downloadStatus)
        assertTrue(downloader.startedIds.isEmpty())
    }

    @Test
    fun `a cache failure does not stop the queue`() = runTest {
        val a = media("a")
        val b = media("b")
        val repository = FakeMediaRepository(listOf(a, b))
        val downloads = downloads(repository)

        repository.failGetMedia = true
        downloads.enqueue(a)
        advanceUntilIdle()

        repository.failGetMedia = false
        downloads.enqueue(b)
        advanceUntilIdle()

        assertEquals(listOf(b.id), downloader.startedIds)
    }

    @Test
    fun `downloaded record is not downloaded again`() = runTest {
        val done = media("a").copy(downloadStatus = DownloadStatus.Completed, localFileName = "a.mp4")
        val downloads = downloads(FakeMediaRepository(listOf(done)))

        downloads.toggle(done)
        advanceUntilIdle()

        assertTrue(downloader.startedIds.isEmpty())
    }

    @Test
    fun `the service is asked for once per stretch of work`() = runTest {
        val a = media("a")
        val b = media("b")
        val downloads = downloads(FakeMediaRepository(listOf(a, b)))

        downloads.enqueue(a)
        downloads.enqueue(b)
        advanceUntilIdle()
        assertTrue(downloads.busy.value)
        assertEquals(1, serviceRequests)                                         // не на каждую запись

        downloader.finish(a.id, "a.mp4")
        advanceUntilIdle()
        assertTrue(downloads.busy.value)                                         // вторая ещё качается

        downloader.finish(b.id, "b.mp4")
        advanceUntilIdle()
        assertFalse(downloads.busy.value)
    }

    @Test
    fun `stopping everything empties the queue`() = runTest {
        val a = media("a")
        val b = media("b")
        val repository = FakeMediaRepository(listOf(a, b))
        val downloads = downloads(repository)

        downloads.enqueue(a)
        downloads.enqueue(b)
        advanceUntilIdle()
        downloads.stopAll()                                                      // кончилось время сервиса
        advanceUntilIdle()

        assertFalse(downloads.busy.value)
        assertEquals(listOf(a.id), downloader.startedIds)                        // вторая так и не началась
        assertEquals(DownloadStatus.Queued, repository.stored(a).downloadStatus)
    }
    @Test fun `13 two toggles before cancellation completes restart once`() = runTest {
        val item = media("a")
        val repository = FakeMediaRepository(listOf(item))
        val downloads = downloads(repository)
        downloads.enqueue(item)
        advanceUntilIdle()
        repeat(2) { downloads.toggle(repository.stored(item)) }
        advanceUntilIdle()
        assertEquals(listOf(item.id, item.id), downloader.startedIds)
    }
    @Test fun `7 stale progress cannot change the notification`() = runTest {
        val a = media("a")
        val downloads = downloads(FakeMediaRepository(listOf(a)))
        downloads.enqueue(a)
        advanceUntilIdle()
        downloads.stop(a.id)
        advanceUntilIdle()
        downloader.reportProgress(a.id, 95)
        assertTrue(downloads.progress.value.isEmpty())
        assertNull(downloads.active.value)
    }

    @Test fun `13 toggle also pauses a waiting request`() = runTest {
        val a = media("a")
        val b = media("b")
        val downloads = downloads(FakeMediaRepository(listOf(a,b)))
        downloads.enqueue(a)
        downloads.enqueue(b)
        advanceUntilIdle()
        downloads.toggle(b)
        downloader.finish(a.id, "a.mp4")
        advanceUntilIdle()
        assertEquals(listOf(a.id), downloader.startedIds)
    }
    @Test fun `20 new request while denial drains old work obtains its own service`() = runTest {
        val a = media("a")
        val b = media("b")
        val repo = FakeMediaRepository(listOf(a,b))
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        workerScope = scope
        repo.scope = scope
        val downloads = MediaDownloads(repo, downloader, DownloadFiles(directory, StandardTestDispatcher(testScheduler)),
            scope, { serviceRequests++ }, requireForeground = true)
        downloads.enqueue(a)
        testScheduler.runCurrent()
        downloads.denied()
        downloads.enqueue(b)
        testScheduler.runCurrent()
        assertEquals(2, serviceRequests)
        downloads.foreground()
        testScheduler.runCurrent()
        assertEquals(listOf(b.id), downloader.startedIds)
    }

    @Test fun `20 delayed foreground denial timeout and subsequent start`() = runTest {
        val a = media("a")
        val b = media("b")
        val repo = FakeMediaRepository(listOf(a,b))
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        workerScope = scope
        repo.scope = scope
        val downloads = MediaDownloads(repo, downloader, DownloadFiles(directory, StandardTestDispatcher(testScheduler)),
            scope, { serviceRequests++ }, requireForeground = true)
        downloads.enqueue(a)
        testScheduler.runCurrent()
        assertEquals(Protection.Starting, downloads.protection.value)
        assertTrue(downloader.startedIds.isEmpty())
        downloads.denied()
        testScheduler.runCurrent()
        assertFalse(downloads.busy.value)
        downloads.enqueue(a)
        advanceUntilIdle()
        assertEquals(Protection.TimedOut, downloads.protection.value)
        assertFalse(downloads.busy.value)
        downloads.enqueue(a)
        testScheduler.runCurrent()
        downloads.foreground()
        testScheduler.runCurrent()
        downloader.finish(a.id, "a.mp4")
        downloads.enqueue(b)
        testScheduler.runCurrent()
        if (downloads.protection.value == Protection.Starting) downloads.foreground()
        testScheduler.runCurrent()
        assertEquals(listOf(a.id, b.id), downloader.startedIds)
        downloads.timedOut()
        advanceUntilIdle()
        assertFalse(downloads.busy.value)
        assertTrue(b.id in downloader.canceledIds)
    }
}
