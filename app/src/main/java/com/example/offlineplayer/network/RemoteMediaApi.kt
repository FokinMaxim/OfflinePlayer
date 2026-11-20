package com.example.offlineplayer.network

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import retrofit2.HttpException
import java.io.IOException

private const val ACTION_REMOVED = "removed"
private const val UNSYNCHRONIZED_DATA = "unsynchronizedData"
private const val UNAUTHORIZED = 401
private const val BAD_REQUEST = 400

/**
 * [MediaApi] поверх настоящего сервера курса.
 *
 * Ревизия: сервер принимает изменение, только если клиент знает его текущую ревизию
 * (заголовок `X-Last-Known-Revision`). Ревизия запоминается из каждого ответа. Если сервер
 * ответил `400 unsynchronizedData`, значит, данные изменили с другого устройства: наружу уходит
 * [OutdatedRevisionException], а перечитать данные и собрать список заново — дело репозитория.
 *
 * Запросы идут по одному ([mutex]): каждый опирается на ревизию, полученную предыдущим.
 *
 * Компонент:
 * - Вход: вызовы [MediaApi].
 * - Выход: HTTP-запросы через [api]; объекты сервера; исключения сети ([IOException] и наследники).
 * - Конфигурация: нет.
 * - Зависимости: [api] (Retrofit).
 */
class RemoteMediaApi(private val api: HiveApi) : MediaApi {

    private val log = LoggerFactory.getLogger(RemoteMediaApi::class.java)

    private val mutex = Mutex()

    // Трогается только под [mutex].
    private var revision: Long? = null

    override suspend fun fetchAll(): List<StorageObjectDto> = mutex.withLock { loadAll().objects }

    override suspend fun sync(objects: List<StorageObjectDto>): List<StorageObjectDto> = mutex.withLock {
        val knownRevision = revision ?: loadAll().revision
        val response = request { api.patch(knownRevision, PatchRequest(objects)) }
        revision = response.revision
        log.info("sync: {} sent, {} results, revision {}", objects.size, response.results.size, response.revision)
        // "removed" — удалён на сервере; "kept" без объекта — был удалён раньше. Остальное — актуальный список.
        response.results.filter { it.action != ACTION_REMOVED }.mapNotNull { it.item }
    }

    /** GET objects; запоминает ревизию. Вызывать под [mutex]. */
    private suspend fun loadAll(): ObjectsResponse =
        request { api.getAll() }.also { revision = it.revision }

    /**
     * Выполняет запрос и переводит ошибки Retrofit в ошибки слоя: все — [IOException].
     * CancellationException сюда не попадает: ловятся только конкретные типы.
     */
    private suspend fun <T> request(call: suspend () -> T): T = try {
        call()
    } catch (e: HttpException) {
        throw e.toNetworkException()
    } catch (e: SerializationException) {
        throw IOException("Сервер прислал ответ неожиданного формата", e)
    }

    private fun HttpException.toNetworkException(): IOException {
        if (code() == UNAUTHORIZED) return AuthException()
        // Тело ошибки Retrofit уже прочитал в память, поэтому string() здесь не ходит в сеть.
        val body = response()?.errorBody()?.string().orEmpty()
        val reason = runCatching { hiveJson.decodeFromString<ErrorResponse>(body).errors.firstOrNull() }
            .getOrNull()
            ?: message()
        if (code() == BAD_REQUEST && reason == UNSYNCHRONIZED_DATA) {
            log.info("revision {} is outdated", revision)
            return OutdatedRevisionException()
        }
        return ServerException(code(), reason)
    }
}
