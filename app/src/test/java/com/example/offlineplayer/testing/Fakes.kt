package com.example.offlineplayer.testing

import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.network.MediaApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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

/** Сервер в памяти: записывает вызовы и по флагам падает с IOException. */
class FakeMediaApi(var remote: List<SavedMedia> = emptyList()) : MediaApi {
    val calls = mutableListOf<String>()
    var failFetch = false
    var failUpload = false

    override suspend fun fetchLibrary(): List<SavedMedia> {
        calls += "fetch"
        if (failFetch) throw IOException("offline")
        return remote
    }

    override suspend fun upload(media: SavedMedia) {
        calls += "upload ${media.title}"
        if (failUpload) throw IOException("offline")
    }

    override suspend fun delete(id: UUID) {
        calls += "delete $id"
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
