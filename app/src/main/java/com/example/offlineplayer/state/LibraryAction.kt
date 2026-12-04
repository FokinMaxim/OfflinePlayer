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

    /**
     * Предложение «Отменить» закрылось: удаление стало окончательным. Несёт запись, потому что
     * вместе с ней удаляется и скачанный файл, а в состоянии её к этому моменту уже нет.
     */
    data class UndoOfferDismissed(val media: SavedMedia) : LibraryAction

    /** Нажатие на кнопку статуса загрузки. Что делать, решает статус самой записи. */
    data class DownloadClicked(val media: SavedMedia) : LibraryAction

    // Ответы слоя данных

    /** Репозиторий опубликовал новую версию списка (после чтения кэша или любого изменения). */
    data class LibraryChanged(val items: List<SavedMedia>) : LibraryAction

    /** Очередь сообщила новые проценты идущих загрузок. */
    data class DownloadProgressChanged(val progressById: Map<UUID, Int>) : LibraryAction

    /** Обновление номер [requestId] закончилось — успешно или с ошибкой. */
    data class RefreshFinished(val requestId: Int) : LibraryAction
}
