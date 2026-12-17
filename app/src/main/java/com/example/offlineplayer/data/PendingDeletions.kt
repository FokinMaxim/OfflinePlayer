package com.example.offlineplayer.data

import com.example.offlineplayer.media.*
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.UUID

class LegacyJournalError(cause: IOException) : IOException(
    "Не удалось прочитать старый журнал удалений. Синхронизация приостановлена", cause
)

/** Читает журнал v1 до первого GET. Ошибка чтения запрещает PATCH, локальные данные доступны. */
class PendingDeletions(private val file: File, private val io: CoroutineDispatcher) {
    suspend fun read(): Set<UUID> = withContext(io) {
        try {
            if (!file.exists()) emptySet() else file.readLines().filter(String::isNotBlank).map { line ->
                val id = runCatching { UUID.fromString(line) }.getOrNull()
                if (id == null || id.toString() != line.lowercase()) throw IOException("Повреждён журнал удалений")
                id
            }.toSet()
        } catch (e: IOException) {
            throw LegacyJournalError(e)
        }
    }

    suspend fun commit(cache: MediaCache, ids: Set<UUID>) {
        cache.transaction {
            for (id in ids) {
                val status = if (cache.get(id) == null) "delete" else "conflict"
                cache.record(Operation("legacy:$id", status, cache.nextVersion(), id.toString()))
            }
            cache.record(Operation("legacyDeletes", "marker", 0))
        }
    }

    suspend fun retire() {
        withContext(io) { file.delete() }
    }
}
