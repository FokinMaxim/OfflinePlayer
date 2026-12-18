package com.example.offlineplayer.ui.edit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.ui.ObserveEvents
import com.example.offlineplayer.ui.theme.OfflinePlayerTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Экран редактирования целиком: загрузка, «запись не найдена» и сама форма [MediaEditScreen].
 * ViewModel и навигацию не знает — получает состояние, поток событий и лямбды.
 *
 * Компонент:
 * - Вход: [state]; [events] (ошибка); выбранный цвет [pickedColor].
 * - Выход: пиксели; [onSave]; [onClose] — при возврате, сохранении или отсутствии записи; [onPickColor].
 * - Конфигурация: нет.
 * - Зависимости: нет.
 */
@Composable
fun MediaEditDestination(
    state: MediaEditState,
    events: Flow<MediaEditEvent>,
    onSave: (SavedMedia) -> Unit,
    onUrlChanged: (String) -> Unit,
    onClose: () -> Unit,
    onPickColor: (current: Color) -> Unit,
    pickedColor: Color?,
    onPickedColorConsumed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val snackbarHostState = remember { SnackbarHostState() }

    ObserveEvents(events) { event ->
        when (event) {
            is MediaEditEvent.ShowError -> snackbarHostState.showSnackbar(event.message)
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TextButton(
                onClick = onClose,
                enabled = state !is MediaEditState.Editing || !state.isSaving,
                modifier = Modifier.windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                )
            ) { Text("Назад") }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        when (state) {
            MediaEditState.Loading -> Progress(Modifier.padding(innerPadding))

            MediaEditState.ReadFailed -> Text("Не удалось прочитать запись", Modifier.padding(innerPadding))
            MediaEditState.Saved, MediaEditState.NotFound -> {
                // Запись, которую просили открыть, исчезла: возвращаемся, а не открываем пустую форму.
                LaunchedEffect(Unit) { onClose() }
                Progress(Modifier.padding(innerPadding))
            }

            is MediaEditState.Editing -> MediaEditScreen(
                initial = state.initial,
                isSaving = state.isSaving,
                urlCheck = state.urlCheck,
                onSave = onSave,
                onUrlChanged = onUrlChanged,
                onPickColor = onPickColor,
                pickedColor = pickedColor,
                onPickedColorConsumed = onPickedColorConsumed,
                modifier = Modifier.padding(innerPadding)
            )
        }
    }
}

@Composable
private fun Progress(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Preview(showBackground = true)
@Composable
private fun MediaEditDestinationLoadingPreview() {
    OfflinePlayerTheme {
        MediaEditDestination(
            state = MediaEditState.Loading,
            events = emptyFlow(),
            onSave = {},
            onUrlChanged = {},
            onClose = {},
            onPickColor = {},
            pickedColor = null,
            onPickedColorConsumed = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun MediaEditDestinationSavingPreview() {
    OfflinePlayerTheme {
        MediaEditDestination(
            state = MediaEditState.Editing(initial = null, isSaving = true),
            events = emptyFlow(),
            onSave = {},
            onUrlChanged = {},
            onClose = {},
            onPickColor = {},
            pickedColor = null,
            onPickedColorConsumed = {}
        )
    }
}
