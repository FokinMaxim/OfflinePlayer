package com.example.offlineplayer.data

import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.flow.Flow
import java.io.IOException
import java.util.UUID

/**
 * Слой данных медиатеки: единственное, что видят ViewModel. Где лежат данные (файл, сервер)
 * и на каком потоке с ними работают, знает только реализация.
 *
 * Правки делаются на телефоне и сразу видны, даже без сети. Сервер согласует версии разных
 * устройств: после синхронизации список на телефоне заменяется тем, что вернул сервер.
 *
 * Всё, что наблюдают, — [Flow]; всё, что запрашивают один раз или делают, — suspend.
 */
interface MediaRepository {
    /** Текущий список и каждая новая его версия после любого изменения. Порядок не гарантирован. */
    fun observeLibrary(): Flow<List<SavedMedia>>

    /**
     * Ошибки синхронизации, запущенной самим репозиторием после [save] и [delete].
     * Каждая ошибка доставляется один раз.
     */
    val syncErrors: Flow<IOException>

    /** Одна запись по id; null, если такой нет. */
    @Throws(IOException::class)
    suspend fun getMedia(id: UUID): SavedMedia?

    /**
     * Создать или изменить запись (по id). Возвращается, как только запись сохранена на телефоне;
     * отправка на сервер идёт следом, её ошибки приходят в [syncErrors].
     * [IOException] — только если не удалось записать на диск.
     */
    @Throws(IOException::class)
    suspend fun save(media: SavedMedia)

    /** Удалить запись по id. Как и [save]: сначала телефон, сервер — следом. */
    @Throws(IOException::class)
    suspend fun delete(id: UUID)

    /** Синхронизироваться с сервером сейчас и дождаться результата. Ошибка сети — [IOException]. */
    @Throws(IOException::class)
    suspend fun refreshFromBackend()
}
