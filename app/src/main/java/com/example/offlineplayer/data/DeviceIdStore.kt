package com.example.offlineplayer.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Идентификатор этого устройства для поля `last_updated_by` на сервере. Случайный UUID,
 * созданный при первом обращении и сохранённый в файл: аппаратные идентификаторы не нужны
 * и не стоит их раскрывать серверу.
 *
 * Компонент:
 * - Вход: вызов [get].
 * - Выход: строка-идентификатор, одна и та же при каждом запуске.
 * - Конфигурация: [file].
 * - Зависимости: [io] — диспетчер для работы с диском.
 */
class DeviceIdStore(
    private val file: File,
    private val io: CoroutineDispatcher
) {
    private val mutex = Mutex()
    private var cached: String? = null

    suspend fun get(): String = mutex.withLock {
        cached ?: withContext(io) { readOrCreate() }.also { cached = it }
    }

    private fun readOrCreate(): String {
        val existing = if (file.exists()) file.readText().trim() else ""
        if (runCatching { UUID.fromString(existing) }.isSuccess) return existing
        return UUID.randomUUID().toString().also { file.writeText(it) }
    }
}
