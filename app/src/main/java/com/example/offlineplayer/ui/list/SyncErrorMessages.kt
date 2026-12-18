package com.example.offlineplayer.ui.list

import com.example.offlineplayer.network.AuthException
import com.example.offlineplayer.network.ServerException
import java.io.IOException

/**
 * Текст для пользователя по ошибке синхронизации. Во всех случаях данные на телефоне целы —
 * об этом и говорит вторая половина фразы.
 */
fun IOException.toSyncMessage(): String = when (this) {
    is com.example.offlineplayer.data.FinalizeFailed,
    is com.example.offlineplayer.data.LegacyJournalError,
    is com.example.offlineplayer.data.MissingFile, is com.example.offlineplayer.data.Conflict,
    is com.example.offlineplayer.data.Busy -> message.orEmpty()
    is AuthException -> "Сервер не принял токен. Данные сохранены на телефоне"
    is ServerException -> "Сервер ответил ошибкой ($code). Данные сохранены на телефоне"
    else -> "Нет связи с сервером. Показаны данные с телефона"
}
