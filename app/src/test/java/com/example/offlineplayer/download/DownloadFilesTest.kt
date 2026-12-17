package com.example.offlineplayer.download

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadFilesTest {

    private val directory = File(System.getProperty("java.io.tmpdir"), "offlineplayer-${UUID.randomUUID()}")
    private val id = UUID.randomUUID()
    private val attempt = com.example.offlineplayer.data.Attempt(id, 1, "one")

    private fun TestScope.files() = DownloadFiles(directory, StandardTestDispatcher(testScheduler))

    private fun create(name: String) = File(directory, name).also { it.createNewFile() }

    @After
    fun removeDirectory() {
        directory.deleteRecursively()
    }

    @Test
    fun `template leaves the extension to the downloader and creates the directory`() = runTest {
        val template = files().outputTemplate(attempt)

        assertEquals(File(directory, "partial-$id-1.%(ext)s").absolutePath, template)
        assertTrue(directory.isDirectory)
    }

    @Test
    fun `work in progress is not a result`() = runTest {
        val files = files()
        files.outputTemplate(attempt)
        create("partial-$id-1.mp4.part")                      // кусок файла
        create("partial-$id-1.mp4.ytdl")                      // с какого байта продолжать
        create("partial-$id-1.f137.mp4")                      // отдельная видеодорожка, без звука
        create("partial-$id-1.f140.m4a")                      // отдельная звуковая
        create("partial-$id-1.temp.mp4")                      // файл склейки

        assertNull(files.published(attempt))

        create("partial-$id-1.mp4").writeText("video")
        assertEquals("$id-1-one.mp4", files.publish(attempt))
    }

    @Test
    fun `delete removes the file and the leftovers of its record only`() = runTest {
        val files = files()
        files.outputTemplate(attempt)
        create("partial-$id-1.mp4")
        create("partial-$id-1.mp4.part")
        val another = UUID.randomUUID()
        create("$another.mp4")
        create("${id}x.mp4")                        // чужой файл, имя которого начинается так же

        files.delete("$id.mp4", id, 1, true)

        assertEquals(setOf("$another.mp4", "${id}x.mp4"), directory.list().orEmpty().toSet())
    }

    @Test
    fun `missing file is not a failure`() = runTest {
        val files = files()
        files.outputTemplate(attempt)

        files.delete("$id.mp4", id, 1, true)

        assertNull(files.published(attempt))
    }
    @Test fun `8 delayed cleanup cannot remove the replacement`() = runTest {
        val files = files()
        files.outputTemplate(attempt)
        create("partial-$id-1.mp4").writeText("old")
        val old = files.publish(attempt)
        create("partial-$id-2.mp4").writeText("new")
        val next = files.publish(attempt.copy(generation = 2))
        files.delete(old, id, 1, true)
        files.delete(old, id, 1, true)
        assertEquals("new", files.resolve(next).readText())
        assertTrue(!files.resolve(old).exists())
    }
}
