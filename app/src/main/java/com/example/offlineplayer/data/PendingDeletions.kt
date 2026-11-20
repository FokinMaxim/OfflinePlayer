package com.example.offlineplayer.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Записи, удалённые на телефоне, но ещё не удалённые на сервере. Без этого списка синхронизация
 * не отличила бы «удалил я» от «добавили на другом устройстве, а я ещё не видел» — и вернула бы
 * удалённую запись. Хранится в файле (id по одному в строке), чтобы удаление без сети
 * пережило перезапуск приложения.
 *
 * Компонент:
 * - Вход: [add], [remove], [all].
 * - Выход: множество id; файл [file].
 * - Конфигурация: [file].
 * - Зависимости: [io] — диспетчер для работы с диском.
 */
class PendingDeletions(
    private val file: File,
    private val io: CoroutineDispatcher
) {
    private val mutex = Mutex()
    private var ids: Set<String>? = null

    suspend fun all(): Set<String> = access { it }

    suspend fun add(id: String) = update { it + id }

    suspend fun remove(done: Set<String>) = update { it - done }

    private suspend fun update(change: (Set<String>) -> Set<String>) = access { current ->
        val next = change(current)
        if (next != current) {
            file.writeText(next.joinToString("\n"))
            ids = next
        }
    }

    /** Одна корутина за раз, на [io], с прочитанным файлом. */
    private suspend fun <T> access(block: (Set<String>) -> T): T = mutex.withLock {
        withContext(io) {
            val current = ids ?: read().also { ids = it }
            block(current)
        }
    }

    private fun read(): Set<String> =
        if (file.exists()) file.readLines().filter { it.isNotBlank() }.toSet() else emptySet()
}
