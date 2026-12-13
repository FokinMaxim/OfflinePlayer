package com.example.offlineplayer.navigation

import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.offlineplayer.playback.PlaybackLibrary
import com.example.offlineplayer.playback.PlaybackScreen
import java.util.UUID
import com.example.offlineplayer.ui.edit.ColorPickerScreen
import com.example.offlineplayer.ui.edit.MediaEditDestination
import com.example.offlineplayer.ui.edit.MediaEditViewModel
import com.example.offlineplayer.ui.list.LibraryViewModel
import com.example.offlineplayer.ui.list.MediaListScreen

private const val PICKER_ENTER_MS = 400
private const val PICKER_EXIT_MS = 300

/**
 * Карта экранов. Решает только навигацию: какие экраны есть, как между ними переходить и какую
 * ViewModel получает каждый. Данными не занимается — экраны отправляют действия своим ViewModel.
 *
 * Компонент:
 * - Вход: [viewModelFactory] — фабрика ViewModel из графа зависимостей.
 * - Выход: переходы между экранами.
 * - Конфигурация: длительности анимаций.
 * - Зависимости: `NavController` (создаётся здесь же), [ViewModelProvider.Factory].
 */
@Composable
fun OfflinePlayerNavHost(
    viewModelFactory: ViewModelProvider.Factory,
    playback: PlaybackLibrary,
    modifier: Modifier = Modifier
) {
    val navController = rememberNavController()

    NavHost(navController = navController, startDestination = LibraryRoute, modifier = modifier) {
        composable<PlaybackRoute> { entry ->
            val route = entry.toRoute<PlaybackRoute>()
            PlaybackScreen(UUID.fromString(route.mediaId), playback) {
                navController.popBackStackFrom<PlaybackRoute>()
            }
        }
        composable<LibraryRoute> {
            // ViewModel привязана к записи списка в back stack: переживает поворот и уход в редактор.
            val viewModel: LibraryViewModel = viewModel(factory = viewModelFactory)
            val state by viewModel.state.collectAsStateWithLifecycle()

            MediaListScreen(
                state = state,
                events = viewModel.events,
                onAction = viewModel::onAction,
                onAdd = { navController.navigate(EditRoute()) { launchSingleTop = true } },
                onPlay = { media -> navController.navigate(PlaybackRoute(media.id.toString())) { launchSingleTop = true } },
                onEdit = { media ->
                    navController.navigate(EditRoute(mediaId = media.id.toString())) { launchSingleTop = true }
                }
            )
        }

        composable<EditRoute>(
            // Выбор цвета открывается поверх редактора, поэтому сам редактор при этом не анимируем.
            exitTransition = {
                if (targetState.destination.hasRoute<ColorPickerRoute>()) ExitTransition.None else null
            },
            popEnterTransition = {
                if (initialState.destination.hasRoute<ColorPickerRoute>()) EnterTransition.None else null
            }
        ) { entry ->
            // Своя ViewModel у каждого открытия редактора; id записи она берёт из аргументов маршрута.
            val viewModel: MediaEditViewModel = viewModel(factory = viewModelFactory)
            val state by viewModel.state.collectAsStateWithLifecycle()
            val pickedArgb by entry.savedStateHandle
                .getStateFlow<Int?>(PICKED_COLOR_KEY, null)
                .collectAsStateWithLifecycle()

            MediaEditDestination(
                state = state,
                events = viewModel.events,
                onSave = viewModel::save,
                onUrlChanged = viewModel::onUrlChanged,
                onClose = { navController.popBackStackFrom<EditRoute>() },
                onPickColor = { current ->
                    navController.navigate(ColorPickerRoute(color = current.toArgb())) {
                        launchSingleTop = true
                    }
                },
                pickedColor = pickedArgb?.let { Color(it) },
                onPickedColorConsumed = { entry.savedStateHandle.remove<Int>(PICKED_COLOR_KEY) }
            )
        }

        composable<ColorPickerRoute>(
            enterTransition = {
                slideIntoContainer(SlideDirection.Up, tween(PICKER_ENTER_MS)) + fadeIn(tween(PICKER_ENTER_MS))
            },
            exitTransition = { fadeOut(tween(PICKER_EXIT_MS)) },
            popExitTransition = {
                slideOutOfContainer(SlideDirection.Down, tween(PICKER_EXIT_MS)) + fadeOut(tween(PICKER_EXIT_MS))
            }
        ) { entry ->
            val initialColor = Color(entry.toRoute<ColorPickerRoute>().color)

            Scaffold { innerPadding ->
                ColorPickerScreen(
                    initialColor = initialColor,
                    onDone = { picked ->
                        navController.previousBackStackEntry?.savedStateHandle
                            ?.set(PICKED_COLOR_KEY, picked.toArgb())
                        navController.popBackStackFrom<ColorPickerRoute>()
                    },
                    modifier = Modifier.padding(innerPadding)
                )
            }
        }
    }
}

/** Закрывает экран, только если он ещё текущий: двойной тап по «Сохранить» не должен вынести из списка. */
private inline fun <reified T : Any> NavController.popBackStackFrom() {
    if (currentDestination?.hasRoute<T>() == true) popBackStack()
}
