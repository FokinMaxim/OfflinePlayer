package com.example.offlineplayer.data

import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Вход — запрос ID, выход — сохранённый UUID. Зависимости — файл, диспетчер и область приложения. */
class DeviceIdStore(file: File, io: CoroutineDispatcher, scope: CoroutineScope) {
    private val identity = Preparation(scope) {
        withContext(io) {
            val existing = if (file.exists()) file.readText().trim() else ""
            if (runCatching { UUID.fromString(existing) }.isSuccess) existing
            else UUID.randomUUID().toString().also { id ->
                val temp = File(file.parentFile, file.name + ".tmp")
                temp.outputStream().use { out ->
                    out.write(id.toByteArray())
                    out.fd.sync()
                }
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    suspend fun get(): String = identity.await()
}
