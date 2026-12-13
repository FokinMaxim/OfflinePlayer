package com.example.offlineplayer.data.db

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Проверки DAO на настоящей базе в памяти.
 *
 * Здесь `runBlocking`, а не `runTest`: Room отдаёт результат [kotlinx.coroutines.flow.Flow]
 * со своего потока, и виртуальное время теста до него не относится — ждать приходится по-честному.
 */
@RunWith(AndroidJUnit4::class)
class MediaDaoTest {

    private lateinit var database: MediaDatabase
    private lateinit var dao: MediaDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            MediaDatabase::class.java
        ).build()
        dao = database.mediaDao()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun oneRecordIsStoredAndReadBack() = runBlocking {
        val entity = entity("a")

        dao.upsert(entity)

        assertEquals(entity, dao.getById(entity.uid))
    }

    @Test
    fun missingRecordIsNull() = runBlocking {
        assertNull(dao.getById("нет такого"))
    }

    @Test
    fun aListIsStoredAtOnce() = runBlocking {
        dao.upsertAll(listOf(entity("a"), entity("b"), entity("c")))

        assertEquals(setOf("a", "b", "c"), dao.getAll().map { it.title }.toSet())
    }

    @Test
    fun repeatedUpsertChangesTheRecordInsteadOfAddingASecond() = runBlocking {
        val entity = entity("a")
        dao.upsert(entity)

        dao.upsert(entity.copy(title = "a-2", downloadStatus = "Completed"))

        val stored = dao.getAll().single()
        assertEquals("a-2", stored.title)
        assertEquals("Completed", stored.downloadStatus)
    }

    @Test
    fun deleteRemovesOnlyItsOwnRecord() = runBlocking {
        val a = entity("a")
        dao.upsertAll(listOf(a, entity("b")))

        assertEquals(1, dao.deleteById(a.uid))

        assertEquals(listOf("b"), dao.getAll().map { it.title })
    }

    @Test
    fun deleteOfAMissingRecordReportsThatThereWasNothingToDelete() = runBlocking {
        assertEquals(0, dao.deleteById(entity("a").uid))
    }

    @Test
    fun replaceAllLeavesOnlyTheNewRecords() = runBlocking {
        dao.upsertAll(listOf(entity("a"), entity("b")))

        dao.replaceAll(listOf(entity("c")))

        assertEquals(listOf("c"), dao.getAll().map { it.title })
    }

    @Test
    fun observingGivesANewListAfterEveryChange() = runBlocking {
        withTimeout(TIMEOUT_MILLIS) {
            assertEquals(emptyList<MediaEntity>(), dao.observeAll().first())

            val a = entity("a")
            dao.upsert(a)
            assertEquals(listOf("a"), dao.observeAll().first { it.isNotEmpty() }.map { it.title })

            dao.deleteById(a.uid)
            assertEquals(emptyList<MediaEntity>(), dao.observeAll().first { it.isEmpty() })
        }
    }

    @Test
    fun countingSeesEveryRecord() = runBlocking {
        assertEquals(0, dao.count())

        dao.upsertAll(listOf(entity("a"), entity("b")))

        assertEquals(2, dao.count())
    }
}

private const val TIMEOUT_MILLIS = 5_000L
