package com.example.offlineplayer.data

import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.MediaStorage
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.testing.FakeMediaApi
import com.example.offlineplayer.testing.media
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultMediaRepositoryTest {

    private class Setup(scope: TestScope, initial: List<SavedMedia> = emptyList()) {
        val file: File = File.createTempFile("repo", ".json").apply { deleteOnExit() }
        val api = FakeMediaApi()
        val repository: DefaultMediaRepository

        init {
            MediaStorage(file).also { storage -> initial.forEach(storage::add); storage.save() }
            val cache = MediaCache(MediaStorage(file), StandardTestDispatcher(scope.testScheduler))
            repository = DefaultMediaRepository(cache, api)
        }

        fun onDisk(): Set<SavedMedia> = MediaStorage(file).also { it.load() }.items.toSet()
    }

    /** Собирает все версии списка, пока идёт тест. */
    private fun TestScope.versionsOf(repository: MediaRepository): List<List<SavedMedia>> {
        val versions = mutableListOf<List<SavedMedia>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            repository.observeLibrary().toList(versions)
        }
        return versions
    }

    @Test
    fun `subscriber first gets the cache content`() = runTest {
        val a = media("a")
        val setup = Setup(this, initial = listOf(a))

        assertEquals(listOf(a), setup.repository.observeLibrary().first())
    }

    @Test
    fun `save publishes a new version, writes the cache and uploads`() = runTest {
        val a = media("a")
        val b = media("b")
        val setup = Setup(this, initial = listOf(a))
        val versions = versionsOf(setup.repository)

        setup.repository.save(b)

        assertEquals(setOf(a, b), versions.last().toSet())
        assertEquals(setOf(a, b), setup.onDisk())
        assertEquals(listOf("upload b"), setup.api.calls)
    }

    @Test
    fun `edited record replaces the old version`() = runTest {
        val a = media("a")
        val setup = Setup(this, initial = listOf(a))

        setup.repository.save(a.copy(title = "a-edited"))

        assertEquals(listOf("a-edited"), setup.repository.observeLibrary().first().map { it.title })
        assertEquals("a-edited", setup.repository.getMedia(a.id)?.title)
    }

    @Test
    fun `delete removes the record everywhere`() = runTest {
        val a = media("a")
        val setup = Setup(this, initial = listOf(a))

        setup.repository.delete(a.id)

        assertEquals(emptyList<SavedMedia>(), setup.repository.observeLibrary().first())
        assertEquals(emptySet<SavedMedia>(), setup.onDisk())
        assertEquals(listOf("delete ${a.id}"), setup.api.calls)
    }

    @Test
    fun `failed upload still leaves the record in the cache`() = runTest {
        val b = media("b")
        val setup = Setup(this)
        setup.api.failUpload = true

        try {
            setup.repository.save(b)
            fail("IOException expected")
        } catch (e: IOException) {
            // ожидаемо: сеть упала
        }

        assertEquals(listOf(b), setup.repository.observeLibrary().first())
        assertEquals(setOf(b), setup.onDisk())
    }

    @Test
    fun `failed refresh keeps the cache and publishes nothing new`() = runTest {
        val a = media("a")
        val setup = Setup(this, initial = listOf(a))
        val versions = versionsOf(setup.repository)
        setup.repository.observeLibrary().first()          // дождались, что кэш прочитан
        setup.api.failFetch = true

        try {
            setup.repository.refreshFromBackend()
            fail("IOException expected")
        } catch (e: IOException) {
            // ожидаемо: сервер недоступен
        }

        assertEquals(listOf(listOf(a)), versions)
        assertEquals(setOf(a), setup.onDisk())
    }

    @Test
    fun `refresh adds remote records and keeps local versions`() = runTest {
        val a = media("a")
        val remoteOnly = media("remote")
        val setup = Setup(this, initial = listOf(a))
        setup.api.remote = listOf(a.copy(title = "a-from-server"), remoteOnly)

        setup.repository.refreshFromBackend()

        val titles = setup.repository.observeLibrary().first().map { it.title }.toSet()
        assertEquals(setOf("a", "remote"), titles)
        assertTrue(setup.onDisk().any { it.id == remoteOnly.id })
    }
}
