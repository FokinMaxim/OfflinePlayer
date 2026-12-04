package com.example.offlineplayer.download

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Каталог скачанных роликов.
 *
 * Имя файла начинается с id записи: расширение заранее неизвестно (его выбирает yt-dlp по
 * формату), а искать потом надо по id. Поэтому имя файла нигде не придумывается вручную —
 * его сообщает [nameOf] после загрузки.
 *
 * Компонент:
 * - Вход: suspend-вызовы [outputTemplate], [nameOf], [delete] и синхронный [resolve].
 * - Выход: пути и имена файлов; [IOException], если каталог не создаётся.
 * - Конфигурация: нет (каталог задаётся при сборке графа).
 * - Зависимости: [directory], [io] — диспетчер для работы с диском.
 */
class DownloadFiles(
    private val directory: File,
    private val io: CoroutineDispatcher
) {

    /** Шаблон `-o` для yt-dlp: расширение он подставит сам. Заодно создаёт каталог. */
    suspend fun outputTemplate(id: UUID): String = withContext(io) {
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Не удалось создать каталог загрузок: $directory")
        }
        File(directory, "$id.%(ext)s").absolutePath
    }

    /**
     * Имя скачанного файла записи или null, если готового файла ещё нет.
     *
     * Рядом с результатом yt-dlp оставляет куски (`<id>.mp4.part`), отдельные дорожки
     * (`<id>.f137.mp4`) и временные файлы склейки (`<id>.temp.mp4`) — их легко принять за
     * результат и сохранить в карточку беззвучное видео. Поэтому результат опознаётся строго:
     * ровно одно расширение после id и больше ни одной точки.
     */
    suspend fun nameOf(id: UUID): String? = withContext(io) {
        filesOf(id).map { it.name }.firstOrNull { name ->
            val extension = name.removePrefix("$id.")
            extension.isNotEmpty() && '.' !in extension
        }
    }

    /**
     * Удаляет и готовый файл записи, и остатки незавершённой загрузки. Пробует все файлы,
     * а не до первой осечки: иначе один занятый файл оставил бы остальные на диске навсегда.
     */
    suspend fun delete(id: UUID) {
        withContext(io) {
            val leftovers = filesOf(id).filterNot { it.delete() }.map { it.name }
            if (leftovers.isNotEmpty()) {
                throw IOException("Не удалось удалить: ${leftovers.joinToString()}")
            }
        }
    }

    /**
     * Полный путь к файлу по имени из [com.example.offlineplayer.media.SavedMedia.localFileName].
     *
     * Имя приходит из карточки, то есть в конечном счёте из файла медиатеки, который можно
     * подменить. Поэтому результат обязан лежать именно в каталоге загрузок: иначе «имя»
     * вида `../../databases/x` увело бы нас в чужие файлы.
     */
    fun resolve(name: String): File {
        val file = File(directory, name)
        if (file.canonicalFile.parentFile != directory.canonicalFile) {
            throw IOException("Имя файла ведёт за пределы каталога загрузок: $name")
        }
        return file
    }

    // Имя всегда начинается с id, но "<id>." отсекает чужой файл, который начинается так же.
    private fun filesOf(id: UUID): List<File> =
        directory.listFiles().orEmpty().filter { it.name.startsWith("$id.") }
}
