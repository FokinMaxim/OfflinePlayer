package com.example.offlineplayer.data

import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.json
import com.example.offlineplayer.network.StorageObjectDto
import com.example.offlineplayer.network.hiveJson
import com.example.offlineplayer.testing.media
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.util.UUID

class StorageObjectMapperTest {

    private val a = media("a").copy(
        downloadedAt = Instant.ofEpochMilli(1_700_000_000_500),
        changedAt = Instant.ofEpochMilli(1_700_000_100_900)
    )

    @Test
    fun `record survives the trip to the server and back`() {
        assertEquals(a, a.toStorageObject("phone").toSavedMediaOrNull())
    }

    @Test
    fun `service fields use server units and the device id`() {
        val dto = a.toStorageObject("phone")

        assertEquals(a.id.toString(), dto.id)
        assertEquals(1_700_000_000, dto.createdAt)                               // секунды, не миллисекунды
        assertEquals(1_700_000_100, dto.changedAt)
        assertEquals("phone", dto.lastUpdatedBy)
    }

    @Test
    fun `download status stays on the phone`() {
        val dto = a.copy(downloadStatus = DownloadStatus.Completed).toStorageObject("phone")

        assertFalse("downloadStatus" in dto.payload.jsonObject)
        assertEquals(DownloadStatus.Queued, dto.toSavedMediaOrNull()?.downloadStatus)
    }

    @Test
    fun `downloaded file name stays on the phone`() {
        val dto = a.copy(localFileName = "clip.mp4").toStorageObject("phone")

        assertFalse("localFileName" in dto.payload.jsonObject)
        assertNull(dto.toSavedMediaOrNull()?.localFileName)
    }

    @Test
    fun `device fields coming from the server are ignored`() {
        // На сервере может лежать payload другого устройства, другой версии или другого
        // приложения с тем же токеном — и в нём могут оказаться наши локальные поля.
        val foreignPayload = a.copy(downloadStatus = DownloadStatus.Completed, localFileName = "a.mp4").json
        val dto = StorageObjectDto(
            id = a.id.toString(),
            payload = hiveJson.parseToJsonElement(foreignPayload.toString()),
            createdAt = a.downloadedAt.epochSecond,
            changedAt = a.changedAt.epochSecond,
            lastUpdatedBy = "tablet"
        )

        val parsed = dto.toSavedMediaOrNull()

        assertEquals(DownloadStatus.Queued, parsed?.downloadStatus)
        assertNull(parsed?.localFileName)
    }

    @Test
    fun `payload of another app is not our record`() {
        val todo = StorageObjectDto(UUID.randomUUID().toString(), JsonPrimitive("купить молоко"), 1, 1, "web")
        val emptyObject = todo.copy(payload = JsonObject(emptyMap()))

        assertNull(todo.toSavedMediaOrNull())
        assertNull(emptyObject.toSavedMediaOrNull())
    }

    @Test
    fun `object whose id differs from the payload id is rejected`() {
        val dto = a.toStorageObject("phone").copy(id = UUID.randomUUID().toString())

        assertNull(dto.toSavedMediaOrNull())
    }
}
