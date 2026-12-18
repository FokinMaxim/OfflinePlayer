package com.example.offlineplayer.playback

import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import com.example.offlineplayer.media.MediaType
import androidx.lifecycle.repeatOnLifecycle
import com.example.offlineplayer.ui.list.formatDuration
import kotlinx.coroutines.delay
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID
import java.util.concurrent.ExecutionException

/**
 * Компонент:
 * - Вход: [id] записи из маршрута.
 * - Выход: экран локального плеера или сообщение об ошибке, возврат через [onBack].
 * - Конфигурация: видео ставится на паузу при уходе с экрана, аудио остаётся в сервисе.
 * - Зависимости: [library], контроллер медиасессии и жизненный цикл экрана.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun PlaybackScreen(id: UUID, library: PlaybackLibrary, onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val opening = remember(library, id, context) { PlaybackOpening(id, library, scope) }
    val state by opening.state.collectAsStateWithLifecycle()
    val error = (state as? PlaybackState.Failed)?.message
    var controller by remember(opening) { mutableStateOf<MediaController?>(null) }
    DisposableEffect(opening) {
        opening.connect()
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        var disposed = false
        future.addListener({
            if (!disposed) {
                try {
                    controller = future.get()
                    opening.dispatch(PlaybackAction.Connected)
                } catch (e: ExecutionException) {
                    opening.dispatch(PlaybackAction.Failure("Не удалось подключиться к плееру"))
                }
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            MediaController.releaseFuture(future)
        }
    }

    val current = state.sourceOrNull
    val player = controller
    val video = current?.media?.let { it.type == MediaType.Video && !it.isOnlyAudio } == true
    if (current != null && player != null) {
        DisposableEffect(current, player, lifecycle) {
            val item = current.media
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) opening.dispatch(PlaybackAction.PlayerReady)
                }

                override fun onPlayerError(failure: PlaybackException) {
                    opening.dispatch(PlaybackAction.Failure("Не удалось воспроизвести скачанный файл"))
                }
            }
            player.addListener(listener)
            var opened = false
            fun open() {
                if (opened || !library.owns(current)) return
                opened = true
                if (player.currentMediaItem?.mediaId != id.toString() ||
                    player.currentMediaItem?.mediaMetadata?.extras?.getString(PlaybackService.SESSION) != current.session.token) {
                    val metadata = MediaMetadata.Builder().setTitle(item.title)
                         .setExtras(Bundle().apply { putString(PlaybackService.SESSION, current.session.token) }).build()
                    player.setMediaItem(MediaItem.Builder().setMediaId(id.toString())
                        .setUri(Uri.fromFile(current.file)).setMediaMetadata(metadata).build(),
                        item.position.progressSeconds * 1000L)
                    player.prepare()
                    player.play()
                } else if (player.playbackState == Player.STATE_ENDED) {
                    player.seekTo(0)
                    player.play()
                } else if (player.playerError != null) {
                    player.prepare()
                    player.play()
                }
            }
            fun pauseVideo() {
                if (video && library.owns(current) && player.currentMediaItem?.mediaId == id.toString()) player.pause()
            }
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> open()
                    Lifecycle.Event.ON_STOP -> pauseVideo()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) open()
            onDispose {
                pauseVideo()
                lifecycle.removeObserver(observer)
                player.removeListener(listener)
            }
        }
    }

    val activity = LocalActivity.current
    val windowMode = remember(activity, id) { activity?.let { VideoWindow(it) } }
    val fullscreen = video && error == null && windowMode?.fullscreen == true
    BackHandler(enabled = fullscreen) { windowMode?.exit() }

    // В обоих режимах AndroidView остаётся на одном месте в дереве Compose.
    val layout = if (fullscreen) Modifier.background(Color.Black)
        else Modifier.safeDrawingPadding().padding(horizontal = 16.dp)
    Column(Modifier.fillMaxSize().then(layout)) {
        if (!fullscreen) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("Назад") }
                Text(current?.media?.title ?: "Плеер", style = MaterialTheme.typography.titleLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (error != null) {
            Text(error.orEmpty())
        } else if (current == null || player == null) {
            CircularProgressIndicator()
        } else if (video) {
            AndroidView(
                factory = { context ->
                    PlayerView(context).apply {
                        setBackgroundColor(android.graphics.Color.BLACK)
                        setEnableComposeSurfaceSyncWorkaround(true)
                    }
                },
                update = { view ->
                    view.player = player
                    if (windowMode != null) {
                        view.setFullscreenButtonClickListener(windowMode::setExpanded)
                        view.setFullscreenButtonState(fullscreen)
                    }
                },
                onRelease = { view ->
                    windowMode?.exit()
                    view.player = null
                },
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        } else {
            key(id) { AudioControls(player) }
        }
    }
}

/** Кнопка и шкала читают время у работающей сессии, в том числе после возврата из библиотеки. */
@Composable
private fun AudioControls(player: Player) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var position by remember { mutableLongStateOf(0) }
    var duration by remember { mutableLongStateOf(0) }
    var playing by remember { mutableStateOf(false) }
    var scrubPosition by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(player, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                position = player.currentPosition.coerceAtLeast(0)
                duration = player.duration.coerceAtLeast(0)
                playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
                delay(250)
            }
        }
    }

    val shown = scrubPosition ?: position.toFloat()
    Text("${formatDuration((shown / 1000).toInt())} / ${formatDuration(duration.takeIf { it > 0 }?.div(1000)?.toInt())}")
    Slider(
        value = shown.coerceIn(0f, duration.toFloat()),
        valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
        enabled = duration > 0,
        onValueChange = { scrubPosition = it },
        onValueChangeFinished = {
            scrubPosition?.let {
                position = it.toLong()
                player.seekTo(position)
            }
            scrubPosition = null
        }
    )
    Button(onClick = {
        if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            player.play()
        }
    }) {
        Text(if (playing) "Пауза" else "Воспроизвести")
    }
}
