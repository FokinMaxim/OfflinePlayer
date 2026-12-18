package com.example.offlineplayer.data

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.IOException

class FinalizeFailed(cause: IOException) : IOException("Не удалось завершить удаление. Повторим автоматически", cause)
class MissingFile : IOException("Скачанный файл недоступен")
class Busy : IOException("Очередь заполнена. Повторите действие")
class Conflict(message: String = "Запись изменилась. Проверьте правку") : IOException(message)

private class LibraryCommand<T>(
    val reply: CompletableDeferred<T>,
    val execute: suspend () -> T
) {
    suspend fun run() {
        try {
            reply.complete(execute())
        } catch (e: CancellationException) {
            reply.cancel(e)
            throw e
        } catch (e: Exception) {
            reply.completeExceptionally(if (e is IOException) e else IOException(e))
        } catch (fatal: Error) {
            reply.completeExceptionally(fatal)
            throw fatal
        }
    }
}

/**
 * Компонент. Вход — короткая команда. Выход — квитанция, отделённая от Job экрана.
 * Конфигурация — ёмкость. Зависимость — область приложения. Единственная точка сериализации.
 */
internal class CommandQueue(scope: CoroutineScope, capacity: Int) {
    private val input = Channel<LibraryCommand<*>>(capacity, onUndeliveredElement = { it.reply.cancel() })
    init {
        scope.launch(CoroutineName("library-commands")) {
            for (command in input) {
                try {
                    command.run()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }.invokeOnCompletion { reason ->
            val failure = reason ?: IOException("Очередь остановлена")
            input.close(failure)
            while (true) {
                val command = input.tryReceive().getOrNull() ?: break
                command.reply.completeExceptionally(failure)
            }
        }
    }

    fun <T> offer(block: suspend () -> T): Deferred<T> {
        val reply = CompletableDeferred<T>()
        val sent = input.trySend(LibraryCommand(reply, block))
        if (sent.isFailure) reply.completeExceptionally(sent.exceptionOrNull() ?: Busy())
        return reply
    }

    suspend fun <T> send(block: suspend () -> T): T {
        val reply = CompletableDeferred<T>()
        input.send(LibraryCommand(reply, block))
        return reply.await()
    }
}
