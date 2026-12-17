package com.example.offlineplayer.ui.list

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.offlineplayer.data.*
import com.example.offlineplayer.download.MediaDownloads
import com.example.offlineplayer.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.io.IOException

sealed interface LibraryEvent {
    data class ShowError(val message: String) : LibraryEvent
}

/**
 * Компонент. Вход — действия экрана и результаты сервисов. Выход — StateFlow и разовые ошибки.
 * Конфигурация — повтор подписки с задержкой. Зависимости — фасад, загрузки, чистый исполнитель.
 */
class LibraryViewModel(
    private val repository: MediaRepository,
    private val downloads: MediaDownloads,
    private val executor: LibraryActionExecutor
) : ViewModel() {
    private val current = MutableStateFlow(LibraryState(isLoading = true))
    val state = current.asStateFlow()
    private val messages = Channel<LibraryEvent>(Channel.UNLIMITED)
    val events = messages.receiveAsFlow()

    init {
        viewModelScope.launch(CoroutineName("observe-library")) {
            repository.observeLibrary().retryWhen { error, attempt ->
                if (error !is IOException) return@retryWhen false
                if (attempt == 0L) message("Не удалось прочитать медиатеку")
                delay(1000)
                true
            }.collect { onAction(LibraryAction.LibraryChanged(it)) }
        }
        viewModelScope.launch(CoroutineName("observe-work")) {
            repository.work.collect { onAction(LibraryAction.WorkChanged(it)) }
        }
        viewModelScope.launch(CoroutineName("observe-sync")) {
            repository.syncState.collect { onAction(LibraryAction.SyncChanged(it)) }
        }
        viewModelScope.launch(CoroutineName("observe-errors")) {
            repository.syncErrors.collect { message(it.toSyncMessage()) }
        }
        viewModelScope.launch(CoroutineName("download-errors")) {
            downloads.errors.collect { message(it) }
        }
        viewModelScope.launch(CoroutineName("observe-downloads")) {
            downloads.progress.collect { onAction(LibraryAction.DownloadProgressChanged(it)) }
        }
        onAction(LibraryAction.RefreshRequested)
    }

    private fun message(text: String) { messages.trySend(LibraryEvent.ShowError(text)) }

    fun onAction(action: LibraryAction) {
        val old = current.value
        val next = executor.execute(old, action)
        if (action is LibraryAction.DownloadClicked) {
            downloads.toggle(action.media)
            return
        }
        if (next === old) return
        current.value = if (next.command == null) next else executor.execute(next, LibraryAction.CommandAccepted)
        if (action is LibraryAction.RefreshFinished) action.error?.let { message(it.toSyncMessage()) }
        val command = next.command ?: return
        val receipt = repository.submit(command)
        viewModelScope.launch(CoroutineName("library-receipt")) {
            val failure = try { receipt.await(); null } catch (e: IOException) { e }
            if (command == Intent.Refresh) onAction(LibraryAction.RefreshFinished(next.refreshRequestId, failure))
            else if (failure != null) message(failure.message ?: "Не удалось изменить медиатеку")
        }
    }
}
