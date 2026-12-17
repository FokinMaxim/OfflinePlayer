package com.example.offlineplayer.media

import androidx.compose.ui.graphics.Color
import java.net.URI
import java.time.Instant
import java.util.UUID

/**
 * Одна скачанная единица медиа (видео, подкаст или музыка).
 *
 * Поля разбиты на три группы, как того требует задание:
 *  - обязательные без дефолта: [url], [title];
 *  - обязательные с разумным дефолтом: [type], [id], [isOnlyAudio], [position],
 *    [downloadedAt], [changedAt], [downloadStatus], [isFavorite], [isWatched], [tagColor];
 *  - по-настоящему необязательные (nullable): [sourceTitle], [watchByEpochMillis], [localFileName].
 *
 * Валидность [url], [downloadedAt] и [position] обеспечивается их типами и разбором JSON,
 * поэтому в самом классе перепроверять их не нужно.
 */
data class SavedMedia(
    val url: URI,
    val type: MediaType = MediaType.Video,
    val title: String,
    val id: UUID = UUID.randomUUID(),
    // Для Video по умолчанию считаем, что скачано видео целиком;
    // Podcast/Music — по своей природе аудио.
    val isOnlyAudio: Boolean = type.isAudioByNature,
    // Место, на котором закончился последний просмотр/прослушивание, и длительность.
    val position: Position = Position(),
    // Миллисекундная точность: в JSON время хранится в миллисекундах, иначе round-trip не равен оригиналу.
    val downloadedAt: Instant = Instant.ofEpochMilli(System.currentTimeMillis()),
    // Когда запись последний раз меняли. По этому времени сервер решает, чья версия новее
    // при синхронизации; ставит его репозиторий при каждом сохранении.
    val changedAt: Instant = downloadedAt,
    val downloadStatus: DownloadStatus = DownloadStatus.Queued,
    // Имя скачанного файла в каталоге загрузок, а не полный путь: каталог даёт система,
    // и на другом устройстве он другой. null — файла на этом телефоне ещё нет.
    val localFileName: String? = null,
    val sourceTitle: String? = null,
    val isFavorite: Boolean = false,
    // "Дело сделано" для медиатеки: пользователь вручную отмечает, что досмотрел/дослушал.
    val isWatched: Boolean = false,
    // Цветовая метка/категория, выставляется пользователем на экране редактирования.
    val tagColor: Color = Color.White,
    // Дедлайн-аналог: дата, до которой хочется посмотреть/прослушать. Не путать с downloadedAt.
    val watchByEpochMillis: Long? = null,
    // Обе версии локальные. В JSON протокола их нет.
    val localVersion: Long = 0,
    val generation: Long = 1,
    val positionVersion: Long = 0
) {
    init {
        require(title.isNotBlank()) { "title must not be blank" }
    }

    // Пустой companion object — точка, к которой снаружи (в файле с JSON-логикой)
    // подвешивается расширение SavedMedia.Companion.parse(...), как требует задание.
    companion object
}
