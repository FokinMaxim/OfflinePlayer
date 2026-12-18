package com.example.offlineplayer.ui.list

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.MediaType
import com.example.offlineplayer.media.Position
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.ui.theme.OfflinePlayerTheme
import java.net.URI

private val ItemShape = RoundedCornerShape(12.dp)

/** При свайпе влево под карточкой появляется красный фон. */
@Composable
fun SwipeableMediaListItem(
    onPlay: () -> Unit = {},
    media: SavedMedia,
    progress: Int?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDownloadClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentOnDelete by rememberUpdatedState(onDelete)
    val dismissState = rememberSwipeToDismissBoxState()
    LaunchedEffect(dismissState) {
        androidx.compose.runtime.snapshotFlow { dismissState.settledValue }.collect { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                // LazyColumn сохраняет состояние строки по UUID. Undo не должен повторить жест.
                dismissState.snapTo(SwipeToDismissBoxValue.Settled)
                currentOnDelete()
            }
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        modifier = modifier,
        backgroundContent = {
            val swiping = dismissState.dismissDirection == SwipeToDismissBoxValue.EndToStart
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (swiping) Color(0xFFDC322F) else Color.Transparent, ItemShape)
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                if (swiping) {
                    Text("Удалить", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    ) {
        MediaListItem(
            media = media,
            progress = progress,
            onEdit = onEdit,
            onPlay = onPlay,
            onDelete = onDelete,
            onDownloadClick = onDownloadClick
        )
    }
}

/** Карточка одного медиа. Высоту не задаём: она складывается из содержимого (в том числе длинного названия). */
@Composable
fun MediaListItem(
    media: SavedMedia,
    onPlay: () -> Unit = {},
    progress: Int?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDownloadClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Просмотренное приглушаем без прозрачности, чтобы под карточкой не просвечивал фон свайпа.
    val container = if (media.isWatched) {
        media.tagColor.copy(alpha = 0.45f).compositeOver(MaterialTheme.colorScheme.surface)
    } else {
        media.tagColor
    }
    val content = readableContentColor(container).copy(alpha = if (media.isWatched) 0.6f else 1f)

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable(
                enabled = media.downloadStatus == DownloadStatus.Completed,
                onClickLabel = "Открыть плеер", onClick = onPlay
            ),
        shape = ItemShape,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        border = BorderStroke(1.dp, Color.Black.copy(alpha = 0.2f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MediaPreview(type = media.type)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = media.title,
                        style = MaterialTheme.typography.titleMedium
                    )
                    media.sourceTitle?.let { source ->
                        Text(text = source, style = MaterialTheme.typography.bodyMedium)
                    }
                    // Статуса загрузки здесь нет: его показывает кнопка ниже, и дважды об одном
                    // писать незачем.
                    Text(
                        text = listOf(
                            media.type.label(),
                            formatDuration(media.position.durationSeconds)
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                DownloadStatusButton(
                    status = media.downloadStatus,
                    percent = progress,
                    contentColor = content,
                    onClick = onDownloadClick
                )
                val buttonColors = ButtonDefaults.textButtonColors(contentColor = content)
                TextButton(onClick = onEdit, colors = buttonColors) { Text("Изменить") }
                TextButton(onClick = onDelete, colors = buttonColors) { Text("Удалить") }
            }
        }
    }
}

/** Заглушка превью. Здесь позже появится реальная миниатюра скачанного файла. */
@Composable
fun MediaPreview(type: MediaType, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .width(96.dp)
            .height(54.dp)
            .background(Color(0xFF9E9E9E), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = when (type) {
                MediaType.Video -> "▶"
                MediaType.Podcast -> "◉"
                MediaType.Music -> "♪"
            },
            color = Color.White,
            fontSize = 24.sp
        )
    }
}

private fun sample(
    title: String,
    tag: Color,
    watched: Boolean = false,
    source: String? = "Канал",
    status: DownloadStatus = DownloadStatus.Completed
) = SavedMedia(
    url = URI.create("https://youtu.be/abc"),
    title = title,
    tagColor = tag,
    isWatched = watched,
    sourceTitle = source,
    position = Position(durationSeconds = 3725),
    downloadStatus = status
)

@Preview(showBackground = true)
@Composable
private fun MediaListItemPreview() {
    OfflinePlayerTheme {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MediaListItem(sample("Короткое", Color.White), progress = null, onEdit = {}, onDelete = {}, onDownloadClick = {})
            MediaListItem(
                sample(
                    "Очень длинное название, которое занимает несколько строк и заставляет карточку расти по содержимому",
                    Color(0xFFCFE6B8),
                    status = DownloadStatus.Downloading
                ),
                progress = 42, onEdit = {}, onDelete = {}, onDownloadClick = {}
            )
            MediaListItem(
                sample("Тёмная метка", Color(0xFF073642), source = null, status = DownloadStatus.Failed),
                progress = null, onEdit = {}, onDelete = {}, onDownloadClick = {}
            )
            MediaListItem(
                sample("Просмотрено", Color(0xFFB9D7EF), watched = true, status = DownloadStatus.Queued),
                progress = null, onEdit = {}, onDelete = {}, onDownloadClick = {}
            )
        }
    }
}
