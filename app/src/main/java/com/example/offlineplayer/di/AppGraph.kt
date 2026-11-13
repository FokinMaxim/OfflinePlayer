package com.example.offlineplayer.di

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.toRoute
import com.example.offlineplayer.data.DefaultMediaRepository
import com.example.offlineplayer.data.MediaRepository
import com.example.offlineplayer.media.MediaCache
import com.example.offlineplayer.media.MediaStorage
import com.example.offlineplayer.navigation.EditRoute
import com.example.offlineplayer.network.ApiConfig
import com.example.offlineplayer.network.MediaApi
import com.example.offlineplayer.network.StubMediaApi
import com.example.offlineplayer.state.LibraryActionExecutor
import com.example.offlineplayer.ui.edit.MediaEditViewModel
import com.example.offlineplayer.ui.list.LibraryViewModel
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlin.random.Random

/** Настройки, а не зависимости: меняются без правки кода компонентов. */
class LibraryConfig(val fileName: String)

/**
 * Контейнер зависимостей: единственное место, где создаются кэш, сеть, репозиторий и ViewModel
 * и связываются между собой. Он знает все конкретные классы, а про него не знает никто,
 * кроме точки входа ([com.example.offlineplayer.OfflinePlayerApp]).
 *
 * Репозиторий один на всё приложение: оба экрана смотрят в один и тот же список, поэтому
 * правка в редакторе сразу видна в библиотеке. ViewModel же у каждого экрана своя — их создаёт
 * [viewModelFactory], а хранит система (переживают поворот, очищаются при закрытии экрана).
 *
 * Своих корутинных областей граф не держит: вся работа идёт в `viewModelScope` экранов.
 *
 * Компонент:
 * - Вход: [context] (нужен только ради каталога файлов приложения).
 * - Выход: [viewModelFactory] для экранов.
 * - Конфигурация: [LibraryConfig], [ApiConfig].
 * - Зависимости: Android-контекст, диспетчер `Dispatchers.IO`.
 */
class AppGraph(private val context: Context) {

    private val libraryConfig = LibraryConfig(fileName = "saved_media.json")

    private val apiConfig = ApiConfig(delayMillis = 800, fetchFailureRate = 0.3)

    private val cache: MediaCache by lazy {
        MediaCache(
            storage = MediaStorage(File(context.filesDir, libraryConfig.fileName)),
            io = Dispatchers.IO
        )
    }

    private val api: MediaApi by lazy { StubMediaApi(apiConfig, Random.Default) }

    private val repository: MediaRepository by lazy { DefaultMediaRepository(cache, api) }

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
