package com.example.offlineplayer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.Flow

/**
 * Собирает поток разовых событий, пока экран виден (STARTED). Пока приложение свёрнуто или идёт
 * поворот, сбор остановлен, а события ждут в Channel ViewModel и придут, когда экран вернётся.
 *
 * Своего @Preview нет: этот composable ничего не рисует.
 */
@Composable
fun <T> ObserveEvents(events: Flow<T>, onEvent: suspend (T) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    // Новая лямбда после рекомпозиции подхватывается без перезапуска сбора.
    val currentOnEvent by rememberUpdatedState(onEvent)
    LaunchedEffect(events, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            events.collect { event -> currentOnEvent(event) }
        }
    }
}
