package com.example.offlineplayer.data.db

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import com.example.offlineplayer.data.Preparation
import com.example.offlineplayer.media.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Компонент. Вход — чтения, команды и транзакции репозитория. Выход — снимки и Flow DAO.
 * Конфигурация — прежний файл. Зависимости — Room, область приложения и диспетчер файлов.
 */
class RoomMediaCache(
    private val database: MediaDatabase,
    legacyJsonFile: File,
    io: CoroutineDispatcher,
    scope: CoroutineScope
) : MediaCache {
    private val dao = database.mediaDao()
    private val ready = Preparation(scope) { importJsonLibrary(legacyJsonFile, database, io) }

    override fun observeAll() = dao.observeAll()
        .onStart { ready.await() }
        .map { rows -> rows.mapNotNull { it.toSavedMediaOrNull() } }
        .catch { if (it is SQLiteException) throw IOException(it) else throw it }

    override suspend fun loadAll() = access { dao.getAll().mapNotNull { it.toSavedMediaOrNull() } }
    override suspend fun get(id: UUID) = access { dao.getById(id.toString())?.toSavedMediaOrNull() }
    override suspend fun visible(id: UUID) = access { dao.visibleById(id.toString())?.toSavedMediaOrNull() }
    override suspend fun saveAll(items: List<SavedMedia>) = access { dao.replaceAll(items.map { it.toEntity() }) }
    override suspend fun put(media: SavedMedia) = access { dao.upsert(media.toEntity()) }
    override suspend fun delete(id: UUID) = access { dao.deleteById(id.toString()) > 0 }
    override suspend fun operation(token: String) = access { dao.operation(token) }
    override suspend fun pending() = access { dao.pending() }
    override suspend fun record(op: Operation) = access { dao.record(op) }
    override suspend fun forget(token: String) = access { dao.forget(token) }
    override suspend fun <T> transaction(block: suspend () -> T) = access { database.withTransaction(block) }

    private suspend fun <T> access(block: suspend () -> T): T = try {
        ready.await()
        block()
    } catch (e: SQLiteException) {
        throw IOException("База данных недоступна", e)
    }
}
