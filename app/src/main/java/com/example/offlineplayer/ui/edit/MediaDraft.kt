package com.example.offlineplayer.ui.edit

import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.example.offlineplayer.media.MediaType
import com.example.offlineplayer.media.SavedMedia
import java.util.UUID

/** Локальный цикл формы. Вход — действия ввода, выход — черновик. Зависимостей нет. */
internal data class MediaDraft(
    val id: String,
    val manualTitle: String?,
    val url: String,
    val type: MediaType,
    val isWatched: Boolean,
    val tagColor: Color,
    val customColor: Color,
    val watchByEpochMillis: Long?
) {
    constructor(item: SavedMedia?) : this(
        (item?.id ?: UUID.randomUUID()).toString(), item?.title, item?.url?.toString().orEmpty(),
        item?.type ?: MediaType.Video, item?.isWatched ?: false, item?.tagColor ?: Color.White,
        item?.tagColor ?: Color.White, item?.watchByEpochMillis
    )

    // Пустая строка означает ручную очистку. Только null разрешает автоподстановку.
    fun title(check: UrlCheck) = manualTitle ?: (check as? UrlCheck.Found)?.title.orEmpty()

    fun reduce(action: DraftAction): MediaDraft = when (action) {
        is DraftAction.Rename -> copy(manualTitle = action.value)
        is DraftAction.ChangeUrl -> copy(url = action.value, manualTitle = manualTitle?.takeIf { it.isNotBlank() })
        is DraftAction.SetWatched -> copy(isWatched = action.value)
        is DraftAction.SetDate -> copy(watchByEpochMillis = action.value)
        is DraftAction.SetType -> copy(type = action.value)
        is DraftAction.SetColor -> copy(tagColor = action.value)
        is DraftAction.PickCustomColor -> copy(tagColor = action.value, customColor = action.value)
    }

    companion object {
        val saver = mapSaver(
            save = { draft: MediaDraft ->
                mapOf("id" to draft.id, "title" to draft.manualTitle, "url" to draft.url,
                    "type" to draft.type.name, "watched" to draft.isWatched, "date" to draft.watchByEpochMillis,
                    "color" to draft.tagColor.toArgb(), "custom" to draft.customColor.toArgb())
            },
            restore = {
                MediaDraft(it["id"] as String, it["title"] as String?, it["url"] as String,
                    MediaType.valueOf(it["type"] as String), it["watched"] as Boolean,
                    Color(it["color"] as Int), Color(it["custom"] as Int), it["date"] as Long?)
            }
        )
    }
}

internal sealed interface DraftAction {
    data class Rename(val value: String) : DraftAction
    data class ChangeUrl(val value: String) : DraftAction
    data class SetWatched(val value: Boolean) : DraftAction
    data class SetDate(val value: Long?) : DraftAction
    data class SetType(val value: MediaType) : DraftAction
    data class SetColor(val value: Color) : DraftAction
    data class PickCustomColor(val value: Color) : DraftAction
}
