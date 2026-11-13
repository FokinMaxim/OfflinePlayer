package com.example.offlineplayer.media

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * Локальный кэш медиатеки поверх синхронного [MediaStorage].
 *
 * Все функции main-safe: их можно звать с главного потока, файл читается и пишется на [io]
 * внутри самих функций. [MediaStorage] не потокобезопасен, а пул IO многопоточный, поэтому
 * к хранилищу пускается одна корутина за раз ([mutex]). Иначе два одновременных `put`
 * на разных потоках поменяли бы список одновременно — та самая гонка из лекции.
 *
 * Файл читается один раз, при первом обращении; дальше хранилище держит список в памяти
 * и после каждого изменения записывает его на диск.
 *
 * Компонент:
 * - Вход: suspend-вызовы `loadAll`, `saveAll`, `get`, `put`, `delete`.
 * - Выход: записи из файла; [IOException], если диск не прочитался или не записался.
 * - Конфигурация: нет (путь к файлу задан в [storage]).
 * - Зависимости: [storage], [io] — диспетчер для работы с диском (`Dispatchers.IO`).
 */
class MediaCache(
    private val storage: MediaStorage,
    private val io: CoroutineDispatcher
) {
    private val mutex = Mutex()

    // Трогается только под [mutex], поэтому синхронизация не нужна.
    private var loaded = false

    /** Весь список из кэша. */
    suspend fun loadAll(): List<SavedMedia> = access { storage.items }

    /** Заменяет весь кэш списком [items] и записывает его на диск. */
    suspend fun saveAll(items: List<SavedMedia>) = access {
        storage.replaceAll(items)
        storage.save()
    }

    /** Одна запись по id; null, если такой нет. */
    suspend fun get(id: UUID): SavedMedia? = access { storage.items.firstOrNull { it.id == id } }

    /** Добавляет или заменяет запись (по id) и записывает кэш на диск. */
    suspend fun put(media: SavedMedia) = access {
        storage.add(media)
        storage.save()
    }

    /** Удаляет запись по id. Возвращает false, если её не было, — тогда диск не трогается. */
    suspend fun delete(id: UUID): Boolean = access {
        storage.remove(id).also { removed -> if (removed) storage.save() }
    }

    /** Единственный вход к [storage]: по одной корутине за раз, на [io], с прочитанным файлом. */
    private suspend fun <T> access(block: () -> T): T = mutex.withLock {
        withContext(io) {
            if (!loaded) {
                storage.load()
                loaded = true
            }
            block()
        }
    }
}
