package com.example.offlineplayer.data

import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.network.MediaApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Репозиторий поверх кэша и сервера.
 *
 * Список держится в [library] — копии кэша в памяти. Каждая команда под [writeMutex] сначала
 * меняет кэш, потом публикует новую версию списка: так подписчики никогда не увидят то,
 * чего нет на диске, а две одновременные команды не перемешают свои изменения.
 * Сеть вызывается уже после этого и без блокировки: ждать сервер, держа замок, незачем.
 *
 * Компонент:
 * - Вход: вызовы [MediaRepository].
 * - Выход: [observeLibrary]; вызовы [api]; [java.io.IOException] от диска или сети.
 * - Конфигурация: нет.
 * - Зависимости: [cache], [api].
 */
class DefaultMediaRepository(
    private val cache: MediaCache,
    private val api: MediaApi
) : MediaRepository {

    private val log = LoggerFactory.getLogger(DefaultMediaRepository::class.java)

    /** null — кэш ещё не прочитан. */
    private val library = MutableStateFlow<List<SavedMedia>?>(null)
    private val writeMutex = Mutex()

    // Первый подписчик запускает чтение кэша; пока оно идёт, подписчики ничего не получают.
    override fun observeLibrary(): Flow<List<SavedMedia>> =
        library.onStart { ensureLoaded() }.filterNotNull()

    override suspend fun getMedia(id: UUID): SavedMedia? = cache.get(id)

    override suspend fun save(media: SavedMedia) {
        writeMutex.withLock {
            ensureLoaded()
            cache.put(media)
            library.value = library.value.orEmpty().filterNot { it.id == media.id } + media
        }
        api.upload(media)
    }

    override suspend fun delete(id: UUID) {
        writeMutex.withLock {
            ensureLoaded()
            cache.delete(id)
            library.value = library.value.orEmpty().filterNot { it.id == id }
        }
        api.delete(id)
    }

    override suspend fun refreshFromBackend() {
        // Сначала сеть: если она упадёт, кэш и подписчики останутся как были.
        val remote = api.fetchLibrary()
        writeMutex.withLock {
            ensureLoaded()
            val local = library.value.orEmpty()
            val localIds = local.mapTo(HashSet()) { it.id }
            // Телефон — источник правды: локальная версия записи главнее серверной.
            val merged = local + remote.filterNot { it.id in localIds }
            if (merged.size != local.size) {
                cache.saveAll(merged)
                library.value = merged
            }
            log.info("refreshFromBackend: {} remote, {} added", remote.size, merged.size - local.size)
        }
    }

    /** Читает кэш в [library], если это ещё не сделано. Безопасно звать из многих корутин сразу. */
    private suspend fun ensureLoaded() {
        if (library.value != null) return
        val items = cache.loadAll()
        // Пока шло чтение, команда под writeMutex могла уже заполнить список — её версия свежее.
        library.compareAndSet(expect = null, update = items)
    }
}
