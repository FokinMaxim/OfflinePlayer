package com.example.offlineplayer.data

import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicReference

/**
 * Компонент. Вход — запрос готовности, выход — общий результат или исключение.
 * Зависимости и конфигурация — область владельца и шаг подготовки. Ошибку можно повторить.
 */
class Preparation<T>(private val scope: CoroutineScope, private val prepare: suspend () -> T) {
    private val current = AtomicReference<Deferred<T>?>()

    suspend fun await(): T {
        while (true) {
            current.get()?.let { return it.await() }
            val task = CompletableDeferred<T>()
            if (current.compareAndSet(null, task)) {
                scope.launch(CoroutineName("prepare")) {
                    try {
                        task.complete(prepare())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        current.compareAndSet(task, null)
                        task.completeExceptionally(e)
                    }
                }.invokeOnCompletion { error ->
                    if (error != null) {
                        current.compareAndSet(task, null)
                        task.completeExceptionally(error)
                    }
                }
                return task.await()
            }
        }
    }
}
