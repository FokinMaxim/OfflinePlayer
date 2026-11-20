package com.example.offlineplayer.network

import okhttp3.Interceptor
import okhttp3.Response

/**
 * Добавляет `Authorization: Bearer <токен>` к каждому запросу. Так токен невозможно забыть
 * в каком-то одном методе API.
 *
 * Компонент:
 * - Вход: исходящий запрос.
 * - Выход: тот же запрос с заголовком авторизации.
 * - Конфигурация: [token].
 * - Зависимости: нет.
 */
class AuthInterceptor(private val token: String) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        // Request неизменяем — собираем копию. header(), а не addHeader(): заголовок должен быть один.
        val request = chain.request().newBuilder()
            .header("Authorization", "Bearer $token")
            .build()
        return chain.proceed(request)
    }
}
