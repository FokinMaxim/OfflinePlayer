package com.example.offlineplayer.network

import kotlinx.serialization.SerializationException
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
 * (заголовок `X-Last-Known-Revision`). Каждый ответ содержит ревизию. Если сервер
 * ответил `400 unsynchronizedData`, значит, данные изменили с другого устройства: наружу уходит
 * [OutdatedRevisionException], а перечитать данные и собрать список заново — дело репозитория.
 *
 * Принимает явную ревизию. Согласованием пакетов занимается LibrarySync.
 *
 * Компонент:
 * - Вход: вызовы [MediaApi].
 * - Выход: HTTP-запросы через [api]; объекты сервера; исключения сети ([IOException] и наследники).
 * - Конфигурация: нет.
 * - Зависимости: [api] (Retrofit).
 */
class RemoteMediaApi(private val api: HiveApi) : MediaApi {

    override suspend fun fetchAll(): ObjectsResponse = request { api.getAll() }

    override suspend fun sync(objects: List<StorageObjectDto>, revision: Long): ObjectsResponse {
        val response = request { api.patch(revision, PatchRequest(objects)) }
        val items = response.results.filter { it.action != ACTION_REMOVED }.mapNotNull { it.item }
        return ObjectsResponse(items, response.revision)
    }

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
            return OutdatedRevisionException()
        }
        return ServerException(code(), reason)
    }
}
