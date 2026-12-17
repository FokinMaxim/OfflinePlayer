package com.example.offlineplayer.data.db

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * База данных приложения. Создаётся один раз на процесс — в
 * [com.example.offlineplayer.di.AppGraph], с applicationContext.
 *
 * `exportSchema = true` с первой версии: схема версии N нужна, чтобы написать и проверить
 * миграцию N → N+1, а по уже установленной базе её задним числом не восстановить.
 * Файлы схем лежат в `app/schemas` и хранятся в Git.
 */
@Database(entities = [MediaEntity::class, com.example.offlineplayer.media.Operation::class], version = 2, exportSchema = true)
abstract class MediaDatabase : RoomDatabase() {
    abstract fun mediaDao(): MediaDao
    companion object {
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE media ADD COLUMN localVersion INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE media ADD COLUMN generation INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE media ADD COLUMN positionVersion INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""
                    CREATE TABLE operations (
                        token TEXT NOT NULL PRIMARY KEY, status TEXT NOT NULL,
                        version INTEGER NOT NULL, uid TEXT NOT NULL, generation INTEGER NOT NULL,
                        deadline INTEGER NOT NULL, payload TEXT)
                """)
                db.execSQL("CREATE INDEX index_operations_status_version ON operations(status,version)")
                db.execSQL("CREATE INDEX index_operations_uid ON operations(uid)")
                // Номера старых карточек и монотонный счётчик образуют один диапазон.
                db.execSQL("UPDATE media SET localVersion = rowid")
                db.execSQL("INSERT INTO operations SELECT 'sequence','counter',COALESCE(MAX(localVersion),0),'',0,0,NULL FROM media")
                db.execSQL("INSERT INTO operations VALUES ('v1','marker',0,'',0,0,NULL)")
            }
        }
    }
}
