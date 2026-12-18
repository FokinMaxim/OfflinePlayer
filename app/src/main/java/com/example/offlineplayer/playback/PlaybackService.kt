package com.example.offlineplayer.playback

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.common.PlaybackException
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.example.offlineplayer.OfflinePlayerApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.example.offlineplayer.data.PositionEvent

/**
 * Компонент:
 * - Вход: команды экрана и системных кнопок.
 * - Выход: воспроизведение одного файла, медиасессия для Android, позиции для репозитория.
 * - Конфигурация: период записи прогресса [CHECKPOINT_INTERVAL_MS].
 * - Зависимости: ExoPlayer, MediaSession, медиатека из графа приложения.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var finishedId: String? = null

    override fun onCreate() {
        super.onCreate()
        var softwareVideo = false
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
            .setMediaCodecSelector { mime, secure, tunnel ->
                val available = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunnel)
                if (softwareVideo && mime.startsWith("video/")) available.sortedByDescending { it.softwareOnly } else available
            }
        player = ExoPlayer.Builder(this, renderers).build().apply {
            setWakeMode(C.WAKE_MODE_LOCAL)
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            setHandleAudioBecomingNoisy(true)
        }
        (application as OfflinePlayerApp).graph.playback.attach(player)
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // На некоторых устройствах аппаратный декодер принимает формат, но падает на кадре.
                if (!softwareVideo && error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED) {
                    softwareVideo = true
                    player.prepare()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    finishedId = player.currentMediaItem?.mediaId
                    checkpoint()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) finishedId = null else checkpoint()
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (oldPosition.mediaItem?.mediaId != newPosition.mediaItem?.mediaId) {
                    save(oldPosition.mediaItem, oldPosition.positionMs, null)
                    finishedId = null
                } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    finishedId = null
                    save(newPosition.mediaItem, newPosition.positionMs, null, PositionEvent.Seek)
                }
            }
        })
        session = MediaSession.Builder(this, player)
            .setCallback(object : MediaSession.Callback {
                override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
                    // При возврате в список подкаст играет дальше. Сохраняем и момент выхода.
                    checkpoint()
                }
            })
            .build()
        scope.launch(CoroutineName("playback-checkpoints")) {
            while (true) {
                delay(CHECKPOINT_INTERVAL_MS)
                if (player.isPlaying) checkpoint(PositionEvent.Tick)
            }
        }
    }

    private fun checkpoint(kind: PositionEvent = PositionEvent.Pause) {
        if (player.playbackState == Player.STATE_ENDED) finishedId = player.currentMediaItem?.mediaId
        save(player.currentMediaItem, player.currentPosition, player.duration.takeIf { it > 0 }?.div(1000)?.toInt(), kind)
    }

    private fun save(item: MediaItem?, millis: Long, duration: Int?, kind: PositionEvent = PositionEvent.Switch) {
        val id = item?.mediaId ?: return
        val token = item.mediaMetadata.extras?.getString(SESSION) ?: return
        (application as OfflinePlayerApp).graph.playback.save(token, millis, duration,
            if (finishedId == id) PositionEvent.Ended else kind)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    override fun onDestroy() {
        checkpoint()
        scope.cancel()
        (application as OfflinePlayerApp).graph.playback.attach(null)
        session.release()
        player.release()
        super.onDestroy()
    }

    companion object {
        private const val CHECKPOINT_INTERVAL_MS = 5_000L
        const val SESSION = "session"
    }
}
