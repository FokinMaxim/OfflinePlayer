package com.example.offlineplayer.playback

import com.example.offlineplayer.download.DownloadFiles
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.testing.FakeMediaRepository
import com.example.offlineplayer.testing.MainDispatcherRule
import com.example.offlineplayer.testing.media
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException

class PlaybackLibraryTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun `16 controller connecting last cannot displace newer screen of same video`() = runTest {
        val file = File.createTempFile("session", ".mp4")
        try {
            file.writeText("video")
            val item = media("a").copy(localFileName = file.name, downloadStatus = DownloadStatus.Completed)
            val repo = FakeMediaRepository(listOf(item))
            val files = DownloadFiles(requireNotNull(file.parentFile), main.dispatcher)
            val library = PlaybackLibrary(repo, files, backgroundScope)
            val first = library.open(item.id, library.requestOpen())
            val delayed = library.requestOpen()
            val active = library.open(item.id, library.requestOpen())
            assertFalse(library.owns(first))
            assertTrue(runCatching { library.open(item.id, delayed) }.exceptionOrNull() is IOException)
            assertTrue(library.owns(active))
            val pending = library.requestOpen()
            repo.delete(item.id)
            assertTrue(runCatching { library.open(item.id, pending) }.exceptionOrNull() is IOException)
        } finally {
            file.delete()
        }
    }

    @Test fun `controller error cannot be cleared by a late connection`() {
        val connecting = PlaybackState.Connecting
        val error = reducePlayback(connecting, PlaybackAction.Failure("Ошибка подключения"))
        assertEquals(PlaybackState.Failed("Ошибка подключения", null), error)
        assertSame(error, reducePlayback(error, PlaybackAction.Connected))
        assertSame(error, reducePlayback(error, PlaybackAction.PlayerReady))
    }
}
