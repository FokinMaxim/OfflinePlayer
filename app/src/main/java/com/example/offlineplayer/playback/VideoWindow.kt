package com.example.offlineplayer.playback

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Управляет только окном видео по кнопке Media3 и системному возврату.
 * При выходе возвращает приложению прежнюю ориентацию и поведение системных панелей.
 */
internal class VideoWindow(private val activity: Activity) {
    private val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
    private var orientation = activity.requestedOrientation
    private var behavior = bars.systemBarsBehavior
    var fullscreen by mutableStateOf(false)
        private set

    fun setExpanded(expanded: Boolean) {
        if (!expanded) return exit()
        if (fullscreen) return
        orientation = activity.requestedOrientation
        behavior = bars.systemBarsBehavior
        fullscreen = true
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    fun exit() {
        if (!fullscreen) return
        fullscreen = false
        bars.show(WindowInsetsCompat.Type.systemBars())
        bars.systemBarsBehavior = behavior
        activity.requestedOrientation = orientation
    }
}
