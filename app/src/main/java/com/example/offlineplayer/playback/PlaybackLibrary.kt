package com.example.offlineplayer.playback

import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.download.DownloadFiles
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.UUID

data class PlaybackSource(val media: SavedMedia, val file: File)

/**
 * Компонент:
 * - Вход: ID записи для открытия или позиция воспроизводимого файла.
 * - Выход: проверенный [PlaybackSource], ошибка чтения или запись прогресса.
 * - Конфигурация: каталог скачанных файлов задаёт [files].
 * - Зависимости: [repository], [files], область приложения [scope].
 */
class PlaybackLibrary(
    private val repository: MediaRepository,
    private val files: DownloadFiles,
    private val scope: CoroutineScope
) {
    suspend fun open(id: UUID): PlaybackSource = withContext(Dispatchers.IO) {
        val media = repository.getMedia(id) ?: throw IOException("Запись удалена из медиатеки")
        val name = media.localFileName
        if (media.downloadStatus != DownloadStatus.Completed) throw IOException("Файл ещё не скачан")
        if (name == null) throw IOException("Скачанный файл недоступен")
        val file = files.resolve(name)
        if (!file.isFile || !file.canRead() || file.length() == 0L) throw IOException("Скачанный файл недоступен")
        PlaybackSource(media, file)
    }

    fun save(id: UUID, fileName: String, seconds: Int, duration: Int?) {
        scope.launch(CoroutineName("save-playback-position")) {
            try {
                repository.checkpoint(id, fileName, seconds, duration)
            } catch (e: IOException) {
                LoggerFactory.getLogger(PlaybackLibrary::class.java).warn("Не удалось сохранить позицию", e)
            }
        }
    }
}
