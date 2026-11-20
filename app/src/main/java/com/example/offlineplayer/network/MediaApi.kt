package com.example.offlineplayer.network

import java.io.IOException

/**
 * Сервер синхронизации медиатеки. Сами файлы живут только на телефоне; на сервер уходят
 * метаданные (название, ссылка, позиция, метки), чтобы библиотека была видна на других устройствах.
 *
 * Говорит на языке сервера — [StorageObjectDto]; во что превращается payload, решает слой данных.
 * Ревизию (оптимистичную блокировку) реализация ведёт сама: вызывающему о ней знать не нужно.
 *
 * Все функции — suspend и main-safe. Ошибки — [IOException]: обрыв сети или таймаут,
 * [AuthException] (401), [OutdatedRevisionException], [ServerException] (остальные ответы с ошибкой).
 */
interface MediaApi {
    /** Все объекты пользователя на сервере. Запоминает ревизию для следующего [sync]. */
    @Throws(IOException::class)
    suspend fun fetchAll(): List<StorageObjectDto>

    /**
     * Синхронизация: отдать серверу полный набор объектов и получить согласованный.
     * Объекты, которых нет в [objects], сервер **удалит** — поэтому набор собирают из свежего
     * [fetchAll]. Если с тех пор данные изменили с другого устройства — [OutdatedRevisionException].
     */
    @Throws(IOException::class)
    suspend fun sync(objects: List<StorageObjectDto>): List<StorageObjectDto>
}
