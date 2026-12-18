package com.example.offlineplayer.state

import com.example.offlineplayer.data.*
import com.example.offlineplayer.media.DownloadStatus

/**
 * Компонент. Вход — состояние и действие. Выход — следующее состояние и принятая команда.
 * Конфигурации и зависимостей нет. Ошибка и завершение старого запроса отбрасываются вместе.
 */
class LibraryActionExecutor {
    fun execute(state: LibraryState, action: LibraryAction): LibraryState = when (action) {
        is LibraryAction.OperationFinished -> state.copy(pending = state.pending - action.intent)
        LibraryAction.Refresh -> state.copy(awaitingRefresh = true,
            refreshRequestId = state.refreshRequestId + 1)
        is LibraryAction.DeleteMedia ->
            if (state.items.none { it.id == action.id } || state.pending.any { it is Intent.Delete && it.id == action.id }) state
            else state.start(Intent.Delete(action.id, action.token))
        is LibraryAction.UndoDelete ->
            if (state.offer?.token != action.token) state
            else state.start(Intent.Restore(action.token))
        is LibraryAction.Resolve -> state.start(Intent.Resolve(action.token, action.keep))
        is LibraryAction.ToggleDownload -> toggle(state, action)
        is LibraryAction.LibraryChanged -> state.copy(
            items = action.items.sortedByDescending { it.downloadedAt }, isLoading = false)
        is LibraryAction.WorkChanged -> state.copy(
            hidden = action.tasks.filter { it.status == "offer" }.map { it.id }.toSet(),
            attempts = action.tasks.filter { it.status == "waiting" || it.status == "running" }
                .associate { it.id to it.attempt() },
            finalizing = action.tasks.filter { it.status == "finalizing" }.map { it.id }.toSet(),
            offer = action.tasks.lastOrNull { it.status == "offer" },
            conflict = action.tasks.firstOrNull { task ->
                task.status in setOf("conflict", "legacyJson", "sourceConflict") &&
                    action.tasks.none { it.uid == task.uid && it.status in setOf("offer", "finalizing") }
            },
            waiting = action.tasks.filter { it.status == "waiting" }.map { it.id }.toSet())
        is LibraryAction.SyncChanged -> state.copy(sync = action.state)
        is LibraryAction.DownloadProgressChanged -> state.copy(progressById = action.progressById)
        is LibraryAction.RefreshFinished -> if (action.requestId != state.refreshRequestId) state
            else state.copy(awaitingRefresh = false)
    }

    private fun LibraryState.start(intent: Intent) =
        if (intent in pending) this else copy(pending = pending + intent)

    private fun toggle(state: LibraryState, action: LibraryAction.ToggleDownload): LibraryState {
        val item = state.items.find { it.id == action.media.id } ?: return state
        if (item.generation != action.media.generation || item.downloadStatus == DownloadStatus.Completed) return state
        val last = state.pending.lastOrNull {
            (it is Intent.Start && it.attempt.id == item.id) || (it is Intent.Pause && it.attempt.id == item.id)
        }
        val active = if (last == null) state.attempts[item.id] else (last as? Intent.Start)?.attempt
        return if (active == null) state.start(Intent.Start(Attempt(item.id, item.generation, action.token)))
            else state.start(Intent.Pause(active))
    }
}
