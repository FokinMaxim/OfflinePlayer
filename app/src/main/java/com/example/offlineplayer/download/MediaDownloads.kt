package com.example.offlineplayer.download

import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.UUID

/** Что качается прямо сейчас. Нужно уведомлению, чтобы не ходить за названием в медиатеку. */
data class ActiveDownload(val id: UUID, val title: String, val percent: Int)

/**
 * Очередь загрузок: строго по одной за раз.
 *
 * Очередь — [MutableStateFlow] со списком заявок, а не Channel: из канала элемент не вынуть,
 * а пауза — это именно удаление из очереди. Заявка ([Request]) сравнивается по ссылке, потому что
 * «поставил на паузу и сразу нажал снова» — это новая заявка на ту же запись, и завершение старой
 * не должно её снять.
 *
 * Пауза — отмена корутины загрузки, а не отдельная команда загрузчику: пока процесс yt-dlp ещё
 * не запущен (идёт распаковка Python, чтение карточки), останавливать было бы нечего, и нажатие
 * пропало бы впустую, а ролик докачался бы вопреки пользователю.
 *
 * Рабочий цикл живёт в [scope] уровня приложения: загрузка переживает закрытие экрана, с которого
 * её запустили. Методы зовут с главного потока, там же работает цикл, поэтому [running] меняется
 * без гонок.
 *
 * Статус пишется в репозиторий и потому переживает перезапуск; проценты живут только в [progress] —
 * их сотни на одну загрузку, на диск такое писать нельзя. Поэтому при старте все записи в статусе
 * [DownloadStatus.Downloading] переводятся в [DownloadStatus.Queued]: процесс yt-dlp не пережил
 * смерть приложения. Сами они не возобновляются — нажмёт пользователь.
 *
 * Компонент:
 * - Вход: [toggle], [enqueue], [stop], [removeFile].
 * - Выход: [progress], [active]; статусы и имена файлов — через [repository].
 * - Конфигурация: нет.
 * - Зависимости: [repository], [downloader], [files], [scope], [onWork].
 */
class MediaDownloads(
    private val repository: MediaRepository,
    private val downloader: VideoDownloader,
    private val files: DownloadFiles,
    private val scope: CoroutineScope,
    /**
     * Появилась работа: наверху это запуск foreground service, чтобы нас не усыпили.
     * Отпускает себя сервис сам, по [busy] — иначе остановка снаружи может прийти раньше,
     * чем он успеет показать уведомление, и система убьёт приложение за это.
     */
    private val onWork: () -> Unit
) {

    private val log = LoggerFactory.getLogger(MediaDownloads::class.java)

    /** Заявка на загрузку. Сравнивается по ссылке — см. KDoc класса. */
    private class Request(val id: UUID)

    /** Корутина текущей загрузки: по ней её и останавливают. */
    private class Running(val id: UUID, val job: Job)

    private val queue = MutableStateFlow<List<Request>>(emptyList())

    private val _progress = MutableStateFlow<Map<UUID, Int>>(emptyMap())

    /** Проценты по id — только для той записи, что качается сейчас. */
    val progress: StateFlow<Map<UUID, Int>> = _progress.asStateFlow()

    private val _active = MutableStateFlow<ActiveDownload?>(null)
    val active: StateFlow<ActiveDownload?> = _active.asStateFlow()

    private val running = MutableStateFlow<Running?>(null)
    private var toolsUpdated = false

    /**
     * Есть ли работа. Загрузка, которую уже отменили, ещё числится здесь, пока разматывается:
     * ей нужно дописать статус и отпустить файлы, и делать это без защиты сервиса не стоит.
     */
    val busy: StateFlow<Boolean> = combine(queue, running) { requests, current ->
        requests.isNotEmpty() || current != null
    }.stateIn(scope, SharingStarted.Eagerly, false)

    init {
        scope.launch(CoroutineName("download-queue")) { work() }
        scope.launch(CoroutineName("download-service")) { askForServiceWhenBusy() }
    }

    /** Одно нажатие кнопки статуса в списке. Что делать — решает текущий статус записи. */
    fun toggle(media: SavedMedia) {
        // Запись уже в работе — нажатие значит «останови», даже если новый статус до списка
        // ещё не доехал: между началом загрузки и записью статуса есть зазор.
        if (running.value?.id == media.id) {
            stop(media.id)
            return
        }
        when (media.downloadStatus) {
            DownloadStatus.Downloading -> stop(media.id)
            DownloadStatus.Queued -> enqueue(media)
            DownloadStatus.Failed -> enqueue(media)
            DownloadStatus.Completed -> log.info("{} is already downloaded", media.id)
        }
    }

    /** Поставить запись в очередь. Пока та же запись в очереди, повторный вызов ничего не меняет. */
    fun enqueue(media: SavedMedia) {
        queue.update { requests ->
            if (requests.any { it.id == media.id }) requests else requests + Request(media.id)
        }
    }

    /** Остановить загрузку и убрать запись из очереди. Недокачанное остаётся для докачки. */
    fun stop(id: UUID) {
        queue.update { requests -> requests.filterNot { it.id == id } }
        running.value?.takeIf { it.id == id }?.job?.cancel()
    }

    /** Остановить всё разом: у сервиса кончилось выделенное системой время. */
    fun stopAll() {
        queue.value = emptyList()
        running.value?.job?.cancel()
    }

    /** Удалить скачанный файл записи: её саму удаляют из медиатеки. */
    suspend fun removeFile(id: UUID) {
        stop(id)
        // Пока yt-dlp не отпустил файлы, удалять нечего: он допишет их следом за нами.
        running.value?.takeIf { it.id == id }?.job?.join()
        try {
            files.delete(id)
        } catch (e: IOException) {
            // shortcut: файл остаётся на диске, если удалить не вышло или карточку удалили
            // на другом устройстве. Подмести всё лишнее — когда появится экран скачанного.
            log.warn("cannot delete the file of {}", id, e)
        }
    }

    /** Просим сервис при появлении работы. Отпускает он себя сам, когда [busy] станет false. */
    private suspend fun askForServiceWhenBusy() {
        // StateFlow сам не повторяет одно и то же значение, поэтому каждый true — это переход.
        busy.filter { it }.collect { onWork() }
    }

    private suspend fun work() {
        restoreInterrupted()
        while (true) {
            val request = queue.mapNotNull { it.firstOrNull() }.first()
            // LAZY: корутина не начнётся, пока её нельзя будет остановить через [running].
            val job = scope.launch(
                context = CoroutineName("download-${request.id}"),
                start = CoroutineStart.LAZY
            ) { runDownload(request.id) }
            running.value = Running(request.id, job)
            job.join()
            running.value = null
            // Снимаем только свою заявку: пока качали, пользователь мог поставить новую.
            queue.update { requests -> requests.filterNot { it === request } }
            _progress.update { it - request.id }
            _active.value = null
        }
    }

    private suspend fun runDownload(id: UUID) {
        val media = readMedia(id) ?: return                     // карточку успели удалить
        _active.value = ActiveDownload(id, media.title, 0)
        try {
            // Статус ставим до обновления инструмента: оно ходит в сеть и длится, а пользователь
            // всё это время должен видеть «качается» и иметь возможность нажать паузу.
            setStatus(id, DownloadStatus.Downloading, media.localFileName)
            updateToolsOnce()
            downloadOne(media)
        } catch (e: CancellationException) {
            // Пауза: корутина уже отменена, поэтому статус пишем вне отмены, иначе он не дойдёт.
            log.info("download of {} stopped", id)
            withContext(NonCancellable) { setStatus(id, DownloadStatus.Queued, media.localFileName) }
            throw e
        } catch (e: DownloadCanceledException) {
            log.info("download of {} was canceled by the tool", id)
            setStatus(id, DownloadStatus.Queued, media.localFileName)
        } catch (e: IOException) {
            log.warn("download of {} failed", id, e)
            setStatus(id, DownloadStatus.Failed, media.localFileName)
        } catch (e: Exception) {
            // Загрузчик запускает чужой процесс и может бросить что угодно. Падать должна
            // загрузка, а не очередь: иначе рабочий цикл умрёт молча, а приложение — с грохотом.
            log.error("download of {} crashed", id, e)
            withContext(NonCancellable) { setStatus(id, DownloadStatus.Failed, media.localFileName) }
        }
    }

    private suspend fun downloadOne(media: SavedMedia) {
        val fileName = downloader.download(
            id = media.id,
            url = media.url.toString(),
            audioOnly = media.isOnlyAudio,
            onProgress = { percent -> publishProgress(media.id, media.title, percent) }
        )
        log.info("downloaded {} as {}", media.id, fileName)
        setStatus(media.id, DownloadStatus.Completed, fileName)
    }

    /** Карточка нужна до начала работы: из неё берутся ссылка, название и имя старого файла. */
    private suspend fun readMedia(id: UUID): SavedMedia? = try {
        repository.getMedia(id)
    } catch (e: IOException) {
        log.warn("cannot read {} before downloading", id, e)
        null
    }

    /**
     * Обновить yt-dlp перед первой загрузкой: YouTube ломает старые версии за недели, а менять
     * инструмент под уже работающим процессом нельзя. Делается один раз за запуск приложения —
     * отметка ставится до вызова, чтобы не дёргать сеть снова после неудачи. Отмена — не неудача:
     * обновление просто не состоялось, и следующая загрузка попробует снова.
     */
    private suspend fun updateToolsOnce() {
        if (toolsUpdated) return
        toolsUpdated = true
        try {
            downloader.updateTools()
        } catch (e: CancellationException) {
            toolsUpdated = false
            throw e
        } catch (e: Exception) {
            // Не беда: качаем встроенной версией, пока она справляется.
            log.warn("cannot update the downloader", e)
        }
    }

    /** Зовётся с потока загрузчика, поэтому меняет только потокобезопасные [MutableStateFlow]. */
    private fun publishProgress(id: UUID, title: String, percent: Int) {
        _progress.update { it + (id to percent) }
        // Запоздавший отчёт уже завершённой загрузки не должен воскрешать её в уведомлении.
        _active.update { current -> if (current?.id == id) ActiveDownload(id, title, percent) else current }
    }

    /** Статус должен пережить перезапуск, поэтому идёт в репозиторий; отказ диска — только в лог. */
    private suspend fun setStatus(id: UUID, status: DownloadStatus, fileName: String?) {
        try {
            repository.updateDownload(id, status, fileName)
        } catch (e: IOException) {
            log.warn("cannot store status {} of {}", status, id, e)
        }
    }

    private suspend fun restoreInterrupted() {
        try {
            repository.observeLibrary().first()
                .filter { it.downloadStatus == DownloadStatus.Downloading }
                .forEach { media ->
                    log.info("download of {} did not survive the restart", media.id)
                    setStatus(media.id, DownloadStatus.Queued, media.localFileName)
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Что бы ни случилось с кэшем, очередь должна начать работать.
            log.warn("cannot read the library at start", e)
        }
    }
}
