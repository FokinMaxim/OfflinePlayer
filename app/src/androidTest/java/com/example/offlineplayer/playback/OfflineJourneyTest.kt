package com.example.offlineplayer.playback

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.View
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.R as PlayerR
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.example.offlineplayer.MainActivity
import com.example.offlineplayer.data.db.MediaDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

/** После UndoDeviceTest на отдельном AVD. Запускать после force-stop в авиарежиме без adb reverse. */
class OfflineJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun checkVideoRotation(player: Player) {
        val activity = ui.activity
        val original = ui.runOnUiThread { activity.requestedOrientation }
        fun waitForOrientation(expected: Int) {
            ui.waitUntil(10000) { activity.resources.configuration.orientation == expected }
            ui.waitForIdle()
            assertSame(activity, ui.activity)
        }
        var interrupted = false
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) interrupted = true
            }
        }
        try {
            ui.runOnUiThread { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            waitForOrientation(Configuration.ORIENTATION_PORTRAIT)
            val frame = ui.runOnUiThread { requireNotNull(activity.findViewById<View>(PlayerR.id.exo_content_frame)) }
            val start = ui.runOnUiThread {
                player.addListener(listener)
                val position = player.currentPosition
                assertTrue(requireNotNull(activity.findViewById<View>(PlayerR.id.exo_fullscreen)).performClick())
                position
            }
            waitForOrientation(Configuration.ORIENTATION_LANDSCAPE)
            ui.onNodeWithText("Назад").assertDoesNotExist()
            ui.waitUntil(5000) { ui.runOnUiThread { player.isPlaying && player.currentPosition > start + 500 } }
            ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
            waitForOrientation(Configuration.ORIENTATION_PORTRAIT)
            ui.onNodeWithText("Назад").assertIsDisplayed()
            ui.runOnUiThread {
                assertSame(frame, activity.findViewById<View>(PlayerR.id.exo_content_frame))
                assertTrue(player.isPlaying)
                assertFalse(interrupted)
                player.removeListener(listener)
                player.pause()
            }
            ui.waitUntil(5000) { ui.runOnUiThread { !player.isPlaying } }
            val paused = ui.runOnUiThread { player.currentPosition }
            ui.runOnUiThread { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            waitForOrientation(Configuration.ORIENTATION_LANDSCAPE)
            ui.runOnUiThread {
                assertFalse(player.playWhenReady)
                assertEquals(paused, player.currentPosition)
                player.play()
            }
        } finally {
            ui.runOnUiThread {
                player.removeListener(listener)
                activity.requestedOrientation = original
            }
        }
        ui.waitUntil(5000) { ui.runOnUiThread { player.isPlaying } }
    }

    @Test fun libraryAfterRestart() {
        val suffix = InstrumentationRegistry.getArguments().getString("journey")
        assumeTrue(suffix != null)
        val context = ui.activity.application
        val db = Room.databaseBuilder(context, MediaDatabase::class.java, "media.db").build()
        val video = "Undo01$suffix"
        val audio = "Audio01$suffix"
        fun row(title: String) = runBlocking { db.mediaDao().getAll().single { it.title == title } }
        fun shell(line: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(line)
        ).bufferedReader().use { it.readText().trim() }
        fun click(label: String) {
            ui.waitUntil(10000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(label).performClick()
            ui.waitForIdle()
        }
        fun until(label: String, condition: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 15000
            while (!condition()) {
                if (SystemClock.elapsedRealtime() > end) fail(label)
                SystemClock.sleep(50)
            }
        }
        assertEquals("1", shell("settings get global airplane_mode_on"))
        val before = row(video)
        assertEquals("Completed", before.downloadStatus)
        click(video)
        ui.waitUntil(10000) { ui.onAllNodesWithText("Назад").fetchSemanticsNodes().isNotEmpty() }
        val player = ui.runOnUiThread {
            MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
                .buildAsync()
        }.get(10, TimeUnit.SECONDS)
        fun position() = ui.runOnUiThread { player.currentPosition }
        fun playing() = ui.runOnUiThread { player.isPlaying }
        fun active(title: String) {
            val id = row(title).uid
            ui.waitUntil(15000) { ui.runOnUiThread { player.currentMediaItem?.mediaId == id && player.isPlaying } }
            Log.i("Journey", "$title ${position()} ms")
        }
        fun seek(time: Long) {
            ui.runOnUiThread { player.seekTo(time) }
            until("Перемотка $time") { position() in time..time+2000 }
        }
        fun end(title: String) {
            seek(ui.runOnUiThread { player.duration } - 1800)
            until("Конец $title") { ui.runOnUiThread { player.playbackState == Player.STATE_ENDED } &&
                row(title).progressSeconds == 0 }
            assertTrue((row(title).durationSeconds ?: 0) > 0)
            click("Назад")
            click(title)
            active(title)
            assertTrue(position() < 4000)
        }
        fun unlock() {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
        }
        try {
            active(video)
            assertTrue(position() >= before.progressSeconds * 1000L)
            seek(2000)
            checkVideoRotation(player)
            seek(29000)
            until("Сохранение вперёд") { row(video).progressSeconds >= 29 }
            seek(9000)
            until("Сохранение назад") { row(video).progressSeconds in 9..12 }
            shell("input keyevent KEYCODE_SLEEP")
            until("Пауза видео") { ui.runOnUiThread { !player.playWhenReady && player.playbackState == Player.STATE_READY } }
            SystemClock.sleep(500)
            val paused = position()
            SystemClock.sleep(1200)
            assertEquals(paused, position())
            unlock()
            click("Назад")
            click(video)
            until("Возврат видео") { position() in paused-1500..paused+3000 }
            click("Назад")
            click(audio)
            active(audio)
            seek(18000)
            click("Назад")
            val elapsed = position()
            until("Звук в списке") { position() > elapsed + 500 }
            click(audio)
            active(audio)
            assertTrue(position() > elapsed)
            shell("input keyevent KEYCODE_HOME")
            shell("input keyevent KEYCODE_SLEEP")
            val start = position()
            until("Фоновый подкаст") { position() > start + 1200 }
            shell("cmd media_session dispatch pause")
            until("Системная пауза") { !playing() }
            shell("cmd media_session dispatch play")
            until("Системный запуск") { playing() }
            unlock()
            shell("am start -W -f 0x30000000 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n com.example.offlineplayer/.MainActivity")
            click("Назад")
            click(video)
            active(video)
            assertTrue(position() in paused-1500..paused+4000)
            end(video)
            click("Назад")
            click(audio)
            active(audio)
            assertTrue(position() > start)
            end(audio)
            click("Назад")
            ui.onNodeWithText("+").performTouchInput { doubleClick() }
            ui.waitUntil(10000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
            ui.onAllNodes(hasSetTextAction())[0].performTextInput("Rotate")
            ui.onAllNodes(hasSetTextAction())[1].performTextInput("https://example.invalid/video")
            fun orient(requested: Int, expected: Int) {
                ui.activityRule.scenario.onActivity { it.requestedOrientation = requested }
                ui.waitUntil(10000) { context.resources.configuration.orientation == expected }
                ui.waitForIdle()
                ui.onNodeWithText("Rotate").assertExists()
                // IME и Activity после поворота заканчивают изменение размеров независимо.
                // Ждём устойчивой видимости, одно промежуточное измерение ничего не доказывает.
                var visibleSince = 0L
                ui.waitUntil(10000) {
                    if (ui.onAllNodesWithText("Сохранить").fetchSemanticsNodes().size != 1) {
                        visibleSince = 0
                        return@waitUntil false
                    }
                    val button = ui.onNodeWithText("Сохранить")
                    if (!button.isDisplayed()) {
                        visibleSince = 0
                        button.performScrollTo()
                        return@waitUntil false
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (visibleSince == 0L) visibleSince = now
                    now - visibleSince >= 750
                }
                ui.onNodeWithText("Сохранить").assertIsDisplayed()
            }
            orient(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            orient(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                android.content.res.Configuration.ORIENTATION_PORTRAIT)
            ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            ui.waitUntil(10000) { ui.onAllNodesWithText("Библиотека").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            unlock()
            ui.runOnUiThread { player.release() }
            db.close()
        }
    }
}
