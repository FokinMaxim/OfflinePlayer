package com.example.offlineplayer.data.db

import android.database.sqlite.SQLiteException
import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Кэш медиатеки на Room.
 *
 * Ни замка на каждую операцию, ни отдельного диспетчера здесь нет — в отличие от прежнего кэша
 * над файлом: suspend-методы Room main-safe сами, а очерёдность записей обеспечивает SQLite.
 * [Mutex] остался ровно для одного — разового переноса старого JSON-файла.
 *
 * Отказ базы Room сообщает непроверяемым [SQLiteException]; наружу он уходит как [IOException] —
 * так же, как раньше отказ диска. Иначе сбой базы не поймали бы ни экраны, ни фоновая
 * синхронизация, которые ловят именно [IOException], и приложение бы падало.
 *
 * Компонент:
 * - Вход: вызовы [MediaCache].
 * - Выход: записи медиатеки; [Flow] с новой выдачей после каждого изменения таблицы;
 *   [IOException], если база недоступна.
 * - Конфигурация: нет.
 * - Зависимости: [dao], [legacyJsonFile] — файл медиатеки прошлых версий, [io].
 */
class RoomMediaCache(
    private val dao: MediaDao,
    private val legacyJsonFile: File,
    private val io: CoroutineDispatcher
) : MediaCache {

    private val log = LoggerFactory.getLogger(RoomMediaCache::class.java)

    private val importMutex = Mutex()

    // Трогается только под [importMutex].
    private var imported = false

    override fun observeAll(): Flow<List<SavedMedia>> = dao.observeAll()
        .onStart { ensureImported() }
        .map { it.toModels() }
        .catch { e -> throw e.asIoException() }

    override suspend fun loadAll(): List<SavedMedia> = inDatabase {
        ensureImported()
        dao.getAll().toModels()
    }

    override suspend fun get(id: UUID): SavedMedia? = inDatabase {
        ensureImported()
        dao.getById(id.toString())?.toSavedMediaOrNull()
    }

    override suspend fun saveAll(items: List<SavedMedia>) = inDatabase {
        ensureImported()
        dao.replaceAll(items.map { it.toEntity() })
    }

    override suspend fun put(media: SavedMedia) = inDatabase {
        ensureImported()
        dao.upsert(media.toEntity())
    }

    override suspend fun delete(id: UUID): Boolean = inDatabase {
        ensureImported()
        dao.deleteById(id.toString()) > 0
    }

    /**
     * Переносим старый файл один раз и только в пустую базу — иначе он затрёт свежие правки.
     *
     * Отметку ставим после успеха: сорвавшийся или отменённый перенос должен повториться,
     * иначе пользователь увидит пустую медиатеку, а первая же запись сделает базу непустой —
     * и файл не переедет уже никогда.
     */
    private suspend fun ensureImported() = importMutex.withLock {
        if (imported) return@withLock
        if (dao.count() == 0) {
            importJsonLibrary(legacyJsonFile, dao, io)
        }
        imported = true
    }

    private suspend fun <T> inDatabase(block: suspend () -> T): T = try {
        block()
    } catch (e: SQLiteException) {
        throw IOException("База данных недоступна", e)
    }

    private fun Throwable.asIoException(): Throwable =
        if (this is SQLiteException) IOException("База данных недоступна", this) else this

    private fun List<MediaEntity>.toModels(): List<SavedMedia> {
        val models = mapNotNull { it.toSavedMediaOrNull() }
        if (models.size != size) {
            log.warn("{} rows of the library are broken and were skipped", size - models.size)
        }
        return models
    }
}
