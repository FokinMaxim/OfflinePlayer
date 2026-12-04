package com.example.offlineplayer.download

import java.io.IOException

/*
 * Ошибки загрузки, которые видят слои выше. Все наследуют IOException — как и ошибки сети
 * (network/NetworkExceptions.kt): «скачать не вышло, данные остались прежними». Поэтому
 * существующие catch (e: IOException) ловят их без изменений, а CancellationException
 * по-прежнему проходит мимо и отменяет корутину.
 */

/** По ссылке ничего не нашлось: ролик удалён, ссылка с опечаткой или сайт нам не по зубам. */
class VideoNotFoundException(reason: String) : IOException(reason)

/** Загрузку остановил пользователь. Не ошибка: недокачанное остаётся на диске для докачки. */
class DownloadCanceledException : IOException("Загрузка остановлена")

/** Загрузка сорвалась: сеть, место на диске или сам yt-dlp. [reason] — что сказал инструмент. */
class DownloadFailedException(reason: String) : IOException(reason)
