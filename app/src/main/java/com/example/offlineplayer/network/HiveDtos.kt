package com.example.offlineplayer.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/*
 * Модели сетевого слоя — ровно то, что описано в API сервера курса
 * (hive.mrdekk.ru/todo-api-reference.html). Они не знают про SavedMedia: сервер — универсальное
 * хранилище, наша запись лежит в поле payload как произвольный JSON.
 * Имена полей заданы через @SerialName явно: сервер пишет snake_case, а имена ключей —
 * это сетевой контракт, который не должен меняться при переименовании полей в Kotlin.
 */

/** Объект хранилища. Время — Unix-секунды. */
@Serializable
data class StorageObjectDto(
    @SerialName("id") val id: String,
    @SerialName("payload") val payload: JsonElement,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("changed_at") val changedAt: Long,
    @SerialName("last_updated_by") val lastUpdatedBy: String
)

/** Ответ GET objects: все объекты пользователя и текущая ревизия. */
@Serializable
data class ObjectsResponse(
    @SerialName("objects") val objects: List<StorageObjectDto>,
    @SerialName("revision") val revision: Long
)

/** Тело PATCH objects: полный набор объектов, известных клиенту. */
@Serializable
data class PatchRequest(
    @SerialName("objects") val objects: List<StorageObjectDto>
)

/** Ответ PATCH objects: что сервер сделал с каждым объектом, и новая ревизия. */
@Serializable
data class PatchResponse(
    @SerialName("results") val results: List<PatchResultDto>,
    @SerialName("revision") val revision: Long
)

@Serializable
data class PatchResultDto(
    @SerialName("id") val id: String,
    /** "added", "updated", "removed" или "kept". */
    @SerialName("action") val action: String,
    /** null у "kept", если объект был удалён раньше. */
    @SerialName("object") val item: StorageObjectDto? = null
)

/** Тело любой ошибки сервера: {"errors": ["..."]}. */
@Serializable
data class ErrorResponse(
    @SerialName("errors") val errors: List<String> = emptyList()
)
