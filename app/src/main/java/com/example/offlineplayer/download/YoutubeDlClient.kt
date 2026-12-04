package com.example.offlineplayer.download

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.UUID

/** Сколько символов сообщения yt-dlp показываем: дальше идёт его внутренний вывод. */
private const val MAX_REASON_LENGTH = 200

/**
 * По этим словам yt-dlp сообщает, что ролика нет. Всё остальное — наша беда, а не ссылки:
 * нет сети, не распаковался Python, сломалось обновление. Пользователю нельзя говорить
 * «ссылка неверная», когда он просто в метро.
 */
private val NOT_FOUND_MARKERS = listOf(
    "Unsupported URL",
    "is not a valid URL",
    "Video unavailable",
    "This video is unavailable",
    "Private video",
    "Incomplete YouTube ID",
    "does not exist"
)

/** Настройки, а не зависимости: форматы меняются без правки кода клиента. */
class DownloadConfig(
    /** Что скачивать для видео: лучшая картинка до 1080p плюс звук, их склеит FFmpeg. */
    val videoFormat: String,
    /** Что скачивать для подкастов и музыки: только звуковая дорожка, склейка не нужна. */
    val audioFormat: String
)

/**
 * Единственный, кто знает про библиотеку youtubedl-android (внутри неё Python и yt-dlp).
 *
 * Все вызовы библиотеки блокирующие и порождают отдельный процесс, поэтому каждый уходит
 * на [io] через `runInterruptible`: отмена корутины прерывает поток, библиотека убивает процесс
 * и отпускает поток, а мы для надёжности добиваем процесс по id. Распаковка Python занимает
 * секунды и делается при первом обращении ([ensureInitialized]), а не при старте приложения,
 * чтобы не задерживать первый экран.
 *
 * Компонент:
 * - Вход: вызовы [VideoDownloader].
 * - Выход: имя скачанного файла, [RemoteVideoInfo]; ошибки из DownloadExceptions.kt.
 * - Конфигурация: [DownloadConfig].
 * - Зависимости: [context] (библиотеке нужен каталог приложения), [files], [io].
 */
class YoutubeDlClient(
    private val context: Context,
    private val files: DownloadFiles,
    private val config: DownloadConfig,
    private val io: CoroutineDispatcher
) : VideoDownloader {

    private val log = LoggerFactory.getLogger(YoutubeDlClient::class.java)
    private val initMutex = Mutex()

    // Читается без замка в быстрой проверке, поэтому @Volatile: иначе другой поток
    // мог бы увидеть true раньше, чем результат самой распаковки.
    @Volatile
    private var initialized = false

    override suspend fun fetchInfo(url: String): RemoteVideoInfo {
        requireLooksLikeUrl(url)
        ensureInitialized()
        val request = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")                    // ссылка на ролик внутри плейлиста
            addOption("--ignore-config")                  // чужой yt-dlp.conf нам не указ
        }
        // Проверка ссылки запускается на каждый ввод, поэтому отменённая обязана отпустить поток.
        val info = runInterruptible(io) {
            try {
                YoutubeDL.getInstance().getInfo(request)
            } catch (e: YoutubeDLException) {
                throw e.asDownloadError()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                // Без этого любая внутренняя ошибка библиотеки убивала бы подписку на поле
                // ввода, а с ней и приложение — прямо во время набора ссылки.
                log.warn("yt-dlp failed to read the link", e)
                throw DownloadFailedException(e.readableReason())
            }
        }
        val title = info.title?.takeIf { it.isNotBlank() }
            ?: throw VideoNotFoundException("Ролик без названия")
        return RemoteVideoInfo(title = title, durationSeconds = info.duration.takeIf { it > 0 })
    }

    override suspend fun download(
        id: UUID,
        url: String,
        audioOnly: Boolean,
        onProgress: (Int) -> Unit
    ): String {
        requireLooksLikeUrl(url)
        ensureInitialized()
        val request = YoutubeDLRequest(url).apply {
            addOption("-f", if (audioOnly) config.audioFormat else config.videoFormat)
            addOption("-o", files.outputTemplate(id))
            addOption("--continue")                      // докачка после паузы, а не с нуля
            addOption("--no-playlist")                   // ссылка на ролик внутри плейлиста
            addOption("--ignore-config")                 // чужой yt-dlp.conf нам не указ
        }
        try {
            runInterruptible(io) {
                YoutubeDL.getInstance().execute(request, id.toString()) { percent, _, _ ->
                    onProgress(percent.toInt().coerceIn(0, 100))
                }
            }
        } catch (e: CancellationException) {
            // На прерывании потока библиотека убивает процесс сама, поэтому здесь это обычно
            // холостой вызов. Он нужен на случай, если процесс успел отвязаться от неё:
            // осиротевший yt-dlp продолжил бы качать и переписал бы файл после нас.
            stopProcess(id)
            throw e
        } catch (e: InterruptedException) {
            // Прерывание не от отмены корутины (иначе runInterruptible сделал бы из него
            // CancellationException) — скажем, кто-то прервал поток диспетчера.
            stopProcess(id)
            throw DownloadCanceledException()
        } catch (e: YoutubeDL.CanceledException) {
            throw DownloadCanceledException()
        } catch (e: YoutubeDLException) {
            throw DownloadFailedException(e.readableReason())
        } catch (e: RuntimeException) {
            // Библиотека запускает чужой процесс и читает его вывод: оттуда прилетает что угодно.
            log.warn("yt-dlp failed on {}", id, e)
            throw DownloadFailedException(e.readableReason())
        }
        return files.nameOf(id) ?: throw DownloadFailedException("Файл не появился в каталоге загрузок")
    }

    override suspend fun updateTools() {
        ensureInitialized()
        withContext(io) {
            try {
                // Стабильный канал, а не ночной: обновление скачивает и запускает у нас чужой
                // Python-код, и ночные сборки никто не проверял. Стабильные выходят достаточно
                // часто, чтобы поспевать за изменениями YouTube.
                val status = YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
                log.info("yt-dlp update: {}", status)
            } catch (e: YoutubeDLException) {
                throw DownloadFailedException(e.readableReason())
            } catch (e: RuntimeException) {
                throw DownloadFailedException(e.readableReason())
            }
        }
    }

    /**
     * Ссылка уходит отдельным аргументом, не через оболочку, поэтому превратить её в команду
     * нельзя. А вот в опцию — можно, если она начинается с дефиса: аргументы yt-dlp разбирает
     * сам. Сюда такое прийти не должно (строку до нас разобрали как URI), но проверка стоит
     * копейки, а цена ошибки — чужая опция в чужом процессе.
     */
    private fun requireLooksLikeUrl(url: String) {
        require(!url.startsWith("-")) { "ссылка не может начинаться с дефиса" }
    }

    private fun stopProcess(id: UUID) {
        val stopped = YoutubeDL.getInstance().destroyProcessById(id.toString())
        log.info("stop {}: process killed = {}", id, stopped)
    }

    /**
     * Распаковка Python и yt-dlp. Делается один раз; параллельные вызовы ждут первого.
     *
     * В отличие от остальных вызовов — неотменяемая: проверка ссылки отменяется на каждый
     * введённый символ, а прерванная посреди распаковка оставила бы половину дерева файлов,
     * которую следующий запуск принял бы за готовую.
     */
    private suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            withContext(NonCancellable + io) {
                try {
                    YoutubeDL.getInstance().init(context)
                    FFmpeg.getInstance().init(context)
                } catch (e: YoutubeDLException) {
                    throw DownloadFailedException("Не удалось подготовить загрузчик: ${e.readableReason()}")
                } catch (e: RuntimeException) {
                    throw DownloadFailedException("Не удалось подготовить загрузчик: ${e.readableReason()}")
                }
            }
            initialized = true
        }
    }
}

/** Ошибка самой ссылки или ошибка инструмента — пользователю это разные сообщения. */
private fun YoutubeDLException.asDownloadError(): IOException {
    val text = message.orEmpty()
    return if (NOT_FOUND_MARKERS.any { it in text }) {
        VideoNotFoundException(readableReason())
    } else {
        DownloadFailedException(readableReason())
    }
}

/**
 * yt-dlp кладёт в сообщение весь свой вывод, а пользователю нужна одна строка:
 * берём последнюю строку с ERROR, иначе первую непустую.
 */
private fun Throwable.readableReason(): String {
    val lines = message.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
    val line = lines.lastOrNull { it.startsWith("ERROR:") } ?: lines.firstOrNull()
    return line?.removePrefix("ERROR:")?.trim()?.take(MAX_REASON_LENGTH) ?: "неизвестная ошибка"
}
