package com.example.offlineplayer.state

import com.example.offlineplayer.media.SavedMedia
import java.util.UUID

/**
 * Все способы изменить состояние «Библиотеки». Состояние меняется только через эти действия.
 * `sealed`, чтобы `when` в исполнителе без `else` не позволил забыть новый вариант.
 */
sealed interface LibraryAction {

    // Действия пользователя

    /** Забрать список с сервера: кнопка «Обновить». */
    data object RefreshRequested : LibraryAction

    data class DeleteClicked(val id: UUID) : LibraryAction

    /** Несёт саму запись, чтобы действие целиком описывало намерение. */
    data class UndoDeleteClicked(val media: SavedMedia) : LibraryAction

    data object UndoOfferDismissed : LibraryAction

    // Ответы слоя данных

    /** Репозиторий опубликовал новую версию списка (после чтения кэша или любого изменения). */
    data class LibraryChanged(val items: List<SavedMedia>) : LibraryAction

    /** Обновление номер [requestId] закончилось — успешно или с ошибкой. */
    data class RefreshFinished(val requestId: Int) : LibraryAction
}
