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

    private fun TestScope.files() = DownloadFiles(directory, StandardTestDispatcher(testScheduler))

    private fun create(name: String) = File(directory, name).also { it.createNewFile() }

    @After
    fun removeDirectory() {
        directory.deleteRecursively()
    }

    @Test
    fun `template leaves the extension to the downloader and creates the directory`() = runTest {
        val template = files().outputTemplate(id)

        assertEquals(File(directory, "$id.%(ext)s").absolutePath, template)
        assertTrue(directory.isDirectory)
    }

    @Test
    fun `work in progress is not a result`() = runTest {
        val files = files()
        files.outputTemplate(id)
        create("$id.mp4.part")                      // кусок файла
        create("$id.mp4.ytdl")                      // с какого байта продолжать
        create("$id.f137.mp4")                      // отдельная видеодорожка, без звука
        create("$id.f140.m4a")                      // отдельная звуковая
        create("$id.temp.mp4")                      // файл склейки

        assertNull(files.nameOf(id))

        create("$id.mp4")
        assertEquals("$id.mp4", files.nameOf(id))
    }

    @Test
    fun `delete removes the file and the leftovers of its record only`() = runTest {
        val files = files()
        files.outputTemplate(id)
        create("$id.mp4")
        create("$id.mp4.part")
        val another = UUID.randomUUID()
        create("$another.mp4")
        create("${id}x.mp4")                        // чужой файл, имя которого начинается так же

        files.delete(id)

        assertEquals(setOf("$another.mp4", "${id}x.mp4"), directory.list().orEmpty().toSet())
    }

    @Test
    fun `missing file is not a failure`() = runTest {
        val files = files()
        files.outputTemplate(id)

        files.delete(id)

        assertNull(files.nameOf(id))
    }
}
