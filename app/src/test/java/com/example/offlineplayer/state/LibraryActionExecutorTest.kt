package com.example.offlineplayer.state

import com.example.offlineplayer.media.SavedMedia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.time.Instant
import java.util.UUID

class LibraryActionExecutorTest {

    private val executor = LibraryActionExecutor()

    private fun media(title: String, downloadedAtMillis: Long) = SavedMedia(
        url = URI.create("https://youtu.be/$title"),
        title = title,
        downloadedAt = Instant.ofEpochMilli(downloadedAtMillis)
    )

    private val a = media("a", 1_000)
    private val b = media("b", 2_000)
    private val c = media("c", 3_000)

    @Test
    fun `delete waits for the local commit`() {
        val before = LibraryState(items = listOf(b, a))

        val after = executor.execute(before, LibraryAction.DeleteMedia(a.id))

        assertEquals(before.items, after.items)
        assertNull(after.offer)
        assertEquals(listOf(b), after.visibleItems)
        assertTrue(after.pending.single() is com.example.offlineplayer.data.Intent.Delete)
    }

    @Test
    fun `delete of an unknown id leaves the state unchanged`() {
        val before = LibraryState(items = listOf(b, a))

        assertSame(before, executor.execute(before, LibraryAction.DeleteMedia(UUID.randomUUID())))
    }

    @Test
    fun `undo does not optimistically restore a snapshot`() {
        val offer = com.example.offlineplayer.media.Operation("token", "offer", 1, b.id.toString())
        val before = LibraryState(items = listOf(c, a), offer = offer)
        val after = executor.execute(before, LibraryAction.UndoDelete("token"))
        assertEquals(before.items, after.items)
        assertEquals(com.example.offlineplayer.data.Intent.Restore("token"), after.pending.single())
    }

    @Test
    fun `changed library is sorted newest first and ends the first load`() {
        val before = LibraryState(isLoading = true)

        val after = executor.execute(before, LibraryAction.LibraryChanged(listOf(a, c, b)))

        assertEquals(listOf(c, b, a), after.items)
        assertFalse(after.isLoading)
    }

    @Test
    fun `changed library replaces an edited item`() {
        val before = LibraryState(items = listOf(b, a))

        val after = executor.execute(before, LibraryAction.LibraryChanged(listOf(a.copy(title = "a-edited"), b)))

        assertEquals(listOf("b", "a-edited"), after.items.map { it.title })
    }

    @Test
    fun `refresh turns the indicator on and numbers the request`() {
        val after = executor.execute(LibraryState(), LibraryAction.Refresh)

        assertTrue(after.isRefreshing)
        assertEquals(1, after.refreshRequestId)
    }

    @Test
    fun `finish of the latest refresh turns the indicator off`() {
        val before = LibraryState(awaitingRefresh = true, refreshRequestId = 2)

        assertFalse(executor.execute(before, LibraryAction.RefreshFinished(2)).isRefreshing)
    }

    @Test
    fun `finish of a stale refresh is ignored`() {
        val before = LibraryState(items = listOf(c), awaitingRefresh = true, refreshRequestId = 2)

        assertSame(before, executor.execute(before, LibraryAction.RefreshFinished(1)))
    }

    @Test
    fun `stale undo cannot restore another token`() {
        val before = LibraryState(offer = com.example.offlineplayer.media.Operation("b", "offer", 1))
        assertSame(before, executor.execute(before, LibraryAction.UndoDelete("a")))
    }

    @Test
    fun `progress of the running download gets into the state`() {
        val progress = mapOf(a.id to 42)

        val after = executor.execute(LibraryState(), LibraryAction.DownloadProgressChanged(progress))

        assertEquals(progress, after.progressById)
    }

    @Test
    fun `download remembers the requested attempt until acknowledged`() {
        val before = LibraryState(items = listOf(a))

        val after = executor.execute(before, LibraryAction.ToggleDownload(a))
        assertTrue(after.pending.single() is com.example.offlineplayer.data.Intent.Start)
        assertEquals(before, executor.execute(after, LibraryAction.OperationFinished(after.pending.single(), null)))
    }

    @Test fun `two quick toggles pause the exact pending attempt`() {
        val before = LibraryState(items = listOf(a))
        val start = executor.execute(before, LibraryAction.ToggleDownload(a))
        val pause = executor.execute(start, LibraryAction.ToggleDownload(a))
        val attempt = (start.pending.single() as com.example.offlineplayer.data.Intent.Start).attempt
        assertEquals(com.example.offlineplayer.data.Intent.Pause(attempt), pause.pending.last())
        val after = executor.execute(pause, LibraryAction.OperationFinished(start.pending.single(), null))
        assertEquals(listOf(pause.pending.last()), after.pending)
    }
}
