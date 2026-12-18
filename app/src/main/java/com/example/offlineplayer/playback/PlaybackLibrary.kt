package com.example.offlineplayer.playback

import androidx.media3.common.Player
import com.example.offlineplayer.data.*
import com.example.offlineplayer.download.DownloadFiles
import com.example.offlineplayer.media.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.UUID

data class PlaybackSource(val media: SavedMedia, val file: File, val session: Session, val owner: Long)

/**
 * Компонент. Вход — открытия и события Media3 на главном потоке. Выход — проверенный источник.
 * Зависимости — репозиторий, файлы и область приложения. Один отправитель удерживает финальные
 * позиции при перегрузке до подтверждения. Новое открытие ждёт все предшествующие позиции.
 */
class PlaybackLibrary(
    private val repository: MediaRepository,
    private val files: DownloadFiles,
    scope: CoroutineScope
) {
    private var player: Player? = null
    private var current: Session? = null
    private var owner = 0L
    private var number = 0L
    private var ended = false
    // Сигнал можно объединять. Сами события остаются у отправителя до приёма,
    // поэтому даже при заполненной очереди паузу не обгонит новое открытие.
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val positions = ArrayDeque<Pair<Checkpoint, CompletableDeferred<Unit>>>()
    private var last: Deferred<Unit>? = null

    init {
        scope.launch(CoroutineName("playback-positions")) {
            for (signal in wake) while (positions.isNotEmpty()) {
                val (event, ack) = positions.removeFirst()
                try {
                    repository.checkpoint(event)
                    ack.complete(Unit)
                } catch (e: CancellationException) {
                    ack.cancel(e)
                    throw e
                } catch (e: IOException) {
                    LoggerFactory.getLogger(PlaybackLibrary::class.java).warn("Не удалось сохранить позицию", e)
                    ack.completeExceptionally(e)
                }
            }
        }
        scope.launch(CoroutineName("playback-removals")) {
            repository.work.collect { work ->
                work.filter { it.status == "offer" || it.status == "clean" }.forEach { release(it.id, it.generation) }
            }
        }
    }

    fun attach(value: Player?) { player = value }

    fun release(id: UUID, generation: Long) {
        if (current?.id != id || current?.generation != generation) return
        current = null
        player?.stop()
        player?.clearMediaItems()
    }

    fun owns(source: PlaybackSource) = owner == source.owner && current == source.session

    // Номер выдаётся при входе на экран. Контроллеры могут подключиться в обратном порядке.
    fun requestOpen(): Long = ++owner

    suspend fun open(id: UUID, request: Long): PlaybackSource = withContext(Dispatchers.Main.immediate) {
        if (request != owner) throw IOException("Открыта другая запись")
        val old = current
        val live = player
        if (old != null && old.id != id && live != null) {
            live.pause()
            save(old.token, live.currentPosition, live.duration.takeIf { it > 0 }?.div(1000)?.toInt(), PositionEvent.Switch)
            live.stop()
            live.clearMediaItems()
            current = null
        }
        val barrier = last
        if (barrier != null) {
            try { barrier.await() } finally { if (barrier.isCompleted && last == barrier) last = null }
        }
        val media = repository.getMedia(id) ?: throw IOException("Запись удалена из медиатеки")
        val name = media.localFileName ?: throw IOException("Скачанный файл недоступен")
        if (!files.readable(name)) throw IOException("Скачанный файл недоступен")
        val file = withContext(Dispatchers.IO) { files.resolve(name) }
        if (request != owner) throw IOException("Открыта другая запись")
        val session = current?.takeIf {
            it.id == id && it.file == name && it.generation == media.generation && !ended &&
                player?.currentMediaItem?.mediaMetadata?.extras?.getString(PlaybackService.SESSION) == it.token
        } ?: Session(id, media.generation, name, UUID.randomUUID().toString())
        val latest = repository.open(session)
        if (request != owner || repository.work.value.any {
            it.uid == id.toString() && it.generation == session.generation && it.status in listOf("offer","clean")
        }) throw IOException("Запись недоступна")
        if (session != current) {
            current = session
            ended = false
            number = 0
        }
        PlaybackSource(latest, file, session, request)
    }

    fun save(token: String, millis: Long, duration: Int?, kind: PositionEvent) {
        val session = current?.takeIf { it.token == token } ?: return
        if (ended && kind != PositionEvent.Seek) return
        // Только явная перемотка начинает следующий просмотр той же сессии Media3.
        val eventKind = if (ended) PositionEvent.Replay else kind
        ended = kind == PositionEvent.Ended
        val event = Checkpoint(session, ++number, (millis.coerceAtLeast(0) / 1000).toInt(), duration, eventKind)
        val tail = positions.lastOrNull()?.first
        val ack = if (kind == PositionEvent.Tick && tail?.kind == PositionEvent.Tick && tail.session == session)
            positions.removeLast().second else CompletableDeferred<Unit>()
        positions.addLast(event to ack)
        last = ack
        wake.trySend(Unit).getOrThrow()
    }
}
