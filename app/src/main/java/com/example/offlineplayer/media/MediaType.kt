package com.example.offlineplayer.media

enum class MediaType {
    Video,
    Podcast,
    Music
}

/**
 * Подкаст и музыка — по своей природе звук, картинку в них качать незачем. Правило живёт здесь
 * одно на всё приложение: его спрашивают и модель при создании карточки, и редактор при смене типа.
 */
val MediaType.isAudioByNature: Boolean get() = this != MediaType.Video
