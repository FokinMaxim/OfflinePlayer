package com.example.offlineplayer.network

import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.slf4j.LoggerFactory
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit

/** Настройки сервера: меняются без правки кода. */
class ServerConfig(
    /** Обязательно со слешем в конце. */
    val baseUrl: String,
    val token: String,
    /** Писать ли запросы и ответы в лог (только отладочная сборка). */
    val logTraffic: Boolean,
    val connectTimeoutSeconds: Long = 10,
    val readTimeoutSeconds: Long = 30,
    /** Сколько максимум длится весь вызов: столько, самое большее, ждёт пользователь. */
    val callTimeoutSeconds: Long = 60
)

/** Разбор JSON сервера. Лишние поля (например, "status") пропускаются. */
val hiveJson = Json { ignoreUnknownKeys = true }

/**
 * OkHttp-клиент: транспорт и общие настройки — авторизация, таймауты, лог.
 * Создаётся один раз на приложение (в графе зависимостей).
 */
fun createHiveHttpClient(config: ServerConfig): OkHttpClient {
    val log = LoggerFactory.getLogger("HiveHttp")
    val logging = HttpLoggingInterceptor { message -> log.debug(message) }.apply {
        level = if (config.logTraffic) HttpLoggingInterceptor.Level.BODY else HttpLoggingInterceptor.Level.NONE
        redactHeader("Authorization")   // токен в логах — токен в чужих руках
    }
    return OkHttpClient.Builder()
        .addInterceptor(AuthInterceptor(config.token))
        .addInterceptor(logging)        // после авторизации: в логе виден итоговый запрос
        .connectTimeout(config.connectTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(config.readTimeoutSeconds, TimeUnit.SECONDS)
        .callTimeout(config.callTimeoutSeconds, TimeUnit.SECONDS)
        .build()
}

/** Реализация [HiveApi] от Retrofit поверх [client]. */
fun createHiveApi(baseUrl: String, client: OkHttpClient): HiveApi =
    Retrofit.Builder()
        .baseUrl(baseUrl)
        .client(client)
        .addConverterFactory(hiveJson.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(HiveApi::class.java)
