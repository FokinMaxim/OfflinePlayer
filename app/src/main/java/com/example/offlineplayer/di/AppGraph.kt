package com.example.offlineplayer.di

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.toRoute
import com.example.offlineplayer.BuildConfig
import com.example.offlineplayer.data.DefaultMediaRepository
import com.example.offlineplayer.data.DeviceIdStore
import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.data.PendingDeletions
import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.MediaStorage
import com.example.offlineplayer.navigation.EditRoute
import com.example.offlineplayer.network.MediaApi
import com.example.offlineplayer.network.RemoteMediaApi
import com.example.offlineplayer.network.ServerConfig
import com.example.offlineplayer.network.createHiveApi
import com.example.offlineplayer.network.createHiveHttpClient
import com.example.offlineplayer.state.LibraryActionExecutor
import com.example.offlineplayer.ui.edit.MediaEditViewModel
import com.example.offlineplayer.ui.list.LibraryViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.time.Instant

/** Настройки, а не зависимости: меняются без правки кода компонентов. */
class LibraryConfig(
    val fileName: String,
    val deviceIdFileName: String,
    val pendingDeletionsFileName: String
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

    private val libraryConfig = LibraryConfig(
        fileName = "saved_media.json",
        deviceIdFileName = "device_id",
        pendingDeletionsFileName = "pending_deletions"
    )

    private val serverConfig = ServerConfig(
        baseUrl = "https://hive.mrdekk.ru/todo/",
        token = BuildConfig.HIVE_TOKEN,
        logTraffic = BuildConfig.DEBUG
    )

    private val appScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    private val cache: MediaCache by lazy {
        MediaCache(
            storage = MediaStorage(File(context.filesDir, libraryConfig.fileName)),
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

    /** Создаёт ViewModel обоих экранов. ViewModel ничего не ищут сами — всё получают здесь. */
    val viewModelFactory: ViewModelProvider.Factory by lazy {
        viewModelFactory {
            initializer { LibraryViewModel(repository, LibraryActionExecutor()) }
            initializer {
                // Аргументы маршрута лежат в SavedStateHandle записи back stack.
                val route = createSavedStateHandle().toRoute<EditRoute>()
                MediaEditViewModel(mediaId = route.mediaUuid, repository = repository)
            }
        }
    }
}
