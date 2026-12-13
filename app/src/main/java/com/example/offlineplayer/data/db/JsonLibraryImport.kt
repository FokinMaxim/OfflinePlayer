package com.example.offlineplayer.data.db

import com.example.offlineplayer.media.parseSavedMediaList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException

private val log = LoggerFactory.getLogger("JsonLibraryImport")

/**
 * Разовый перенос медиатеки из файла `saved_media.json` в базу: до этого модуля записи хранились
 * там, и обновление приложения не должно стереть то, что пользователь завёл сам.
 *
 * Зовётся только когда база пуста (см. [RoomMediaCache]). Файл убирается лишь после того, как
 * записи легли в базу: пока перенос не удался, он остаётся единственной копией медиатеки.
 * Поэтому ошибка чтения уходит наверх ([IOException]) — перенос повторится позже, а не
 * обернётся молчаливой потерей данных.
 *
 * Отсутствующий или битый файл — не ошибка: переносить нечего.
 */
suspend fun importJsonLibrary(file: File, dao: MediaDao, io: CoroutineDispatcher) {
    val text = withContext(io) { if (file.exists()) file.readText() else null } ?: return
    val array = runCatching { JSONArray(text) }.getOrNull()
    if (array == null) {
        // Файл оставляем: вдруг его ещё можно разобрать руками.
        log.error("import: {} is not valid JSON, the file is kept", file.name)
        return
    }
    val items = array.parseSavedMediaList()
    dao.upsertAll(items.map { it.toEntity() })
    log.info("import: {} records moved to the database", items.size)
    withContext(io) { retireFile(file) }
}

/**
 * Файл больше не нужен. Если удалить не вышло, опустошаем его: иначе пользователь, удаливший
 * всю медиатеку, при следующем запуске получил бы её обратно — база-то снова пуста.
 */
private fun retireFile(file: File) {
    if (file.delete()) return
    log.warn("import: cannot delete {}, emptying it instead", file.name)
    try {
        file.writeText("[]")
    } catch (e: IOException) {
        log.error("import: cannot empty {} either", file.name, e)
    }
}
