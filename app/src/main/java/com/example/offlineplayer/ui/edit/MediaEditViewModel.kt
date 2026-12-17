package com.example.offlineplayer.ui.edit

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.offlineplayer.data.*
import com.example.offlineplayer.download.VideoDownloader
import com.example.offlineplayer.download.VideoNotFoundException
import com.example.offlineplayer.media.SavedMedia
import com.example.offlineplayer.media.toMediaUriOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.UUID

/** Пауза после последнего нажатия клавиши: ссылку набирают, а не вводят целиком. */
private const val URL_CHECK_DELAY_MILLIS = 800L

/** Что известно про ссылку в поле. */
sealed interface UrlCheck {
    /** Проверять нечего: поле пустое или в нём не ссылка — об этом говорит само поле. */
    data object Idle : UrlCheck

    data object Checking : UrlCheck

    /** Ролик нашёлся: [title] можно подставить в название. */
    data class Found(val title: String, val durationSeconds: Int?) : UrlCheck

    data class NotFound(val message: String) : UrlCheck
}

/** Что показывает экран редактирования. */
sealed interface MediaEditState {
    /** Запись читается из кэша. */
    data object Loading : MediaEditState

    /** Форма. [initial] == null — создание новой записи. */
    data class Editing(
        val initial: SavedMedia?,
        val isSaving: Boolean = false,
        val urlCheck: UrlCheck = UrlCheck.Idle
    ) : MediaEditState

    /** Запись, которую просили открыть, не нашлась (например, её удалили). */
    data object NotFound : MediaEditState
}

/** Разовые события экрана редактирования. */
sealed interface MediaEditEvent {
    /** Запись сохранена — экран можно закрывать. */
    data object Saved : MediaEditEvent

    data class ShowError(val message: String) : MediaEditEvent
}

/**
 * ViewModel экрана редактирования. Запись получает по id из репозитория, а не из списка
 * соседнего экрана: так редактор не зависит от того, успел ли загрузиться список.
 *
 * Экран закрывается только по событию [MediaEditEvent.Saved], то есть после того, как
 * завершена транзакция Room. При уходе с экрана отменяется только ожидание квитанции.
 *
 * Компонент:
 * - Вход: [mediaId] (из маршрута); вызовы [save] и [onUrlChanged].
 * - Выход: [state]; [events] — «сохранено» и ошибки.
 * - Конфигурация: задержка проверки ссылки.
 * - Зависимости: [repository], [downloader].
 */
class MediaEditViewModel(
    mediaId: UUID?,
    private val repository: MediaRepository,
    private val downloader: VideoDownloader
) : ViewModel() {

    private val log = LoggerFactory.getLogger(MediaEditViewModel::class.java)

    /** Последнее, что набрали в поле ссылки. null — пользователь ещё ничего не вводил. */
    private val typedUrl = MutableStateFlow<Pair<Long, String>?>(null)
    private var revision = 0L
    private var createdId: UUID? = null

    private val _state = MutableStateFlow<MediaEditState>(
        if (mediaId == null) MediaEditState.Editing(initial = null) else MediaEditState.Loading
    )
    val state: StateFlow<MediaEditState> = _state.asStateFlow()

    private val _events = Channel<MediaEditEvent>(Channel.BUFFERED)
    val events: Flow<MediaEditEvent> = _events.receiveAsFlow()

    init {
        if (mediaId != null) load(mediaId)
        checkTypedUrl()
    }

    /** Поле ссылки изменилось. Проверка пойдёт сама, когда пользователь перестанет печатать. */
    fun onUrlChanged(url: String) {
        typedUrl.value = ++revision to url
        // Прошлый ответ описывает уже не то, что в поле: убираем его сразу, не дожидаясь паузы.
        _state.update { state ->
            if (state is MediaEditState.Editing) state.copy(urlCheck = UrlCheck.Idle) else state
        }
    }

    fun save(media: SavedMedia) {
        val current = _state.value
        // Двойной тап по «Сохранить» не должен запустить второе сохранение.
        if (current !is MediaEditState.Editing || current.isSaving) return
        _state.value = current.copy(isSaving = true)

        val intent = if (current.initial == null) {
            val id = createdId ?: media.id.also { createdId = it }
            Intent.Create(media.copy(id = id))
        } else Intent.Edit(EditFields(current.initial, media))
        val receipt = repository.submit(intent)
        viewModelScope.launch(CoroutineName("save-media")) {
            try {
                receipt.await()
                _events.send(MediaEditEvent.Saved)
            } catch (e: IOException) {
                log.warn("save {} failed", media.id, e)
                _state.update { state ->
                    if (state is MediaEditState.Editing) state.copy(isSaving = false) else state
                }
                _events.send(MediaEditEvent.ShowError(if (e is Conflict || e is Busy) e.message.orEmpty() else "Не удалось сохранить изменения"))
            }
        }
    }

    /** Инвалидация сразу при вводе. Задержка принадлежит конкретной версии строки. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkTypedUrl() {
        viewModelScope.launch(CoroutineName("check-url")) {
            typedUrl.filterNotNull()
                .flatMapLatest { (version, url) ->
                    kotlinx.coroutines.delay(URL_CHECK_DELAY_MILLIS)
                    checkUrl(url).map { version to it }
                }
                .collect { (version, check) ->
                    if (version != revision) return@collect
                    _state.update { state ->
                        if (state is MediaEditState.Editing) state.copy(urlCheck = check) else state
                    }
                }
        }
    }

    private fun checkUrl(url: String): Flow<UrlCheck> = flow {
        // Про «это вообще не ссылка» пишет само поле: второй раз о том же говорить незачем.
        val uri = url.toMediaUriOrNull() ?: run {
            emit(UrlCheck.Idle)
            return@flow
        }
        emit(UrlCheck.Checking)
        emit(
            try {
                // Загрузчику отдаём разобранную ссылку, а не то, что набрали: пробелы по краям
                // и прочий мусор до чужого процесса не доходят.
                val info = downloader.fetchInfo(uri.toASCIIString())
                UrlCheck.Found(info.title, info.durationSeconds)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Не только IOException: за загрузчиком стоит чужой процесс, и любая его
                // неожиданность убила бы подписку на поле ввода, а с ней и проверку ссылок.
                // В лог только хост: в ссылках бывают подписанные параметры и логины.
                log.info("cannot check a link to {}: {}", uri.host, e.message)
                UrlCheck.NotFound(e.toCheckMessage())
            }
        )
    }

    /** Пользователю важно одно: дело в ссылке или в связи. */
    private fun Throwable.toCheckMessage(): String = when (this) {
        is VideoNotFoundException -> message ?: "Ролик по этой ссылке не найден"
        else -> "Не удалось проверить ссылку"
    }

    private fun load(id: UUID) {
        viewModelScope.launch(CoroutineName("load-media")) {
            _state.value = try {
                repository.getMedia(id)?.let { MediaEditState.Editing(initial = it) } ?: MediaEditState.NotFound
            } catch (e: IOException) {
                log.warn("load {} failed", id, e)
                MediaEditState.NotFound
            }
        }
    }
}
