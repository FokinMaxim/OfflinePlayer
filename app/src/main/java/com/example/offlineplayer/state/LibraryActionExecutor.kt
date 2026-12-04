package com.example.offlineplayer.state

import com.example.offlineplayer.media.SavedMedia

/**
 * Исполнитель действий: S' = f(S, A). Единственное место, где рождается новое состояние.
 * Чистая функция: ни диска, ни сети, ни потоков — поэтому проверяется обычным unit-тестом.
 *
 * Компонент:
 * - Вход: текущее состояние и действие.
 * - Выход: новое состояние.
 * - Конфигурация: нет.
 * - Зависимости: нет.
 */
class LibraryActionExecutor {

    fun execute(state: LibraryState, action: LibraryAction): LibraryState = when (action) {
        LibraryAction.RefreshRequested -> state.copy(
            isRefreshing = true,
            refreshRequestId = state.refreshRequestId + 1
        )

        // Удаление и отмена применяются сразу, не дожидаясь репозитория: строка уезжает
        // вместе с жестом свайпа. Репозиторий потом пришлёт тот же список.
        is LibraryAction.DeleteClicked -> {
            val media = state.items.firstOrNull { it.id == action.id }
            if (media == null) {
                state
            } else {
                state.copy(items = state.items - media, lastDeleted = media)
            }
        }

        is LibraryAction.UndoDeleteClicked -> state.copy(
            items = state.items.with(action.media),
            lastDeleted = null
        )

        is LibraryAction.UndoOfferDismissed -> state.copy(lastDeleted = null)

        // Состояние не меняется: нажатие — это команда очереди загрузок, а новый статус
        // придёт обратно обычным LibraryChanged, когда репозиторий его запишет.
        is LibraryAction.DownloadClicked -> state

        is LibraryAction.LibraryChanged -> state.copy(
            items = action.items.sortedByDescending { it.downloadedAt },
            isLoading = false
        )

        is LibraryAction.DownloadProgressChanged -> state.copy(progressById = action.progressById)

        // Завершение устаревшего обновления не гасит индикатор: более новое ещё идёт.
        is LibraryAction.RefreshFinished ->
            if (action.requestId < state.refreshRequestId) {
                state
            } else {
                state.copy(isRefreshing = false)
            }
    }

    /** Вставка или замена по id с сохранением порядка «новые сверху». */
    private fun List<SavedMedia>.with(media: SavedMedia): List<SavedMedia> =
        (filterNot { it.id == media.id } + media).sortedByDescending { it.downloadedAt }
}
