package com.example.offlineplayer.media

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/*
 * Ключи полей, которые описывают только этот телефон. Вынесены в константы, потому что их
 * знает ещё и StorageObjectMapper: он вырезает их из того, что уходит на сервер. Переименование
 * ключа в одном месте без другого тихо сломало бы сетевой контракт.
 */
const val KEY_DOWNLOAD_STATUS = "downloadStatus"
const val KEY_LOCAL_FILE_NAME = "localFileName"

/**
 * Сериализация [SavedMedia] в JSON.
 * Значения, совпадающие с дефолтом, не пишутся — симметрично тому,
 * как [parse] подставляет тот же дефолт при отсутствии ключа.
 * Формат плоский (progressSeconds и durationSeconds лежат рядом, не вложенным объектом),
 * поэтому файлы, записанные до введения [Position], читаются без изменений.
 */
val SavedMedia.json: JSONObject
    get() = JSONObject().apply {
        put("id", id.toString())
        put("url", url.toString())
        put("type", type.name)
        put("title", title)
        put("progressSeconds", position.progressSeconds)
        put("downloadedAtEpochMillis", downloadedAt.toEpochMilli())
        put("isFavorite", isFavorite)
        put("isWatched", isWatched)
        if (changedAt != downloadedAt) {
            put("changedAtEpochMillis", changedAt.toEpochMilli())
        }
        if (isOnlyAudio != (type != MediaType.Video)) {
            put("isOnlyAudio", isOnlyAudio)
        }
        if (downloadStatus != DownloadStatus.Queued) {
            put(KEY_DOWNLOAD_STATUS, downloadStatus.name)
        }
        if (tagColor != Color.White) {
            put("tagColor", tagColor.toArgb())
        }
        position.durationSeconds?.let { put("durationSeconds", it) }
        localFileName?.let { put(KEY_LOCAL_FILE_NAME, it) }
        sourceTitle?.let { put("sourceTitle", it) }
        watchByEpochMillis?.let { put("watchByEpochMillis", it) }
    }

/**
 * Разбор JSON в [SavedMedia]. Возвращает null вместо исключения, если данные
 * повреждены или неполны — файл могли обновить вручную или испортить между версиями.
 *
 * Поля, которые определяют саму запись и которые нельзя придумать заново без потери смысла
 * ([SavedMedia.id], [SavedMedia.url], [SavedMedia.downloadedAt]), обязательны: при их отсутствии
 * или невалидном значении запись отбрасывается, а не получает подставное значение.
 */
fun SavedMedia.Companion.parse(json: JSONObject): SavedMedia? = runCatching { // Желательно возвращать result с кодом ошибки
    val id = json.optString("id", "").toUuidOrNull() ?: return null
    val url = json.optString("url", "").toMediaUriOrNull() ?: return null
    val title = json.optString("title", "").takeIf { it.isNotBlank() } ?: return null
    val type = json.optString("type", "")
        .takeIf { it.isNotBlank() }
        ?.let { name -> runCatching { MediaType.valueOf(name) }.getOrNull() }
        ?: return null

    val downloadedAt = (json.opt("downloadedAtEpochMillis") as? Number)
        ?.let { Instant.ofEpochMilli(it.toLong()) }
        ?: return null

    // Необязательное: в файлах до ДЗ 7 его нет, тогда запись не менялась с момента скачивания.
    val changedAt = (json.opt("changedAtEpochMillis") as? Number)
        ?.let { Instant.ofEpochMilli(it.toLong()) }
        ?: downloadedAt

    val isOnlyAudio = if (json.has("isOnlyAudio")) {
        json.optBoolean("isOnlyAudio", type != MediaType.Video)
    } else {
        type != MediaType.Video
    }

    val position = Position(
        progressSeconds = json.optInt("progressSeconds", 0).coerceAtLeast(0),
        durationSeconds = if (json.has("durationSeconds")) {
            json.optInt("durationSeconds", 0).coerceAtLeast(0)
        } else {
            null
        }
    )

    val downloadStatus = json.stringOrNull(KEY_DOWNLOAD_STATUS)
        ?.takeIf { it.isNotBlank() }
        ?.let { name -> runCatching { DownloadStatus.valueOf(name) }.getOrNull() }
        ?: DownloadStatus.Queued

    // Здесь ждём имя файла, а не путь: всё, что уводит в соседние каталоги, отбрасываем.
    // Испорченный кэш или чужая запись не должны подсунуть "../../databases/app.db".
    val localFileName = json.stringOrNull(KEY_LOCAL_FILE_NAME)?.takeIf { it.isFileName() }
    val sourceTitle = if (json.has("sourceTitle")) json.optString("sourceTitle") else null
    val isFavorite = json.optBoolean("isFavorite", false)
    val isWatched = json.optBoolean("isWatched", false)

    val tagColor = if (json.has("tagColor")) {
        Color(json.optInt("tagColor", Color.White.toArgb()))
    } else {
        Color.White
    }

    val watchByEpochMillis = if (json.has("watchByEpochMillis")) {
        json.optLong("watchByEpochMillis")
    } else {
        null
    }

    SavedMedia(
        url = url,
        type = type,
        title = title,
        id = id,
        isOnlyAudio = isOnlyAudio,
        position = position,
        downloadedAt = downloadedAt,
        changedAt = changedAt,
        downloadStatus = downloadStatus,
        localFileName = localFileName,
        sourceTitle = sourceTitle,
        isFavorite = isFavorite,
        isWatched = isWatched,
        tagColor = tagColor,
        watchByEpochMillis = watchByEpochMillis
    )
}.getOrNull()

// UUID.fromString принимает и "1-1-1-1-1", поэтому результат сверяется с канонической записью.
private fun String.toUuidOrNull(): UUID? =
    runCatching { UUID.fromString(this) }.getOrNull()?.takeIf { it.toString() == lowercase() }

/**
 * Строка под ключом или null. Отдельная функция, потому что `optString` на Android
 * превращает JSON-значение null в строку "null", а нам нужен именно отсутствующий ключ.
 */
private fun JSONObject.stringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key) else null

/** Имя файла, а не путь: без разделителей каталогов и без перехода на уровень выше. */
private fun String.isFileName(): Boolean =
    isNotBlank() && '/' !in this && '\\' !in this && this != "." && this != ".."

fun List<SavedMedia>.toJsonArray(): JSONArray = JSONArray().apply {
    this@toJsonArray.forEach { put(it.json) }
}

fun JSONArray.parseSavedMediaList(): List<SavedMedia> =
    (0 until length()).mapNotNull { index -> optJSONObject(index)?.let { SavedMedia.parse(it) } }
