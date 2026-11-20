package com.example.offlineplayer.data

import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.media.json
import com.example.offlineplayer.media.parse
import com.example.offlineplayer.network.StorageObjectDto
import com.example.offlineplayer.network.hiveJson
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject

/*
 * Перевод между записью приложения и объектом хранилища сервера.
 *
 * payload — тот же JSON, что лежит в файле кэша (SavedMediaJson.kt): один формат для диска и сети.
 * Имена его полей — сетевой контракт: другие устройства и будущие версии приложения
 * будут читать то, что записано сейчас.
 */

/** Поле только этого телефона: файл скачан здесь, на другом устройстве его нет. */
private const val DEVICE_LOCAL_FIELD = "downloadStatus"

/** Запись → объект сервера. Время сервер хранит в секундах. */
fun SavedMedia.toStorageObject(deviceId: String): StorageObjectDto {
    val payload = json.apply { remove(DEVICE_LOCAL_FIELD) }
    return StorageObjectDto(
        id = id.toString(),
        payload = hiveJson.parseToJsonElement(payload.toString()),
        createdAt = downloadedAt.epochSecond,
        changedAt = changedAt.epochSecond,
        lastUpdatedBy = deviceId
    )
}

/**
 * Объект сервера → запись; null, если payload — не наша запись (испорчен или записан другим
 * приложением с тем же токеном). Такие объекты репозиторий не показывает, но и не удаляет.
 */
fun StorageObjectDto.toSavedMediaOrNull(): SavedMedia? {
    val obj = payload as? JsonObject ?: return null
    val media = runCatching { SavedMedia.parse(JSONObject(obj.toString())) }.getOrNull() ?: return null
    // id объекта и id внутри payload обязаны совпадать, иначе запись раздвоится.
    return media.takeIf { it.id.toString() == id }
}
