package com.example.offlineplayer.state

import com.example.offlineplayer.data.Intent

/**
 * Компонент. Вход — состояние и действие. Выход — следующее состояние и принятая команда.
 * Конфигурации и зависимостей нет. Ошибка и завершение старого запроса отбрасываются вместе.
 */
class LibraryActionExecutor {
    fun execute(state: LibraryState, action: LibraryAction): LibraryState = when (action) {
        LibraryAction.CommandAccepted -> state.copy(command = null)
        LibraryAction.RefreshRequested -> state.copy(isRefreshing = true,
            refreshRequestId = state.refreshRequestId + 1, command = Intent.Refresh)
        is LibraryAction.DeleteClicked ->
            if (state.items.none { it.id == action.id }) state
            else state.copy(command = Intent.Delete(action.id, action.token))
        is LibraryAction.UndoDeleteClicked ->
            if (state.offer?.token != action.token) state
            else state.copy(command = Intent.Restore(action.token))
        is LibraryAction.Resolve -> state.copy(command = Intent.Resolve(action.token, action.keep))
        is LibraryAction.DownloadClicked -> state
        is LibraryAction.LibraryChanged -> state.copy(
            items = action.items.sortedByDescending { it.downloadedAt }, isLoading = false)
        is LibraryAction.WorkChanged -> state.copy(
            offer = action.tasks.lastOrNull { it.status == "offer" },
            conflict = action.tasks.firstOrNull { it.status in setOf("conflict", "legacyJson", "sourceConflict") },
            waiting = action.tasks.filter { it.status == "waiting" }.map { it.id }.toSet())
        is LibraryAction.SyncChanged -> state.copy(sync = action.state)
        is LibraryAction.DownloadProgressChanged -> state.copy(progressById = action.progressById)
        is LibraryAction.RefreshFinished -> if (action.requestId != state.refreshRequestId) state
            else state.copy(isRefreshing = false)
    }
}
