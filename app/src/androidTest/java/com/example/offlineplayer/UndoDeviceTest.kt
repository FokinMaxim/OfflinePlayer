package com.example.offlineplayer

import android.os.Environment
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.example.offlineplayer.data.db.MediaDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Только для временного AVD. Передать -e undoFixture http://127.0.0.1:18376/ либо offline. */
class UndoDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun undoDownloadedVideo() {
        val fixture = InstrumentationRegistry.getArguments().getString("undoFixture")
        assumeTrue(fixture != null)
        val app = ui.activity.application
        val db = Room.databaseBuilder(app, MediaDatabase::class.java, "media.db").build()
        val dao = db.mediaDao()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TABLE undo_trace (event TEXT)")
        sql.execSQL("CREATE TRIGGER undo_d AFTER DELETE ON media WHEN OLD.title LIKE 'Undo01%' BEGIN INSERT INTO undo_trace VALUES ('delete'); END")
        sql.execSQL("CREATE TRIGGER undo_i AFTER INSERT ON media WHEN NEW.title LIKE 'Undo01%' BEGIN INSERT INTO undo_trace VALUES ('insert'); END")
        val suffix = InstrumentationRegistry.getArguments().getString("suffix").orEmpty()
        fun row(title: String) = runBlocking { dao.getAll().singleOrNull { it.title == title } }
        fun shown(label: String) = ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        fun click(label: String) {
            ui.waitUntil(15_000) { shown(label) }
            ui.onNodeWithText(label).performClick()
        }
        fun create(title: String, path: String) {
            if (row(title) == null) {
                click("+")
                ui.waitUntil(10_000) { shown("Сохранить") }
                val fields = ui.onAllNodes(hasSetTextAction())
                fields[0].performTextInput(title)
                fields[1].performTextInput("$fixture$path")
                if (title.startsWith("Audio01")) click("Podcast")
                ui.onNodeWithText("Сохранить").performScrollTo().performClick()
            }
            ui.waitUntil(120_000) { row(title)?.downloadStatus == "Completed" }
        }
        try {
            val title = "Undo01$suffix"
            if (fixture != "offline") {
                create("Audio01$suffix", "podcast.m4a")
                create(title, "master.m3u8")
            }
            sql.execSQL("DELETE FROM undo_trace")
            val initial = requireNotNull(row(title))
            click(title)
            ui.waitUntil(30_000) { row(title)?.progressSeconds != initial.progressSeconds }
            click("Назад")
            ui.waitUntil(10_000) { shown(title) }
            val before = requireNotNull(row(title))
            val file = File(app.getExternalFilesDir(Environment.DIRECTORY_MOVIES), requireNotNull(before.localFileName))
            val size = file.length()
            assertTrue(file.canRead() && size > 0)
            Log.i("Undo01", "before=$before bytes=$size")
            if (InstrumentationRegistry.getArguments().getString("swipe") == "true") {
                ui.onNodeWithText(title).performTouchInput { swipeLeft(durationMillis = 500) }
            } else {
                ui.onNode(hasText("Удалить") and hasAnyAncestor(hasAnyDescendant(hasText(title)) and hasClickAction()), useUnmergedTree = true).performClick()
            }
            ui.waitUntil(15_000) { shown("Отменить") }
            assertEquals(before.uid, row(title)?.uid)
            ui.waitUntil(3000) { !shown(title) }
            if (InstrumentationRegistry.getArguments().getString("nearExpiry") == "true") {
                val deadline = runBlocking { dao.pending() }.single { it.status == "offer" && it.uid == before.uid }.deadline
                ui.waitUntil(6000) { deadline - System.currentTimeMillis() < 750 }
                Log.i("UndoTrace", "remaining=${deadline - System.currentTimeMillis()}")
            }
            click("Отменить")
            fun verify(stage: String) {
                val restored = runBlocking { dao.getById(before.uid) }
                Log.i("Undo01", "$stage DAO=$restored visible=${shown(title)} bytes=${file.length()}")
                assertNotNull(stage, restored)
                assertEquals(before.uid, row(title)?.uid)
                assertEquals("Completed", restored?.downloadStatus)
                assertEquals(before.localFileName, restored?.localFileName)
                assertEquals(before.progressSeconds, restored?.progressSeconds)
                assertTrue(file.canRead())
                assertEquals(size, file.length())
                ui.onNodeWithText(title).assertIsDisplayed()
            }
            ui.waitUntil(5_000) { shown(title) && row(title) != null }
            verify("restored")
            // Пересекаем реальную границу срока, включая таймер вне Compose.
            val start = android.os.SystemClock.elapsedRealtime()
            ui.waitUntil(12_000) { android.os.SystemClock.elapsedRealtime() - start > 6500 }
            verify("after deadline")
            assertFalse(runBlocking { dao.pending() }.any {
                it.uid == before.uid && it.status in listOf("delete", "clean", "offer")
            })
            val events = buildList {
                sql.query("SELECT event FROM undo_trace").use { cursor ->
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
            Log.i("UndoTrace", events.toString())
            assertTrue(events.isEmpty())
        } finally {
            sql.execSQL("DROP TRIGGER undo_i")
            sql.execSQL("DROP TRIGGER undo_d")
            sql.execSQL("DROP TABLE undo_trace")
            db.close()
        }
    }
}
