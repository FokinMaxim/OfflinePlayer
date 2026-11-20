package com.example.offlineplayer.network

import java.io.IOException

/*
 * Ошибки сети, которые видит слой данных. Все наследуют IOException: «сеть не помогла»,
 * поэтому существующие catch (e: IOException) выше по слоям ловят их без изменений,
 * а CancellationException по-прежнему проходит мимо.
 */

/** Сервер не принял токен (401). */
class AuthException : IOException("Сервер не принял токен")

/**
 * Ревизия клиента устарела (400 unsynchronizedData): данные изменили с другого устройства.
 * Нужно перечитать их, заново собрать список и повторить.
 */
class OutdatedRevisionException : IOException("Данные на сервере изменились")

/** Сервер ответил ошибкой: [code] — HTTP-код, [reason] — сообщение из тела ответа. */
class ServerException(val code: Int, val reason: String) : IOException("HTTP $code: $reason")
