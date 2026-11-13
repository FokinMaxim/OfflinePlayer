package com.example.offlineplayer.ui.edit

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.UUID

/** Что показывает экран редактирования. */
sealed interface MediaEditState {
    /** Запись читается из кэша. */
    data object Loading : MediaEditState

    /** Форма. [initial] == null — создание новой записи. */
    data class Editing(val initial: SavedMedia?, val isSaving: Boolean = false) : MediaEditState

    /** Запись, которую просили открыть, не нашлась (например, её удалили). */
    data object NotFound : MediaEditState
}

/** Разовые события экрана редактирования. */
sealed interface MediaEditEvent {
    /** Запись сохранена — экран можно закрывать. */
    data object Saved : MediaEditEvent

    data class ShowError(val message: String) : MediaEditEvent
}

/**
 * ViewModel экрана редактирования. Запись получает по id из репозитория, а не из списка
 * соседнего экрана: так редактор не зависит от того, успел ли загрузиться список.
 *
 * Экран закрывается только по событию [MediaEditEvent.Saved], то есть после того, как
 * [MediaRepository.save] закончился. Закрой мы его сразу, `viewModelScope` отменился бы
 * вместе с ViewModel и мог прервать сохранение на полпути.
 *
 * Компонент:
 * - Вход: [mediaId] (из маршрута); вызов [save].
 * - Выход: [state]; [events] — «сохранено» и ошибки.
 * - Конфигурация: нет.
 * - Зависимости: [repository].
 */
class MediaEditViewModel(
    mediaId: UUID?,
    private val repository: MediaRepository
) : ViewModel() {

    private val log = LoggerFactory.getLogger(MediaEditViewModel::class.java)

    private val _state = MutableStateFlow<MediaEditState>(
        if (mediaId == null) MediaEditState.Editing(initial = null) else MediaEditState.Loading
    )
    val state: StateFlow<MediaEditState> = _state.asStateFlow()

    private val _events = Channel<MediaEditEvent>(Channel.BUFFERED)
    val events: Flow<MediaEditEvent> = _events.receiveAsFlow()

    init {
        if (mediaId != null) load(mediaId)
    }

    fun save(media: SavedMedia) {
        val current = _state.value
        // Двойной тап по «Сохранить» не должен запустить второе сохранение.
        if (current !is MediaEditState.Editing || current.isSaving) return
        _state.value = current.copy(isSaving = true)

        viewModelScope.launch(CoroutineName("save-media")) {
            try {
                repository.save(media)
                _events.send(MediaEditEvent.Saved)
            } catch (e: IOException) {
                log.warn("save {} failed", media.id, e)
                _state.update { state ->
                    if (state is MediaEditState.Editing) state.copy(isSaving = false) else state
                }
                _events.send(MediaEditEvent.ShowError("Не удалось сохранить изменения"))
            }
        }
    }

    private fun load(id: UUID) {
        viewModelScope.launch(CoroutineName("load-media")) {
            _state.value = try {
                repository.getMedia(id)?.let { MediaEditState.Editing(initial = it) } ?: MediaEditState.NotFound
            } catch (e: IOException) {
                log.warn("load {} failed", id, e)
                MediaEditState.NotFound
            }
        }
    }
}
