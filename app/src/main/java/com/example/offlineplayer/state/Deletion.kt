package com.example.offlineplayer.state

import com.example.offlineplayer.media.Operation
import java.util.UUID

/** Фаза одной операции. Отдельный токен не даёт старому таймеру завершить новое удаление. */
sealed interface Deletion {
    data object Idle : Deletion
    data class Deleting(val id: UUID, val token: String) : Deletion
    data class Available(val offer: Operation) : Deletion
    data class Restoring(val offer: Operation) : Deletion
    data class Finalizing(val offer: Operation) : Deletion
}

sealed interface DeleteAction {
    data class DeleteRequested(val id: UUID, val token: String) : DeleteAction
    data class DeleteCommitted(val offer: Operation) : DeleteAction
    data object DeleteFailed : DeleteAction
    data class UndoRequested(val token: String, val received: Long) : DeleteAction
    data class UndoExpired(val token: String, val received: Long) : DeleteAction
    data object RestoreCommitted : DeleteAction
    data class RestoreFailed(val retry: Operation) : DeleteAction
    data object Finalized : DeleteAction
}

fun reduceDeletion(state: Deletion, action: DeleteAction): Deletion {
    val offer = (state as? Deletion.Available)?.offer
    return when (action) {
        is DeleteAction.DeleteRequested -> if (state == Deletion.Idle)
            Deletion.Deleting(action.id, action.token) else state
        is DeleteAction.DeleteCommitted -> Deletion.Available(action.offer)
        is DeleteAction.UndoRequested -> if (offer?.token == action.token && action.received < offer.deadline)
            Deletion.Restoring(offer) else state
        is DeleteAction.UndoExpired -> if (offer?.token == action.token && action.received >= offer.deadline)
            Deletion.Finalizing(offer) else state
        is DeleteAction.RestoreFailed -> Deletion.Available(action.retry)
        DeleteAction.DeleteFailed, DeleteAction.RestoreCommitted, DeleteAction.Finalized -> Deletion.Idle
    }
}
