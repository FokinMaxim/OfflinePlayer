package com.example.offlineplayer.data.db

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.MediaType
import com.example.offlineplayer.media.Position
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.media.toJsonArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI
import java.time.Instant

/** Кэш целиком: преобразование модели в строку базы и обратно плюс перенос старого JSON-файла. */
@RunWith(AndroidJUnit4::class)
class RoomMediaCacheTest {

    private lateinit var database: MediaDatabase
    private lateinit var dao: MediaDao
    private lateinit var legacyFile: File

    private fun cache() = RoomMediaCache(database, legacyFile, Dispatchers.IO, kotlinx.coroutines.CoroutineScope(Dispatchers.IO))

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, MediaDatabase::class.java).build()
        dao = database.mediaDao()
        legacyFile = File(context.cacheDir, "legacy_${System.nanoTime()}.json")
    }

    @After
    fun tearDown() {
        database.close()
        File(legacyFile.parentFile, legacyFile.name + ".bak").delete()
        legacyFile.delete()
    }

    @Test
    fun aRecordSurvivesTheTripThroughTheDatabaseWithEveryField() = runBlocking {
        val original = SavedMedia(
            url = URI.create("https://youtu.be/full"),
            type = MediaType.Podcast,
            title = "Подкаст",
            isOnlyAudio = true,
            position = Position(progressSeconds = 42, durationSeconds = 600),
            downloadedAt = Instant.ofEpochMilli(1_700_000_000_000),
            changedAt = Instant.ofEpochMilli(1_700_000_111_000),
            downloadStatus = DownloadStatus.Completed,
            localFileName = "full.mp4",
            sourceTitle = "Канал",
            isFavorite = true,
            isWatched = true,
            tagColor = Color.Red,
            watchByEpochMillis = 1_800_000_000_000
        )

        cache().put(original)

        assertEquals(original, cache().get(original.id))
    }

    @Test
    fun aRecordIsDeletedAndTheSecondAttemptReportsThatThereWasNothingToDelete() = runBlocking {
        val media = savedMedia("a")
        val cache = cache()
        cache.put(media)

        assertTrue(cache.delete(media.id))
        assertFalse(cache.delete(media.id))
        assertEquals(emptyList<SavedMedia>(), cache.loadAll())
    }

    @Test
    fun savingAListReplacesEverythingThatWasThere() = runBlocking {
        val cache = cache()
        cache.put(savedMedia("старое"))

        cache.saveAll(listOf(savedMedia("a"), savedMedia("b")))

        assertEquals(setOf("a", "b"), cache.loadAll().map { it.title }.toSet())
    }

    @Test
    fun aBrokenRowDropsOutOfTheListAndTheRestStays() = runBlocking {
        // Такую строку не записать через кэш: её могли оставить правка базы руками или сбой.
        dao.upsert(entity("a").copy(uid = "не-uuid"))
        dao.upsert(entity("b"))

        assertEquals(listOf("b"), cache().loadAll().map { it.title })
    }

    @Test
    fun aFileNameThatLeadsOutOfTheDownloadsDirectoryIsIgnored() = runBlocking {
        dao.upsert(entity("a").copy(localFileName = "../../databases/media.db"))

        assertNull(cache().loadAll().single().localFileName)
    }

    @Test
    fun theLibraryOfPreviousVersionsMovesIntoTheEmptyDatabase() = runBlocking {
        legacyFile.writeText(listOf(savedMedia("a"), savedMedia("b")).toJsonArray().toString())

        val restored = cache().loadAll()

        assertEquals(setOf("a", "b"), restored.map { it.title }.toSet())
        assertFalse("файл после переноса не нужен", legacyFile.exists())
    }

    @Test
    fun aFilledDatabaseIsNotOverwrittenByTheOldFile() = runBlocking {
        dao.upsert(entity("свежая"))
        legacyFile.writeText(listOf(savedMedia("старая")).toJsonArray().toString())

        assertEquals(listOf("свежая"), cache().loadAll().map { it.title })
    }

    @Test
    fun aBrokenFileIsKeptInsteadOfBeingThrownAway() = runBlocking {
        legacyFile.writeText("это не json")

        assertEquals(emptyList<SavedMedia>(), cache().loadAll())
        assertTrue("битый файл — единственная копия медиатеки", legacyFile.exists())
    }

    @Test
    fun aMissingFileIsNotAProblem() = runBlocking {
        assertEquals(emptyList<SavedMedia>(), cache().loadAll())
    }

    @Test
    fun observingGivesTheRecordAfterTheTransfer() = runBlocking {
        legacyFile.writeText(listOf(savedMedia("a")).toJsonArray().toString())

        assertEquals(listOf("a"), cache().observeAll().first().map { it.title })
    }
    @Test fun leftoverJsonCannotResurrectTheLastDeletedRow() = runBlocking {
        val a = savedMedia("a")
        val backup = listOf(a).toJsonArray().toString()
        legacyFile.writeText(backup)
        val first = cache()
        assertEquals(a.id, first.loadAll().single().id)
        legacyFile.writeText(backup)
        first.delete(a.id)
        assertTrue(cache().loadAll().isEmpty())
    }
    @Test fun emptyUpgradedRoomNeverSilentlyRestoresAnAmbiguousBackup() = runBlocking {
        dao.record(com.example.offlineplayer.media.Operation("v1", "marker", 0))
        val raw = listOf(savedMedia("old")).toJsonArray().toString()
        legacyFile.writeText(raw)
        assertTrue(cache().loadAll().isEmpty())
        assertEquals(raw, File(legacyFile.parentFile, legacyFile.name + ".bak").readText())
        assertEquals("legacyJson", dao.operation("json")?.status)
        assertTrue(cache().loadAll().isEmpty())
    }

    @Test fun failedTransactionRollsBackRowAndOutbox() = runBlocking {
        val cache = cache()
        val media = savedMedia("a")
        cache.put(media)
        try {
            cache.transaction {
                cache.delete(media.id)
                cache.record(com.example.offlineplayer.media.Operation("d", "offer", cache.nextVersion()))
                throw java.io.IOException("no space")
            }
        } catch (_: java.io.IOException) { }
        assertEquals(media.id, cache.get(media.id)?.id)
        assertNull(cache.operation("d"))
        assertEquals(0L, cache.version())
    }
}
