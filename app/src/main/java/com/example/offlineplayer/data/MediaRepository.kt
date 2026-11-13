package com.example.offlineplayer.data

import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.flow.Flow
import java.io.IOException
import java.util.UUID

/**
 * Слой данных медиатеки: единственное, что видят ViewModel. Где лежат данные (файл, сервер)
 * и на каком потоке с ними работают, знает только реализация.
 *
 * Источник правды — кэш на телефоне: файлы скачаны сюда, сервер лишь синхронизирует метаданные.
 * Поэтому команды сначала меняют кэш (подписчики видят изменение сразу), потом идут в сеть.
 *
 * Всё, что наблюдают, — [Flow]; всё, что запрашивают один раз или делают, — suspend.
 * Ошибки диска и сети приходят как [IOException]; к этому моменту кэш уже содержит всё,
 * что успело сохраниться.
 */
interface MediaRepository {
    /** Текущий список и каждая новая его версия после любого изменения. Порядок не гарантирован. */
    fun observeLibrary(): Flow<List<SavedMedia>>

    /** Одна запись по id; null, если такой нет. */
    @Throws(IOException::class)
    suspend fun getMedia(id: UUID): SavedMedia?

    /** Создать или изменить запись (по id). */
    @Throws(IOException::class)
    suspend fun save(media: SavedMedia)

    /** Удалить запись по id. */
    @Throws(IOException::class)
    suspend fun delete(id: UUID)

    /** Забрать список с сервера и добавить в кэш записи, которых на телефоне нет. */
    @Throws(IOException::class)
    suspend fun refreshFromBackend()
}
