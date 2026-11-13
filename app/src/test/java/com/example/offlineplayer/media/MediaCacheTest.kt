package com.example.offlineplayer.media

import com.example.offlineplayer.testing.media
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MediaCacheTest {

    private fun tempFile(): File = File.createTempFile("cache", ".json").apply { deleteOnExit() }

    private fun TestScope.cacheOn(file: File) = MediaCache(MediaStorage(file), StandardTestDispatcher(testScheduler))

    private fun reloaded(file: File): List<SavedMedia> = MediaStorage(file).also { it.load() }.items

    @Test
    fun `loadAll reads what was saved earlier`() = runTest {
        val file = tempFile()
        val a = media("a")
        MediaStorage(file).also { it.add(a); it.save() }

        assertEquals(listOf(a), cacheOn(file).loadAll())
    }

    @Test
    fun `put get and delete work by id and reach the disk`() = runTest {
        val file = tempFile()
        val cache = cacheOn(file)
        val a = media("a")

        cache.put(a)
        assertEquals(a, cache.get(a.id))
        assertEquals(listOf(a), reloaded(file))

        assertTrue(cache.delete(a.id))
        assertNull(cache.get(a.id))
        assertEquals(emptyList<SavedMedia>(), reloaded(file))
    }

    @Test
    fun `delete of an unknown id returns false`() = runTest {
        assertFalse(cacheOn(tempFile()).delete(UUID.randomUUID()))
    }

    @Test
    fun `saveAll replaces the whole list`() = runTest {
        val file = tempFile()
        val cache = cacheOn(file)
        cache.put(media("old"))
        val fresh = listOf(media("b"), media("c"))

        cache.saveAll(fresh)

        assertEquals(fresh, cache.loadAll())
        assertEquals(fresh, reloaded(file))
    }

    @Test
    fun `concurrent puts on the real IO pool lose nothing`() = runTest {
        // Настоящий многопоточный пул: без Mutex внутри кэша часть записей терялась бы.
        val file = tempFile()
        val cache = MediaCache(MediaStorage(file), Dispatchers.IO)
        val all = (1..50).map { media("m$it") }

        all.map { m -> launch(Dispatchers.Default) { cache.put(m) } }.forEach { it.join() }

        assertEquals(all.toSet(), cache.loadAll().toSet())
        assertEquals(all.toSet(), reloaded(file).toSet())
    }
}
