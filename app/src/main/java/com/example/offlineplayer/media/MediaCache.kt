package com.example.offlineplayer.media

import kotlinx.coroutines.flow.Flow
import java.io.IOException
import java.util.UUID

/**
 * Локальный кэш медиатеки: единственное место, где записи переживают перезапуск.
 *
 * Интерфейс, а не класс, потому что хранилище подменяемо: приложение работает на базе данных,
 * тесты экранов и репозитория — на реализации в памяти. Репозиторий о разнице не знает.
 *
 * Все функции main-safe: их можно звать с главного потока.
 *
 * Компонент:
 * - Вход: [observeAll], [loadAll], [get], [saveAll], [put], [delete].
 * - Выход: записи медиатеки; [IOException], если хранилище недоступно.
 * - Конфигурация: нет.
 * - Зависимости: нет.
 */
interface MediaCache : Journal {

    /** Весь список, с новой выдачей после каждого изменения. */
    fun observeAll(): Flow<List<SavedMedia>>

    /** Разовый снимок всего списка. */
    suspend fun loadAll(): List<SavedMedia>

    /** Одна запись по id; null, если такой нет. */
    suspend fun get(id: UUID): SavedMedia?

    /** Проверка внутри очереди. Скрытые строки доступны только для завершения Undo и защиты файлов. */
    suspend fun visible(id: UUID): SavedMedia? =
        if (pending().any { it.status == "offer" && it.uid == id.toString() }) null else get(id)

    /** Заменяет весь кэш списком [items]. */
    suspend fun saveAll(items: List<SavedMedia>)

    /** Добавляет или заменяет запись по id. */
    suspend fun put(media: SavedMedia)

    /** Удаляет запись по id. Возвращает false, если её не было. */
    suspend fun delete(id: UUID): Boolean
}
