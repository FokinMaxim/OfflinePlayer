package com.example.offlineplayer.data

import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.flow.Flow
import java.io.IOException
import java.util.UUID

/**
 * Слой данных медиатеки: единственное, что видят ViewModel. Где лежат данные (файл, сервер)
 * и на каком потоке с ними работают, знает только реализация.
 *
 * Правки видны после локальной транзакции даже без сети. Синхронизация применяет ответ
 * сервера к отправленным версиям, сохраняя последующие изменения и локальные файлы.
 *
 * Вход — [submit] из обработчика UI или suspend-вызов. Выход — квитанция и [Flow].
 */
interface MediaRepository {
    val syncState: kotlinx.coroutines.flow.StateFlow<SyncState>
    val work: kotlinx.coroutines.flow.StateFlow<List<com.example.offlineplayer.media.Operation>>
    /** Синхронный приём. При перегрузке квитанция сразу содержит [Busy].
     * Для [Intent.Refresh] ждём соответствующий сетевой цикл, для правок — только запись в Room. */
    fun submit(intent: Intent): kotlinx.coroutines.Deferred<Unit>
    suspend fun begin(attempt: Attempt): SavedMedia?
    suspend fun finish(attempt: Attempt, status: DownloadStatus, file: String?)
    /** Проверяет конкретное задание и ссылки живых карточек и открытых предложений Undo. */
    suspend fun canRemove(task: com.example.offlineplayer.media.Operation): Boolean
    suspend fun cleaned(task: com.example.offlineplayer.media.Operation)
    suspend fun open(session: Session): SavedMedia
    suspend fun checkpoint(event: Checkpoint)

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

    /**
     * Записать то, что знает только этот телефон: статус загрузки и имя скачанного файла.
     *
     * В отличие от [save] не меняет время правки и ничего не отправляет на сервер: этих полей
     * нет в сетевом контракте, а загрузка меняет статус по несколько раз и дёргала бы
     * синхронизацию впустую. Записи с таким id нет — вызов ничего не делает.
     */
    @Throws(IOException::class)
    suspend fun updateDownload(id: UUID, status: DownloadStatus, localFileName: String?)

    /** Сохранить позицию текущего файла без запуска сетевой синхронизации. */
    suspend fun checkpoint(id: UUID, fileName: String, seconds: Int, duration: Int?)

    /** Скрыть запись по id. Удаление на сервере разрешено после истечения срока Undo. */
    @Throws(IOException::class)
    suspend fun delete(id: UUID)

    /** Синхронизироваться с сервером сейчас и дождаться результата. Ошибка сети — [IOException]. */
    @Throws(IOException::class)
    suspend fun refreshFromBackend()
}
