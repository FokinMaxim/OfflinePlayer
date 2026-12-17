package com.example.offlineplayer.data.db

import com.example.offlineplayer.media.*
import androidx.room.withTransaction
import kotlinx.coroutines.*
import org.json.JSONArray
import java.io.File
import java.io.IOException

/** Импорт и маркер составляют одну транзакцию. Старый файл после обновления v1 неоднозначен. */
internal suspend fun importJsonLibrary(file: File, db: MediaDatabase, io: CoroutineDispatcher) {
    val dao = db.mediaDao()
    if (dao.operation("json") != null) return
    val text = withContext(io) {
        try { if (file.exists()) file.readText() else null } catch (_: IOException) { return@withContext null }
    }
    val items = text?.let { runCatching { JSONArray(it).parseSavedMediaList() }.getOrNull() }
    val ambiguous = items != null && (dao.operation("v1") != null || dao.count() != 0)
    if (ambiguous) withContext(io) {
        val backup = File(file.parentFile, file.name + ".bak")
        if (!backup.exists()) file.copyTo(backup)
    }
    db.withTransaction {
        if (dao.operation("json") != null) return@withTransaction
        if (!ambiguous && items != null) dao.upsertAll(items.map { it.toEntity() })
        dao.record(Operation("json", if (ambiguous) "legacyJson" else "marker", 0,
            payload = if (ambiguous) text else null))
    }
    if (items != null && !ambiguous) withContext(io) { file.delete() }
}
