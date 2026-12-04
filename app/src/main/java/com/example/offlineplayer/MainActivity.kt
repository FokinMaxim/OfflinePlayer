package com.example.offlineplayer

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.example.offlineplayer.navigation.OfflinePlayerNavHost
import com.example.offlineplayer.ui.theme.OfflinePlayerTheme

class MainActivity : ComponentActivity() {

    // Отказ не мешает качать: без разрешения не видно только уведомления о прогрессе.
    private val askForNotifications = registerForActivityResult(RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        askForNotificationsIfNeeded()
        val graph = (application as OfflinePlayerApp).graph
        setContent {
            OfflinePlayerTheme {
                OfflinePlayerNavHost(viewModelFactory = graph.viewModelFactory, modifier = Modifier.fillMaxSize())
            }
        }
    }

    /**
     * С Android 13 уведомления спрашивают у пользователя. Без разрешения foreground service
     * всё равно работает, но прогресс загрузки остаётся невидимым, поэтому спрашиваем сразу.
     */
    private fun askForNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
        if (granted != PackageManager.PERMISSION_GRANTED) {
            askForNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
