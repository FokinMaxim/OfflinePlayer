package com.example.offlineplayer.download

import com.example.offlineplayer.data.Preparation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Компонент. Вход — проверка ссылки, скачивание или обновление. Выход — результат вызова.
 * Зависимости — область приложения и распаковка. У обновления приоритет перед новым читателем,
 * а обычная проверка ссылки не ждёт окончания скачивания.
 */
internal class ToolOwner(scope: CoroutineScope, init: suspend () -> Unit) {
    private data class State(val clients: Int = 0, val updating: Boolean = false)
    private val ready = Preparation(scope, init)
    private val state = MutableStateFlow(State())

    suspend fun <T> use(block: suspend () -> T): T {
        ready.await()
        while (true) {
            val current = state.first { !it.updating }
            if (state.compareAndSet(current, current.copy(clients = current.clients + 1))) break
        }
        try {
            return block()
        } finally {
            state.update { it.copy(clients = it.clients - 1) }
        }
    }

    suspend fun update(block: suspend () -> Unit) {
        ready.await()
        while (true) {
            val current = state.first { !it.updating }
            if (state.compareAndSet(current, current.copy(updating = true))) break
        }
        try {
            state.first { it.clients == 0 }
            block()
        } finally {
            state.update { it.copy(updating = false) }
        }
    }
}
