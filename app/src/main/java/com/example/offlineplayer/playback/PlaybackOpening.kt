package com.example.offlineplayer.playback

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID

internal sealed interface PlaybackState {
    data object Connecting : PlaybackState
    data object Opening : PlaybackState
    data class Ready(val source: PlaybackSource) : PlaybackState
    data class Failed(val message: String, val source: PlaybackSource?) : PlaybackState
}

internal sealed interface PlaybackAction {
    data object Connected : PlaybackAction
    data class Opened(val source: PlaybackSource) : PlaybackAction
    data class Failure(val message: String) : PlaybackAction
    data object PlayerReady : PlaybackAction
}

internal val PlaybackState.sourceOrNull: PlaybackSource?
    get() = when (this) {
        is PlaybackState.Ready -> source
        is PlaybackState.Failed -> source
        PlaybackState.Connecting, PlaybackState.Opening -> null
    }

internal fun reducePlayback(state: PlaybackState, action: PlaybackAction): PlaybackState =
    when (action) {
        PlaybackAction.Connected -> if (state == PlaybackState.Connecting) PlaybackState.Opening else state
        is PlaybackAction.Opened -> if (state == PlaybackState.Opening) PlaybackState.Ready(action.source) else state
        is PlaybackAction.Failure -> PlaybackState.Failed(action.message, state.sourceOrNull)
        PlaybackAction.PlayerReady -> state.sourceOrNull?.let { PlaybackState.Ready(it) } ?: state
    }

/**
 * Компонент открытия записи. Вход — события подключения и плеера, выход — состояние экрана.
 * Зависимости — медиатека и область экрана. Номер выдаётся до подключения контроллера.
 */
internal class PlaybackOpening(
    private val id: UUID,
    private val library: PlaybackLibrary,
    private val scope: CoroutineScope
) {
    private var request: Long? = null

    fun connect() {
        if (request == null) request = library.requestOpen()
    }
    private val current = MutableStateFlow<PlaybackState>(PlaybackState.Connecting)
    val state = current.asStateFlow()

    fun dispatch(action: PlaybackAction) {
        val before = current.value
        current.update { reducePlayback(it, action) }
        if (before == PlaybackState.Connecting && current.value == PlaybackState.Opening) {
            scope.launch(CoroutineName("open-playback")) {
                try {
                    dispatch(PlaybackAction.Opened(library.open(id, requireNotNull(request))))
                } catch (e: IOException) {
                    dispatch(PlaybackAction.Failure(e.localizedMessage ?: "Не удалось открыть файл"))
                }
            }
        }
    }
}
