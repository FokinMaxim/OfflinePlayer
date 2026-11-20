package com.example.offlineplayer.testing

import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.network.MediaApi
import com.example.offlineplayer.network.OutdatedRevisionException
import com.example.offlineplayer.network.StorageObjectDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.UUID

fun media(title: String, downloadedAtMillis: Long = 1_000) = SavedMedia(
    url = URI.create("https://youtu.be/$title"),
    title = title,
    downloadedAt = Instant.ofEpochMilli(downloadedAtMillis)
)

/**
 * Сервер в памяти с той же логикой PATCH, что у настоящего: объекты, которых нет в запросе,
 * удаляются; при совпадении id побеждает версия с бо́льшим changed_at, при равенстве — серверная.
 */
class FakeMediaApi(var serverObjects: List<StorageObjectDto> = emptyList()) : MediaApi {
    val calls = mutableListOf<String>()
    var failSync = false
    var syncDelayMillis = 0L
    /** Сколько ближайших PATCH отклонить как «ревизия устарела». */
    var outdatedRevisions = 0
    /** Что «другое устройство» успеет записать на сервер, когда PATCH отклонён. */
    var otherDeviceWrites: List<StorageObjectDto> = emptyList()
    /** Что клиент отправил последним PATCH. */
    var lastSent: List<StorageObjectDto> = emptyList()

    override suspend fun fetchAll(): List<StorageObjectDto> {
        calls += "fetchAll"
        if (failSync) throw IOException("offline")
        return serverObjects
    }

    override suspend fun sync(objects: List<StorageObjectDto>): List<StorageObjectDto> {
        calls += "sync"
        delay(syncDelayMillis)
        if (failSync) throw IOException("offline")
        if (outdatedRevisions > 0) {
            outdatedRevisions--
            serverObjects = serverObjects + otherDeviceWrites
            throw OutdatedRevisionException()
        }
        lastSent = objects
        val serverById = serverObjects.associateBy { it.id }
        serverObjects = objects.map { client ->
            serverById[client.id]?.takeIf { it.changedAt >= client.changedAt } ?: client
        }
        return serverObjects
    }
}

/**
 * Репозиторий в памяти для тестов ViewModel. n-е обновление ждёт [refreshDelays][n] мс
 * и падает, если [failRefresh]. [cancelledRefreshes] считает обновления, прерванные отменой.
 */
class FakeMediaRepository(initial: List<SavedMedia> = emptyList()) : MediaRepository {
    val items = MutableStateFlow(initial)
    var refreshDelays: List<Long> = emptyList()
    var failRefresh = false
    var failSave = false
    var saveCalls = 0
    var cancelledRefreshes = 0
    private var refreshCalls = 0

    private val syncErrorChannel = Channel<IOException>(Channel.BUFFERED)
    override val syncErrors: Flow<IOException> = syncErrorChannel.receiveAsFlow()

    /** Имитирует ошибку фоновой синхронизации. */
    suspend fun failBackgroundSync(e: IOException) = syncErrorChannel.send(e)

    override fun observeLibrary(): Flow<List<SavedMedia>> = items

    override suspend fun getMedia(id: UUID): SavedMedia? = items.value.firstOrNull { it.id == id }

    override suspend fun save(media: SavedMedia) {
        saveCalls++
        if (failSave) throw IOException("disk full")
        items.update { list -> list.filterNot { it.id == media.id } + media }
    }

    override suspend fun delete(id: UUID) {
        items.update { list -> list.filterNot { it.id == id } }
    }

    override suspend fun refreshFromBackend() {
        val call = refreshCalls++
        try {
            delay(refreshDelays.getOrElse(call) { 0 })
        } catch (e: CancellationException) {
            cancelledRefreshes++
            throw e
        }
        if (failRefresh) throw IOException("offline")
    }
}
