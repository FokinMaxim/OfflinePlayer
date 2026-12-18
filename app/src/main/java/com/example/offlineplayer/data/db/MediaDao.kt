package com.example.offlineplayer.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * Доступ к таблице медиатеки.
 *
 * Все разовые операции — suspend: Room сам уводит их с главного потока. Наблюдение — [Flow]:
 * Room переотдаёт список сам после каждого изменения таблицы, поэтому держать копию списка
 * в памяти больше не нужно.
 *
 * Порядок не задаём: список сортирует
 * [com.example.offlineplayer.state.LibraryActionExecutor] по времени скачивания.
 */
@Dao
interface MediaDao {
    @Query("SELECT * FROM operations WHERE token=:token")
    suspend fun operation(token: String): com.example.offlineplayer.media.Operation?

    @Query("SELECT * FROM operations WHERE status NOT IN ('done','counter','marker') ORDER BY version")
    suspend fun pending(): List<com.example.offlineplayer.media.Operation>

    @Upsert
    suspend fun record(op: com.example.offlineplayer.media.Operation)

    @Query("DELETE FROM operations WHERE token=:token")
    suspend fun forget(token: String)


    @Query("SELECT * FROM media WHERE uid NOT IN (SELECT uid FROM operations WHERE status = 'offer')")
    fun observeAll(): Flow<List<MediaEntity>>

    @Query("SELECT * FROM media")
    suspend fun getAll(): List<MediaEntity>

    @Query("SELECT * FROM media WHERE uid = :uid")
    suspend fun getById(uid: String): MediaEntity?

    @Query("SELECT * FROM media WHERE uid = :uid AND NOT EXISTS (SELECT 1 FROM operations WHERE uid = :uid AND status = 'offer')")
    suspend fun visibleById(uid: String): MediaEntity?

    @Query("SELECT COUNT(*) FROM media")
    suspend fun count(): Int

    /** [Upsert], а не `OnConflictStrategy.REPLACE`: REPLACE удаляет строку и вставляет новую. */
    @Upsert
    suspend fun upsert(entity: MediaEntity)

    @Upsert
    suspend fun upsertAll(entities: List<MediaEntity>)

    /** Возвращает число удалённых строк: по нему видно, было ли что удалять. */
    @Query("DELETE FROM media WHERE uid = :uid")
    suspend fun deleteById(uid: String): Int

    @Query("DELETE FROM media")
    suspend fun clear()

    /** Полная замена содержимого: ответ сервера считается истиной целиком. */
    @Transaction
    suspend fun replaceAll(entities: List<MediaEntity>) {
        clear()
        upsertAll(entities)
    }
}
