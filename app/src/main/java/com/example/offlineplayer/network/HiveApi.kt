package com.example.offlineplayer.network

import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PATCH

/** Заголовок оптимистичной блокировки: последняя ревизия, которую видел клиент. */
const val REVISION_HEADER = "X-Last-Known-Revision"

/**
 * Описание API сервера курса для Retrofit. Реализацию создаёт Retrofit.
 * Пути — без ведущего слеша: иначе они отбросили бы "/todo/" из baseUrl.
 *
 * Методы suspend и main-safe: Retrofit сам ставит запрос в очередь OkHttp. Код ответа вне 2xx
 * приходит как [retrofit2.HttpException], обрыв сети — как [java.io.IOException].
 *
 * Для синхронизации через PATCH нужны только два запроса: прочитать всё (ради ревизии) и согласовать.
 */
interface HiveApi {
    @GET("objects")
    suspend fun getAll(): ObjectsResponse

    @PATCH("objects")
    suspend fun patch(
        @Header(REVISION_HEADER) revision: Long,
        @Body body: PatchRequest
    ): PatchResponse
}
