package com.example.offlineplayer

import android.app.Application
import android.content.pm.ApplicationInfo
import com.example.offlineplayer.di.AppGraph
import kotlinx.coroutines.DEBUG_PROPERTY_NAME
import kotlinx.coroutines.DEBUG_PROPERTY_VALUE_ON

/** Точка входа графа: живёт столько же, сколько процесс, поэтому репозиторий переживает поворот экрана. */
class OfflinePlayerApp : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }

    override fun onCreate() {
        super.onCreate()
        // В отладочной сборке имя корутины попадает в имя потока, а значит и в лог:
        // "[DefaultDispatcher-worker-1 @refresh-library#5]" вместо безымянного потока.
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            System.setProperty(DEBUG_PROPERTY_NAME, DEBUG_PROPERTY_VALUE_ON)
        }
    }
}
