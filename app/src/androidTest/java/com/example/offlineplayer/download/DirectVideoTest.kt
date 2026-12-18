package com.example.offlineplayer.download

import android.content.ComponentName
import android.os.Environment
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.example.offlineplayer.MainActivity
import com.example.offlineplayer.data.db.MediaDatabase
import com.example.offlineplayer.playback.PlaybackService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** На отдельном AVD сервер отдаёт playback-test.mp4 из SDK под именем sample.mp4. */
class DirectVideoTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun directMp4WithUnknownHeight() {
        val source = InstrumentationRegistry.getArguments().getString("directFixture")
        assumeTrue(source != null)
        val app = ui.activity.application
        val directory = requireNotNull(app.getExternalFilesDir(Environment.DIRECTORY_MOVIES))
        val db = Room.databaseBuilder(app, MediaDatabase::class.java, "media.db").build()
        fun row() = runBlocking { db.mediaDao().getAll().singleOrNull { it.title == "sample" } }
        try {
            if (source != "offline") {
                assertNull("Используйте чистый тестовый AVD", row())
                ui.onNodeWithText("+").performClick()
                val fields = ui.onAllNodes(hasSetTextAction())
                ui.waitUntil(15_000) { fields.fetchSemanticsNodes().size == 2 }
                fields[1].performTextReplacement("${source}sample.mp4")
                ui.waitUntil(60_000) {
                    fields[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text == "sample"
                }
                ui.onNodeWithText("Сохранить").performScrollTo().performClick()
                ui.waitUntil(120_000) { row()?.downloadStatus in listOf("Completed", "Failed") }
            }
            val item = requireNotNull(row())
            assertEquals("Completed", item.downloadStatus)
            val file = File(directory, requireNotNull(item.localFileName))
            val original = File(directory, "playback-test.mp4")
            assertNotEquals(original, file)
            assertTrue(original.length() > 0)
            assertArrayEquals(original.readBytes(), file.readBytes())
            ui.waitUntil(15_000) { ui.onAllNodesWithText("sample").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("sample").performClick()
            val player = ui.runOnUiThread {
                val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
                MediaController.Builder(app, token).buildAsync()
            }.get(15, TimeUnit.SECONDS)
            try {
                ui.waitUntil(20_000) {
                    ui.runOnUiThread { player.currentMediaItem?.mediaId == item.uid && player.isPlaying }
                }
                ui.runOnUiThread { player.seekTo(1_000) }
                ui.waitUntil(10_000) { ui.runOnUiThread { player.currentPosition > 1_300 } }
                ui.onNodeWithText("Назад").performClick()
            } finally {
                ui.runOnUiThread { player.release() }
            }
        } finally {
            db.close()
        }
    }
}
