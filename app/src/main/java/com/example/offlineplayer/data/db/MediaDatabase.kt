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
@Database(entities = [MediaEntity::class], version = 1, exportSchema = true)
abstract class MediaDatabase : RoomDatabase() {
    abstract fun mediaDao(): MediaDao
}
