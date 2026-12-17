package com.example.offlineplayer.download

import com.example.offlineplayer.data.Attempt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Компонент. Вход — поколение и попытка. Выход — проверенный локальный файл.
 * Зависимости — каталог и IO. Докачка только в рамках поколения, публикация уникальна.
 */
class DownloadFiles(private val directory: File, private val io: CoroutineDispatcher) {
    private fun prefix(id: UUID, generation: Long) = "partial-$id-$generation."

    suspend fun outputTemplate(attempt: Attempt): String = withContext(io) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Не удалось создать каталог")
        resolve(prefix(attempt.id, attempt.generation) + "%(ext)s").absolutePath
    }

    suspend fun publish(attempt: Attempt): String = withContext(io) {
        val base = prefix(attempt.id, attempt.generation)
        val file = directory.listFiles().orEmpty().singleOrNull {
            it.name.startsWith(base) && it.name.removePrefix(base).matches(Regex("[a-zA-Z0-9]+")) &&
                it.isFile && it.canRead() && it.length() > 0
        } ?: throw IOException("Нет готового файла")
        val name = "${attempt.id}-${attempt.generation}-${attempt.token}.${file.extension}"
        val target = resolve(name)
        if (target.exists() || !file.renameTo(target)) throw IOException("Не удалось опубликовать файл")
        name
    }

    suspend fun readable(name: String) = withContext(io) {
        resolve(name).let { it.isFile && it.canRead() && it.length() > 0 }
    }

    suspend fun published(attempt: Attempt): String? = withContext(io) {
        val base = "${attempt.id}-${attempt.generation}-${attempt.token}."
        directory.listFiles().orEmpty().singleOrNull {
            it.name.startsWith(base) && it.isFile && it.length() > 0 && it.canRead()
        }?.name
    }

    suspend fun delete(name: String?, id: UUID, generation: Long, partials: Boolean) = withContext(io) {
        fun remove(file: File) {
            if (file.exists() && !file.delete()) throw IOException("Не удалось удалить ${file.name}")
        }
        if (name != null) remove(resolve(name))
        if (partials) directory.listFiles().orEmpty()
            .filter { it.name.startsWith(prefix(id, generation)) }.forEach(::remove)
    }

    fun resolve(name: String): File {
        val file = File(directory, name)
        if (name != file.name || file.canonicalFile.parentFile != directory.canonicalFile)
            throw IOException("Недопустимое имя файла")
        return file
    }
}
