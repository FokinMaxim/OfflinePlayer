package com.example.offlineplayer.data.db

import com.example.offlineplayer.media.SavedMedia
import java.net.URI
import java.time.Instant

/** Запись медиатеки для тестов: заполнены все поля, чтобы проверять их сохранность целиком. */
fun savedMedia(title: String): SavedMedia = SavedMedia(
    url = URI.create("https://youtu.be/$title"),
    title = title,
    downloadedAt = Instant.ofEpochMilli(1_700_000_000_000)
)

fun entity(title: String): MediaEntity = savedMedia(title).toEntity()
