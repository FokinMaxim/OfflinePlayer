package com.example.offlineplayer.ui.list

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.state.LibraryAction
import com.example.offlineplayer.state.LibraryState
import com.example.offlineplayer.ui.ObserveEvents
import com.example.offlineplayer.ui.theme.OfflinePlayerTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.net.URI

/**
 * Экран «Библиотека»: рисует [state] и превращает нажатия в действия. Сам ничего не меняет и
 * никуда не ходит: любое изменение — через [onAction], переходы на другие экраны — через лямбды.
 *
 * Компонент:
 * - Вход: [LibraryState]; разовые события [events] (ошибки — снекбаром, один раз).
 * - Выход: пиксели; [LibraryAction] через [onAction]; запросы переходов [onAdd] и [onEdit].
 * - Конфигурация: нет.
 * - Зависимости: нет (локальное UI-состояние вроде `SnackbarHostState` правдой о данных не является).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaListScreen(
    state: LibraryState,
    events: Flow<LibraryEvent>,
    onAction: (LibraryAction) -> Unit,
    onAdd: () -> Unit,
    onEdit: (SavedMedia) -> Unit,
    onPlay: (SavedMedia) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val snackbarHostState = remember { SnackbarHostState() }

    state.conflict?.let { task ->
        val json = task.status == "legacyJson"
        val source = task.status == "sourceConflict"
        val title = if (json) "" else state.items.find { it.id == task.id }?.title ?: task.uid
        androidx.compose.material3.AlertDialog(
            onDismissRequest = {},
            title = { Text(if (json) "Найдена прежняя медиатека" else if (source) "Изменился источник" else "Конфликт удаления") },
            text = { Text(if (json) "Восстановить недостающие записи из резервной копии?"
                else if (source) "У записи «$title» на сервере другой источник или она удалена. Оставить свою версию?"
                else "В журнале удалений есть запись «$title». Оставить её?") },
            confirmButton = { TextButton(onClick = { onAction(LibraryAction.Resolve(task.token, true)) }) {
                Text(if (json) "Восстановить" else "Оставить")
            } },
            dismissButton = { TextButton(onClick = { onAction(LibraryAction.Resolve(task.token, false)) }) {
                Text(if (json) "Пропустить" else if (source) "Принять с сервера" else "Удалить")
            } }
        )
    }

    // Ошибка — событие, а не состояние: показывается один раз и после поворота не возвращается.
    ObserveEvents(events) { event ->
        when (event) {
            is LibraryEvent.ShowError -> snackbarHostState.showSnackbar(event.message)
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Библиотека") },
                actions = {
                    TextButton(onClick = { onAction(LibraryAction.RefreshRequested) }) {
                        Text("Обновить")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAdd) {
                Text("+", fontSize = 28.sp)
            }
        },
        snackbarHost = {
            androidx.compose.foundation.layout.Column {
                SnackbarHost(snackbarHostState)
                state.offer?.let { offer ->
                    androidx.compose.material3.Snackbar(action = {
                        TextButton(onClick = { onAction(LibraryAction.UndoDeleteClicked(offer.token)) }) {
                            Text("Отменить")
                        }
                    }) { Text("Запись удалена") }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when {
                state.items.isEmpty() && state.isLoading ->
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))

                state.items.isEmpty() ->
                    Text("Пока ничего нет — нажмите «+»", modifier = Modifier.align(Alignment.Center))

                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(state.items, key = { it.id.toString() }) { media ->
                        SwipeableMediaListItem(
                            media = if (media.id in state.waiting) media.copy(downloadStatus = com.example.offlineplayer.media.DownloadStatus.Downloading) else media,
                            progress = state.progressById[media.id],
                            onEdit = { onEdit(media) },
                            onPlay = { onPlay(media) },
                            onDelete = { onAction(LibraryAction.DeleteClicked(media.id)) },
                            onDownloadClick = { onAction(LibraryAction.DownloadClicked(media)) },
                            modifier = Modifier.animateItem()
                        )
                    }
                }
            }

            if (state.isRefreshing || state.sync is com.example.offlineplayer.data.SyncState.Running) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                )
            }
        }
    }
}

private val previewItems = listOf(
    SavedMedia(url = URI.create("https://youtu.be/1"), title = "Первое видео", sourceTitle = "Канал"),
    SavedMedia(url = URI.create("https://youtu.be/2"), title = "Второе, с очень длинным названием, которое переносится на несколько строк")
)

@Preview(showBackground = true)
@Composable
private fun MediaListScreenPreview() {
    OfflinePlayerTheme {
        MediaListScreen(
            state = LibraryState(items = previewItems, isRefreshing = true),
            events = emptyFlow(),
            onAction = {},
            onAdd = {},
            onEdit = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun MediaListScreenEmptyPreview() {
    OfflinePlayerTheme {
        MediaListScreen(state = LibraryState(), events = emptyFlow(), onAction = {}, onAdd = {}, onEdit = {})
    }
}

@Preview(showBackground = true)
@Composable
private fun MediaListScreenLoadingPreview() {
    OfflinePlayerTheme {
        MediaListScreen(state = LibraryState(isLoading = true), events = emptyFlow(), onAction = {}, onAdd = {}, onEdit = {})
    }
}
