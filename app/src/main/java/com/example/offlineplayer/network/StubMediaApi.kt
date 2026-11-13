package com.example.offlineplayer.network

import com.example.offlineplayer.media.SavedMedia
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.UUID
import kotlin.random.Random

/** Настройки заглушки: меняются без правки её кода. */
class ApiConfig(
    /** Сколько «идёт» каждый запрос. */
    val delayMillis: Long,
    /** Доля запросов [MediaApi.fetchLibrary], которые падают с [IOException]: 0.0 — никогда, 1.0 — всегда. */
    val fetchFailureRate: Double
)

/**
 * Заглушка сервера: в сеть не ходит. Пишет в лог, что вызвано и с какими аргументами,
 * и имитирует задержку через [delay] — он не блокирует поток, поэтому заглушка main-safe.
 * Сервер «пуст»: [fetchLibrary] возвращает пустой список. Настоящая сеть появится в лекции о сети.
 *
 * Компонент:
 * - Вход: вызовы [MediaApi].
 * - Выход: записи в лог; пустой список; иногда [IOException] из [fetchLibrary].
 * - Конфигурация: [ApiConfig].
 * - Зависимости: [random] — источник случайности для сбоев (в тестах подставляется предсказуемый).
 */
class StubMediaApi(
    private val config: ApiConfig,
    private val random: Random
) : MediaApi {

    private val log = LoggerFactory.getLogger(StubMediaApi::class.java)

    override suspend fun fetchLibrary(): List<SavedMedia> {
        log.info("fetchLibrary() from {}", callerName())
        delay(config.delayMillis)
        if (random.nextDouble() < config.fetchFailureRate) {
            log.warn("fetchLibrary(): simulated network failure")
            throw IOException("Сервер недоступен")
        }
        log.info("fetchLibrary(): server is empty")
        return emptyList()
    }

    override suspend fun upload(media: SavedMedia) {
        log.info("upload(id={}, title={}) from {}", media.id, media.title, callerName())
        delay(config.delayMillis)
        log.info("upload(id={}): done", media.id)
    }

    override suspend fun delete(id: UUID) {
        log.info("delete(id={}) from {}", id, callerName())
        delay(config.delayMillis)
        log.info("delete(id={}): done", id)
    }

    /** Имя корутины, из которой пришёл вызов: так в логе видно, кто именно ходил «в сеть». */
    private suspend fun callerName(): String =
        currentCoroutineContext()[CoroutineName]?.name ?: "unnamed coroutine"
}
