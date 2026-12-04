package com.example.offlineplayer.media

import java.net.URI

/** Ссылку качает yt-dlp, и ничего, кроме веба, он для нас открывать не должен. */
private val ALLOWED_SCHEMES = setOf("http", "https")

/** Строка → [URI], только если это веб-ссылка с хостом; иначе null. */
fun String.toMediaUriOrNull(): URI? {
    val uri = runCatching { URI(trim()) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in ALLOWED_SCHEMES || uri.host.isNullOrBlank()) return null
    return uri
}
