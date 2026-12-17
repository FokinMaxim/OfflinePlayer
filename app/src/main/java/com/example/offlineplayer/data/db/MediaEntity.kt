package com.example.offlineplayer.data.db

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.MediaType
import com.example.offlineplayer.media.Position
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.media.toMediaUriOrNull
import java.time.Instant
import java.util.UUID

/**
 * Строка таблицы медиатеки.
 *
 * Отдельный класс, а не аннотации поверх [SavedMedia]: модель экранов держит `URI`, `Instant`,
 * `Color`, `UUID` и [Position], и Room пришлось бы учить всем этим типам, то есть протаскивать
 * базу в UI-слой. Здесь только то, что SQLite умеет сам, поэтому конвертеры типов не нужны:
 * всё преобразование лежит в двух функциях ниже — как у сетевого слоя в
 * [com.example.offlineplayer.data.StorageObjectMapper].
 */
@Entity(tableName = "media")
data class MediaEntity(
    // Тот же UUID, что у объекта на сервере: по нему записи и сопоставляются при синхронизации.
    @PrimaryKey val uid: String,
    val url: String,
    val type: String,
    val title: String,
    val isOnlyAudio: Boolean,
    val progressSeconds: Int,
    val durationSeconds: Int?,
    val downloadedAtMillis: Long,
    val changedAtMillis: Long,
    val downloadStatus: String,
    val localFileName: String?,
    val sourceTitle: String?,
    val isFavorite: Boolean,
    val isWatched: Boolean,
    val tagColorArgb: Int,
    val watchByEpochMillis: Long?,
    @androidx.room.ColumnInfo(defaultValue = "0") val localVersion: Long = 0,
    @androidx.room.ColumnInfo(defaultValue = "1") val generation: Long = 1,
    @androidx.room.ColumnInfo(defaultValue = "0") val positionVersion: Long = 0
)

fun SavedMedia.toEntity(): MediaEntity = MediaEntity(
    uid = id.toString(),
    url = url.toString(),
    type = type.name,
    title = title,
    isOnlyAudio = isOnlyAudio,
    progressSeconds = position.progressSeconds,
    durationSeconds = position.durationSeconds,
    downloadedAtMillis = downloadedAt.toEpochMilli(),
    changedAtMillis = changedAt.toEpochMilli(),
    downloadStatus = downloadStatus.name,
    localFileName = localFileName,
    sourceTitle = sourceTitle,
    isFavorite = isFavorite,
    isWatched = isWatched,
    tagColorArgb = tagColor.toArgb(),
    watchByEpochMillis = watchByEpochMillis,
    localVersion = localVersion,
    generation = generation,
    positionVersion = positionVersion
)

/**
 * Строка базы в модель. null, если строку нельзя считать записью медиатеки: базу могли
 * поправить руками или испортить, и такая строка должна выпасть из списка, а не уронить
 * приложение внутри Flow. Правила те же, что у разбора JSON в
 * [com.example.offlineplayer.media.parse].
 */
fun MediaEntity.toSavedMediaOrNull(): SavedMedia? = runCatching {
    SavedMedia(
        url = url.toMediaUriOrNull() ?: return null,
        type = runCatching { MediaType.valueOf(type) }.getOrNull() ?: return null,
        title = title.takeIf { it.isNotBlank() } ?: return null,
        id = uid.toUuidOrNull() ?: return null,
        isOnlyAudio = isOnlyAudio,
        position = Position(
            progressSeconds = progressSeconds.coerceAtLeast(0),
            durationSeconds = durationSeconds?.coerceAtLeast(0)
        ),
        downloadedAt = Instant.ofEpochMilli(downloadedAtMillis),
        changedAt = Instant.ofEpochMilli(changedAtMillis),
        downloadStatus = runCatching { DownloadStatus.valueOf(downloadStatus) }.getOrNull()
            ?: DownloadStatus.Queued,
        // Ждём имя файла, а не путь: испорченная строка не должна подсунуть "../../databases/app.db".
        localFileName = localFileName?.takeIf { it.isFileName() },
        sourceTitle = sourceTitle,
        isFavorite = isFavorite,
        isWatched = isWatched,
        tagColor = Color(tagColorArgb),
        watchByEpochMillis = watchByEpochMillis,
        localVersion = localVersion,
        generation = generation,
        positionVersion = positionVersion
    )
}.getOrNull()

// UUID.fromString принимает и "1-1-1-1-1", поэтому результат сверяется с канонической записью.
private fun String.toUuidOrNull(): UUID? =
    runCatching { UUID.fromString(this) }.getOrNull()?.takeIf { it.toString() == lowercase() }

private fun String.isFileName(): Boolean =
    isNotBlank() && '/' !in this && '\\' !in this && this != "." && this != ".."
