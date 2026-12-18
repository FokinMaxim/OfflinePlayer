package com.example.offlineplayer.playback

import android.os.Environment
import android.content.ComponentName
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import java.util.concurrent.TimeUnit
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.example.offlineplayer.OfflinePlayerApp
import com.example.offlineplayer.data.db.MediaDatabase
import com.example.offlineplayer.data.db.toEntity
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.MediaType
import com.example.offlineplayer.media.Position
import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URI
import java.util.UUID

/** Приборная проверка с локальным MP4 из Android SDK; включается аргументом playbackFixture. */
class PlaybackDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun localPlaybackAndControls() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("playbackFixture") == "true")
        val app = compose.activity.application as OfflinePlayerApp
        val directory = requireNotNull(app.getExternalFilesDir(Environment.DIRECTORY_MOVIES))
        val fixture = File(directory, "playback-test.mp4")
        assertTrue("Нужен локальный тестовый MP4", fixture.isFile)
        val db = Room.databaseBuilder(app, MediaDatabase::class.java, "media.db").build()
        val dao = db.mediaDao()
        val video = SavedMedia(url = URI.create("https://example.org/video"), title = "Тест видео",
            position = Position(1), downloadStatus = DownloadStatus.Completed, localFileName = fixture.name)
        val audioId = UUID.randomUUID()
        val audio = video.copy(id = audioId, title = "Тест аудио", type = MediaType.Podcast,
            isOnlyAudio = true, localFileName = "$audioId.wav", position = Position(2))
        val missing = video.copy(id = UUID.randomUUID(), localFileName = "${UUID.randomUUID()}.mp4")
        val wav = File(directory, requireNotNull(audio.localFileName))
        // Локальная PCM-дорожка позволяет проверить системное управление без сети.
        val samples = 8000 * 20
        val buffer = java.nio.ByteBuffer.allocate(44 + samples * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { i ->
            buffer.putShort((3000 * kotlin.math.sin(2 * Math.PI * 330 * i / 8000)).toInt().toShort())
        }
        wav.writeBytes(buffer.array())
        val open = mutableStateOf<UUID?>(video.id)
        fun position(id: UUID) = runBlocking { dao.getById(id.toString())?.progressSeconds ?: -1 }
        fun show(id: UUID?) = compose.runOnIdle { open.value = id }
        var probe: MediaController? = null
        fun dispatch(command: String) {
            val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
            android.os.ParcelFileDescriptor.AutoCloseInputStream(shell.executeShellCommand("cmd media_session dispatch $command")).use { it.readBytes() }
        }
        try {
            runBlocking { dao.upsertAll(listOf(video.toEntity(), audio.toEntity(), missing.toEntity())) }
            compose.setContent { open.value?.let { PlaybackScreen(it, app.graph.playback) { open.value = null } } }
            compose.waitUntil(45_000) { position(video.id) > 1 }
            val future = compose.runOnUiThread {
                MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync()
            }
            val controller = future.get(10, TimeUnit.SECONDS)
            probe = controller
            compose.runOnUiThread { controller.seekTo(2_000) }
            compose.waitUntil(5_000) { position(video.id) == 2 }
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            compose.waitUntil(5_000) { compose.runOnUiThread { !controller.playWhenReady } }
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            show(audio.id)
            compose.waitUntil(30_000) { position(audio.id) > 2 }
            show(null)
            compose.waitUntil(5_000) { compose.runOnUiThread { controller.isPlaying } }
            dispatch("pause")
            compose.waitUntil(5_000) { compose.runOnUiThread { !controller.playWhenReady } }
            dispatch("play")
            compose.waitUntil(5_000) { compose.runOnUiThread { controller.isPlaying } }
            compose.runOnUiThread { controller.seekTo(18_000) }
            compose.waitUntil(10_000) { position(audio.id) == 0 }
            show(audio.id)
            compose.waitUntil(15_000) { position(audio.id) > 0 }
            assertTrue(position(audio.id) < 18)
            show(video.id)
            compose.waitUntil(10_000) {
                compose.runOnUiThread { controller.currentMediaItem?.mediaId == video.id.toString() && controller.isPlaying }
            }
            compose.runOnUiThread { controller.seekTo(controller.duration - 1500) }
            compose.waitUntil(10_000) {
                compose.runOnUiThread { controller.playbackState == androidx.media3.common.Player.STATE_ENDED } &&
                    position(video.id) == 0
            }
            assertTrue(runBlocking { (dao.getById(video.id.toString())?.durationSeconds ?: 0) > 0 })
            // Повтор без закрытия экрана должен снова сохранять позицию.
            compose.runOnUiThread { controller.seekTo(0); controller.play() }
            compose.waitUntil(10_000) { compose.runOnUiThread { controller.isPlaying } }
            compose.runOnUiThread { controller.seekTo(3_000); controller.pause() }
            compose.waitUntil(5_000) { position(video.id) == 3 }
            show(missing.id)
            compose.waitUntil(5_000) {
                compose.onAllNodes(androidx.compose.ui.test.hasText("Скачанный файл недоступен"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Скачанный файл недоступен").assertIsDisplayed()
            compose.onNodeWithText("Назад").performClick()
            assertNull(compose.runOnIdle { open.value })
        } finally {
            show(null)
            compose.runOnUiThread { probe?.stop(); probe?.release() }
            runBlocking {
                listOf(video, audio, missing).forEach { dao.deleteById(it.id.toString()) }
            }
            db.close()
            wav.delete()
        }
    }
}
