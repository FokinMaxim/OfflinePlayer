package com.example.offlineplayer.network

import com.example.offlineplayer.media.SavedMedia
import java.io.IOException
import java.util.UUID

/**
 * Сервер синхронизации медиатеки. Сами файлы живут только на телефоне; на сервер уходят
 * метаданные (название, ссылка, позиция, метки), чтобы библиотека была видна на других устройствах.
 *
 * Все функции — suspend и main-safe. Сетевая ошибка приходит как [IOException].
 */
interface MediaApi {
    /** Список, который хранится на сервере. */
    @Throws(IOException::class)
    suspend fun fetchLibrary(): List<SavedMedia>

    /** Отправить новую или изменённую запись. */
    @Throws(IOException::class)
    suspend fun upload(media: SavedMedia)

    /** Удалить запись на сервере. */
    @Throws(IOException::class)
    suspend fun delete(id: UUID)
}
