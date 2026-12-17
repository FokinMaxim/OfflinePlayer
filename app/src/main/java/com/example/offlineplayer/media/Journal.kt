package com.example.offlineplayer.media

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

/** Журнал намерений. Ключ — токен команды или устойчивый ключ работы конкретной записи. */
@Entity(tableName = "operations", indices = [Index("status", "version"), Index("uid")])
data class Operation(
    @PrimaryKey val token: String,
    val status: String,
    val version: Long,
    val uid: String = "",
    val generation: Long = 0,
    val deadline: Long = 0,
    val payload: String? = null
) {
    @get:androidx.room.Ignore val id: UUID get() = UUID.fromString(uid)
}

interface Journal {
    suspend fun operation(token: String): Operation?
    suspend fun pending(): List<Operation>
    suspend fun record(op: Operation)
    suspend fun forget(token: String)
    suspend fun <T> transaction(block: suspend () -> T): T

    suspend fun version(): Long = operation("sequence")?.version ?: 0L
    suspend fun nextVersion(): Long = (version() + 1).also {
        record(Operation("sequence", "counter", it))
    }
}
