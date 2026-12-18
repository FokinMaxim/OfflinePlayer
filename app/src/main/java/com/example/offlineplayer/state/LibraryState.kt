package com.example.offlineplayer.state

import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.data.Attempt
import com.example.offlineplayer.data.Intent
import com.example.offlineplayer.data.SyncState
import com.example.offlineplayer.media.Operation
import java.util.UUID

/**
 * Состояние экрана «Библиотека»: единственный источник правды о том, что сейчас на экране.
 * Разовых событий (ошибок для снекбара) здесь нет: они идут отдельным потоком
 * [com.example.offlineplayer.ui.list.LibraryEvent], иначе после поворота показались бы снова.
 *
 * Компонент:
 * - Вход: новое состояние от [LibraryActionExecutor] через [com.example.offlineplayer.ui.list.LibraryViewModel].
 * - Выход: слепок состояния, на который подписан экран.
 * - Конфигурация: нет.
 * - Зависимости: нет.
 */
data class LibraryState(
    /** Всегда отсортирован: новые скачанные сверху. */
    val items: List<SavedMedia> = emptyList(),
    /** Кэш ещё не прочитан ни разу. */
    val isLoading: Boolean = false,
    /** Подтверждение ручного запроса может ожидать в очереди до начала HTTP. */
    val awaitingRefresh: Boolean = false,
    val hidden: Set<UUID> = emptySet(),
    val offer: Operation? = null,
    val conflict: Operation? = null,
    val waiting: Set<UUID> = emptySet(),
    val pending: List<Intent> = emptyList(),
    val attempts: Map<UUID, Attempt> = emptyMap(),
    val finalizing: Set<UUID> = emptySet(),
    val sync: SyncState = SyncState.Idle,
    /**
     * Проценты идущих загрузок по id записи. Состояние экрана, а не медиатеки: на диск их
     * не пишут, после перезапуска их нет, а строка без процентов показывает просто статус.
     */
    val progressById: Map<UUID, Int> = emptyMap(),
    /** Номер последнего запрошенного обновления; завершения с меньшим номером устарели. */
    val refreshRequestId: Int = 0
) {
    val isRefreshing get() = awaitingRefresh || sync is SyncState.Running
    val isBusy get() = pending.isNotEmpty() || finalizing.isNotEmpty() || isRefreshing
    val availableUndo get() = offer?.takeUnless { Intent.Restore(it.token) in pending }
    val visibleItems: List<SavedMedia>
        get() {
            val deleting = pending.filterIsInstance<Intent.Delete>().map { it.id }.toSet()
            return items.filterNot { it.id in deleting || it.id in hidden || it.id in finalizing }
        }
}
