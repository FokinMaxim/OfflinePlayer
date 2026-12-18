package com.example.offlineplayer.download

import java.io.IOException

/*
 * Ошибки загрузки, которые видят слои выше. Все наследуют IOException — как и ошибки сети
 * (network/NetworkExceptions.kt): «скачать не вышло, данные остались прежними». Поэтому
 * существующие catch (e: IOException) ловят их без изменений, а CancellationException
 * по-прежнему проходит мимо и отменяет корутину.
 */

/** Для редактора и списка используем одно сообщение без адреса и вывода yt-dlp. */
sealed class VideoSourceException(val userMessage: String) : IOException(userMessage)

class VideoNotFoundException(reason: String) : VideoSourceException(reason)

class VerificationRequiredException : VideoSourceException(
    "Сайт просит подтвердить, что вы не робот. Попробуйте позже или укажите другую ссылку."
)

class VideoFormatException : VideoSourceException("Для этой записи нет подходящего формата загрузки")

/** Загрузку остановил пользователь. Не ошибка: недокачанное остаётся на диске для докачки. */
class DownloadCanceledException : IOException("Загрузка остановлена")

/** Загрузка сорвалась: сеть, место на диске или сам yt-dlp. [reason] — что сказал инструмент. */
class DownloadFailedException(reason: String) : IOException(reason)
