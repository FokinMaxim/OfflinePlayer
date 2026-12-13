package com.example.offlineplayer.di

import android.content.Context
import android.content.Intent
import android.os.Environment
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.toRoute
import androidx.room.Room
import com.example.offlineplayer.BuildConfig
import com.example.offlineplayer.data.DefaultMediaRepository
import com.example.offlineplayer.data.DeviceIdStore
import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.data.PendingDeletions
import com.example.offlineplayer.data.db.MediaDatabase
import com.example.offlineplayer.data.db.RoomMediaCache
import com.example.offlineplayer.download.DownloadConfig
import com.example.offlineplayer.download.DownloadFiles
import com.example.offlineplayer.download.DownloadService
import com.example.offlineplayer.download.MediaDownloads
import com.example.offlineplayer.download.VideoDownloader
import com.example.offlineplayer.download.YoutubeDlClient
import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.navigation.EditRoute
import com.example.offlineplayer.network.MediaApi
import com.example.offlineplayer.network.RemoteMediaApi
import com.example.offlineplayer.network.ServerConfig
import com.example.offlineplayer.network.createHiveApi
import com.example.offlineplayer.network.createHiveHttpClient
import com.example.offlineplayer.playback.PlaybackLibrary
import com.example.offlineplayer.state.LibraryActionExecutor
import com.example.offlineplayer.ui.edit.MediaEditViewModel
import com.example.offlineplayer.ui.list.LibraryViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.slf4j.LoggerFactory
import java.io.File
import java.time.Instant

/** Настройки, а не зависимости: меняются без правки кода компонентов. */
class LibraryConfig(
    /** Файл медиатеки до перехода на базу: из него делается разовый перенос. */
    val fileName: String,
    val databaseName: String,
    val deviceIdFileName: String,
    val pendingDeletionsFileName: String,
    val downloadsDirectoryName: String
)

/**
 * Контейнер зависимостей: единственное место, где создаются кэш, сеть, репозиторий и ViewModel
 * и связываются между собой. Он знает все конкретные классы, а про него не знает никто,
 * кроме точки входа ([com.example.offlineplayer.OfflinePlayerApp]).
 *
 * Репозиторий один на всё приложение: оба экрана смотрят в один и тот же список, поэтому
 * правка в редакторе сразу видна в библиотеке. ViewModel же у каждого экрана своя — их создаёт
 * [viewModelFactory], а хранит система (переживают поворот, очищаются при закрытии экрана).
 *
 * Почти вся работа идёт в `viewModelScope` экранов. Исключение — [appScope]: в ней репозиторий
 * отправляет правки на сервер, и эта отправка должна пережить закрытие экрана редактора.
 * Это не GlobalScope: областью владеет граф, она живёт ровно столько, сколько приложение.
 *
 * Компонент:
 * - Вход: [context] (нужен только ради каталога файлов приложения).
 * - Выход: [viewModelFactory] для экранов.
 * - Конфигурация: [LibraryConfig], [ServerConfig] (токен — из BuildConfig, см. local.properties).
 * - Зависимости: Android-контекст, диспетчеры корутин.
 */
class AppGraph(private val context: Context) {

    private val log = LoggerFactory.getLogger(AppGraph::class.java)

    private val libraryConfig = LibraryConfig(
        fileName = "saved_media.json",
        databaseName = "media.db",
        deviceIdFileName = "device_id",
        pendingDeletionsFileName = "pending_deletions",
        downloadsDirectoryName = "downloads"
    )

    private val downloadConfig = DownloadConfig(
        // Картинка до 1080p отдельной дорожкой плюс лучший звук: их склеит FFmpeg.
        // Запасной вариант `b[height<=1080]` — уже склеенный файл, если дорожек не нашлось.
        videoFormat = "bv*[height<=1080]+ba/b[height<=1080]",
        // m4a играется на Android без лишних преобразований; иначе — лучший доступный звук.
        audioFormat = "ba[ext=m4a]/ba"
    )

    private val serverConfig = ServerConfig(
        baseUrl = "https://hive.mrdekk.ru/todo/",
        token = BuildConfig.HIVE_TOKEN,
        logTraffic = BuildConfig.DEBUG
    )

    private val appScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    /**
     * База создаётся один раз на процесс и на applicationContext: иначе каждое пересоздание
     * Activity открывало бы ещё одно соединение к тому же файлу.
     *
     * `fallbackToDestructiveMigration` не включаем: медиатеку ведёт пользователь, и потерять
     * её при обновлении приложения нельзя — лучше падение на отладке, чем тихая пустая база.
     */
    private val database: MediaDatabase by lazy {
        Room.databaseBuilder(
            context.applicationContext,
            MediaDatabase::class.java,
            libraryConfig.databaseName
        ).build()
    }

    private val cache: MediaCache by lazy {
        RoomMediaCache(
            dao = database.mediaDao(),
            // Медиатека прошлых версий: её содержимое переезжает в базу при первом обращении.
            legacyJsonFile = File(context.filesDir, libraryConfig.fileName),
            io = Dispatchers.IO
        )
    }

    // OkHttp-клиент и Retrofit — один раз на приложение: у них общий пул соединений и потоков.
    private val api: MediaApi by lazy {
        val client = createHiveHttpClient(serverConfig)
        RemoteMediaApi(createHiveApi(serverConfig.baseUrl, client))
    }

    private val repository: MediaRepository by lazy {
        DefaultMediaRepository(
            cache = cache,
            api = api,
            deviceIdStore = DeviceIdStore(File(context.filesDir, libraryConfig.deviceIdFileName), Dispatchers.IO),
            pendingDeletions = PendingDeletions(File(context.filesDir, libraryConfig.pendingDeletionsFileName), Dispatchers.IO),
            clock = { Instant.now() },
            syncScope = appScope
        )
    }

    // Каталог приложения на внешнем хранилище: ролики большие, разрешений он не требует
    // и удаляется вместе с приложением. Внешнего может не быть — тогда падаем на внутренний.
    private val downloadFiles: DownloadFiles by lazy {
        DownloadFiles(
            directory = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                ?: File(context.filesDir, libraryConfig.downloadsDirectoryName),
            io = Dispatchers.IO
        )
    }

    val playback by lazy { PlaybackLibrary(repository, downloadFiles, appScope) }

    private val downloader: VideoDownloader by lazy {
        YoutubeDlClient(
            context = context,
            files = downloadFiles,
            config = downloadConfig,
            io = Dispatchers.IO
        )
    }

    /**
     * Очередь загрузок одна на приложение: её рабочий цикл живёт в [appScope] и переживает
     * закрытие экрана. Публичная, потому что к ней обращается и foreground service.
     */
    val downloads: MediaDownloads by lazy {
        MediaDownloads(
            repository = repository,
            downloader = downloader,
            files = downloadFiles,
            scope = appScope,
            onWork = { startDownloadService() }
        )
    }

    /**
     * Запуск сервиса из фона Android запрещает. Очередь наполняется только нажатием в списке
     * или сохранением карточки, то есть при открытом приложении, но перехват всё равно нужен:
     * отказ системы не должен ронять приложение, загрузка и без сервиса доработает на экране.
     * Отказ прилетает разными классами (IllegalState, Security), поэтому ловим общий предок.
     */
    private fun startDownloadService() {
        try {
            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
        } catch (e: RuntimeException) {
            log.warn("the system did not allow starting the download service", e)
        }
    }

    /** Создаёт ViewModel обоих экранов. ViewModel ничего не ищут сами — всё получают здесь. */
    val viewModelFactory: ViewModelProvider.Factory by lazy {
        viewModelFactory {
            initializer { LibraryViewModel(repository, downloads, LibraryActionExecutor()) }
            initializer {
                // Аргументы маршрута лежат в SavedStateHandle записи back stack.
                val route = createSavedStateHandle().toRoute<EditRoute>()
                MediaEditViewModel(
                    mediaId = route.mediaUuid,
                    repository = repository,
                    downloader = downloader,
                    downloads = downloads
                )
            }
        }
    }
}
