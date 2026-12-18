package com.example.offlineplayer.state

import com.example.offlineplayer.data.SyncState
import com.example.offlineplayer.media.*
import java.io.IOException
import java.util.UUID

sealed interface LibraryAction {
    data class OperationFinished(val intent: com.example.offlineplayer.data.Intent, val error: IOException?) : LibraryAction
    data object Refresh : LibraryAction
    data class DeleteMedia(val id: UUID, val token: String = UUID.randomUUID().toString()) : LibraryAction
    data class UndoDelete(val token: String) : LibraryAction
    data class Resolve(val token: String, val keep: Boolean) : LibraryAction
    data class ToggleDownload(val media: SavedMedia, val token: String = UUID.randomUUID().toString()) : LibraryAction
    data class LibraryChanged(val items: List<SavedMedia>) : LibraryAction
    data class WorkChanged(val tasks: List<Operation>) : LibraryAction
    data class SyncChanged(val state: SyncState) : LibraryAction
    data class DownloadProgressChanged(val progressById: Map<UUID, Int>) : LibraryAction
    data class RefreshFinished(val requestId: Int, val error: IOException? = null) : LibraryAction
}
