package com.example.offlineplayer.data

import com.example.offlineplayer.media.*
import java.util.UUID

/** Форма хранит исходные значения только для затронутых полей. */
private data class Change<T>(val from: T, val to: T)
private fun <T> diff(a: T, b: T) = if (a == b) null else Change(a, b)
private fun <T> Change<T>?.merge(current: T): T {
    if (this == null) return current
    if (current != from && current != to) throw Conflict()
    return to
}

class EditFields(before: SavedMedia, after: SavedMedia) {
    val id = before.id
    val version = before.localVersion
    private val url = diff(before.url, after.url)
    private val title = diff(before.title, after.title)
    private val type = diff(before.type, after.type)
    private val audio = diff(before.isOnlyAudio, after.isOnlyAudio)
    private val watched = diff(before.isWatched, after.isWatched)
    private val color = diff(before.tagColor, after.tagColor)
    private val date = diff(before.watchByEpochMillis, after.watchByEpochMillis)
    private val favorite = diff(before.isFavorite, after.isFavorite)
    private val source = diff(before.sourceTitle, after.sourceTitle)

    fun apply(current: SavedMedia): SavedMedia {
        if (current.localVersion < version || id != current.id) throw Conflict()
        return current.copy(
            url = url.merge(current.url), title = title.merge(current.title),
            type = type.merge(current.type), isOnlyAudio = audio.merge(current.isOnlyAudio),
            isWatched = watched.merge(current.isWatched), tagColor = color.merge(current.tagColor),
            watchByEpochMillis = date.merge(current.watchByEpochMillis),
            isFavorite = favorite.merge(current.isFavorite), sourceTitle = source.merge(current.sourceTitle)
        )
    }
}

data class Attempt(val id: UUID, val generation: Long, val token: String)
data class Session(val id: UUID, val generation: Long, val file: String, val token: String)
enum class PositionEvent { Tick, Pause, Seek, Replay, Ended, Switch }
data class Checkpoint(
    val session: Session,
    val number: Long,
    val seconds: Int,
    val duration: Int?,
    val kind: PositionEvent
) {
    val ended get() = kind == PositionEvent.Ended
}

sealed interface Intent {
    data class Create(val item: SavedMedia) : Intent
    data class Edit(val fields: EditFields, val token: String = UUID.randomUUID().toString()) : Intent
    data class Delete(val id: UUID, val token: String) : Intent
    data class Restore(val token: String) : Intent
    data class Expire(val token: String) : Intent
    data class Resolve(val token: String, val keep: Boolean) : Intent
    data class Start(val attempt: Attempt) : Intent
    data class Pause(val attempt: Attempt) : Intent
    data object Refresh : Intent
}

fun SavedMedia.sameSource(other: SavedMedia) = url == other.url && isOnlyAudio == other.isOnlyAudio

internal suspend fun MediaCache.retire(item: SavedMedia, number: Long) {
    forget("download:${item.id}")
    val name = item.localFileName
    record(Operation("clean:${item.id}:${item.generation}", "clean", number,
        item.id.toString(), item.generation, payload = name))
}

internal suspend fun MediaCache.schedule(item: SavedMedia, token: String) {
    record(Operation("download:${item.id}", "waiting", nextVersion(), item.id.toString(),
        item.generation, payload = token))
}

fun Operation.attempt() = Attempt(id, generation, requireNotNull(payload))
