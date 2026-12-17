package com.example.offlineplayer.state

import com.example.offlineplayer.media.SavedMedia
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
    /** Идёт обновление с сервера; список при этом остаётся на экране. */
    val isRefreshing: Boolean = false,
    val offer: com.example.offlineplayer.media.Operation? = null,
    val conflict: com.example.offlineplayer.media.Operation? = null,
    val waiting: Set<UUID> = emptySet(),
    val command: com.example.offlineplayer.data.Intent? = null,
    val sync: com.example.offlineplayer.data.SyncState = com.example.offlineplayer.data.SyncState.Idle,
    /**
     * Проценты идущих загрузок по id записи. Состояние экрана, а не медиатеки: на диск их
     * не пишут, после перезапуска их нет, а строка без процентов показывает просто статус.
     */
    val progressById: Map<UUID, Int> = emptyMap(),
    /** Номер последнего запрошенного обновления; завершения с меньшим номером устарели. */
    val refreshRequestId: Int = 0
)
