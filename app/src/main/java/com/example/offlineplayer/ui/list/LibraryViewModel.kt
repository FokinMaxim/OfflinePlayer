package com.example.offlineplayer.ui.list

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.download.MediaDownloads
import com.example.offlineplayer.state.LibraryAction
import com.example.offlineplayer.state.LibraryActionExecutor
import com.example.offlineplayer.state.LibraryState
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.IOException

/** Разовые события экрана «Библиотека»: показываются один раз и после поворота не повторяются. */
sealed interface LibraryEvent {
    data class ShowError(val message: String) : LibraryEvent
}

/**
 * ViewModel экрана «Библиотека». Принимает действия, получает новое состояние у чистого
 * [executor] и запускает работу со слоем данных. Сама с диском и сетью не работает и потоки
 * не выбирает: все вызовы [repository] main-safe, поэтому корутины идут на главном потоке
 * (умолчание `viewModelScope`) и отменяются, когда экран закрыт насовсем.
 *
 * Компонент:
 * - Вход: [LibraryAction] через [onAction]; новые версии списка из [MediaRepository.observeLibrary];
 *   ошибки фоновой синхронизации из [MediaRepository.syncErrors]; проценты из [MediaDownloads.progress].
 * - Выход: [state] — состояние экрана; [events] — разовые события (ошибки для снекбара).
 * - Конфигурация: нет.
 * - Зависимости: [repository], [downloads], [executor].
 */
class LibraryViewModel(
    private val repository: MediaRepository,
    private val downloads: MediaDownloads,
    private val executor: LibraryActionExecutor
) : ViewModel() {

    private val log = LoggerFactory.getLogger(LibraryViewModel::class.java)

    private val _state = MutableStateFlow(LibraryState(isLoading = true))
    val state: StateFlow<LibraryState> = _state.asStateFlow()

    // Channel, а не SharedFlow: во время поворота подписчика нет, и SharedFlow потерял бы
    // ошибку. Channel держит её, пока новый экран не подпишется, и отдаёт ровно одному получателю.
    private val _events = Channel<LibraryEvent>(Channel.BUFFERED)
    val events: Flow<LibraryEvent> = _events.receiveAsFlow()

    init {
        observeLibrary()
        observeSyncErrors()
        observeDownloads()
        // При открытии библиотеки — синхронизация с сервером: подтянуть правки с других устройств.
        onAction(LibraryAction.RefreshRequested)
    }

    fun onAction(action: LibraryAction) {
        val newState = _state.updateAndGet { executor.execute(it, action) }
        runEffect(action, newState)
    }

    /** Работа со слоем данных, которую вызывает действие. Состояние здесь уже новое. */
    private fun runEffect(action: LibraryAction, state: LibraryState) {
        when (action) {
            LibraryAction.RefreshRequested -> refresh(state.refreshRequestId)
            is LibraryAction.DeleteClicked ->
                launchCommand("delete-media", "Не удалось удалить запись") { repository.delete(action.id) }
            is LibraryAction.UndoDeleteClicked ->
                launchCommand("undo-delete", "Не удалось вернуть запись") { repository.save(action.media) }
            // Удаление стало окончательным: отменять уже нечем, значит и файл держать незачем.
            is LibraryAction.UndoOfferDismissed ->
                launchCommand("remove-file", "Не удалось удалить файл") {
                    downloads.removeFile(action.media.id)
                }
            is LibraryAction.DownloadClicked -> downloads.toggle(action.media)
            is LibraryAction.LibraryChanged,
            is LibraryAction.DownloadProgressChanged,
            is LibraryAction.RefreshFinished -> Unit
        }
    }

    private fun observeLibrary() {
        viewModelScope.launch(CoroutineName("observe-library")) {
            repository.observeLibrary()
                .catch { e ->
                    if (e !is IOException) throw e
                    log.warn("observeLibrary: cache is unreadable", e)
                    _events.send(LibraryEvent.ShowError("Не удалось прочитать медиатеку"))
                    emit(emptyList())
                }
                .collect { items -> onAction(LibraryAction.LibraryChanged(items)) }
        }
    }

    /** Ошибки синхронизации, которую репозиторий запустил сам после правки. */
    private fun observeSyncErrors() {
        viewModelScope.launch(CoroutineName("observe-sync-errors")) {
            repository.syncErrors.collect { e -> _events.send(LibraryEvent.ShowError(e.toSyncMessage())) }
        }
    }

    /** Проценты идущей загрузки. Живут только в памяти очереди, поэтому и подписка своя. */
    private fun observeDownloads() {
        viewModelScope.launch(CoroutineName("observe-downloads")) {
            downloads.progress.collect { onAction(LibraryAction.DownloadProgressChanged(it)) }
        }
    }

    private fun refresh(requestId: Int) {
        viewModelScope.launch(CoroutineName("refresh-library")) {
            try {
                repository.refreshFromBackend()
            } catch (e: IOException) {
                // Кэш не тронут, поэтому список на экране остаётся; пользователю — одно сообщение.
                log.warn("refresh #{} failed", requestId, e)
                _events.send(LibraryEvent.ShowError(e.toSyncMessage()))
            }
            // Сюда не попадаем при отмене: CancellationException не ловится и летит дальше.
            onAction(LibraryAction.RefreshFinished(requestId))
        }
    }

    /** Команда слоя данных в своей именованной корутине; ошибка диска или сети — событие для снекбара. */
    private fun launchCommand(name: String, errorMessage: String, command: suspend () -> Unit) {
        viewModelScope.launch(CoroutineName(name)) {
            try {
                command()
            } catch (e: IOException) {
                log.warn("{} failed", name, e)
                _events.send(LibraryEvent.ShowError(errorMessage))
            }
        }
    }
}
