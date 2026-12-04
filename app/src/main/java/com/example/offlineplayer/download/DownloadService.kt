package com.example.offlineplayer.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.offlineplayer.OfflinePlayerApp
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/** Канал уведомлений о загрузках: тихий, потому что это фон, а не новость. */
private const val CHANNEL_ID = "downloads"
private const val CHANNEL_NAME = "Загрузки"
private const val NOTIFICATION_ID = 1

/**
 * Держит процесс живым, пока очередь качает, и показывает прогресс в шторке.
 *
 * Логики загрузки здесь нет: сервис только подписан на [MediaDownloads.active]. Запускает его
 * очередь (onWork в графе приложения), а останавливается он сам, когда у очереди кончилась
 * работа. Очередь наполняется нажатием в списке или сохранением карточки — то есть всегда при
 * открытом приложении. Это важно: запускать foreground service из фона Android запрещает.
 *
 * Компонент:
 * - Вход: startForegroundService/stopService от очереди.
 * - Выход: уведомление с названием ролика и процентами.
 * - Конфигурация: нет.
 * - Зависимости: [MediaDownloads] из графа приложения.
 */
class DownloadService : Service() {

    private val log = LoggerFactory.getLogger(DownloadService::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val downloads by lazy { (application as OfflinePlayerApp).graph.downloads }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    // Повторный startForegroundService приходит на тот же экземпляр: подписка нужна одна.
    private var watching = false

    // Номер последней команды запуска: по нему и останавливаемся. Если пока мы собирались
    // уходить, очередь попросила сервис снова, номер уже другой — и система нас не остановит.
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null    // привязываться не к чему

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                description = "Прогресс скачивания роликов"
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // Уведомление обязано появиться в первые секунды после запуска, иначе система снимет
        // сервис. Поэтому сначала заготовка, а название подставим, когда загрузка его сообщит.
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(downloads.active.value),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } catch (e: RuntimeException) {
            // Система вправе отказать: приложение ушло в фон, пока сервис стартовал, или
            // кончилось дневное время dataSync. Загрузка продолжится без защиты, пока
            // приложение на экране, — это лучше, чем падение.
            log.warn("the system did not allow the foreground service", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            scope.launch(CoroutineName("download-notification")) {
                downloads.active.collect { active -> notifications.notify(NOTIFICATION_ID, notification(active)) }
            }
            scope.launch(CoroutineName("download-service-life")) {
                // Останавливаемся сами, а не по команде снаружи: та могла бы прийти раньше,
                // чем мы показали уведомление, и система убила бы приложение за это.
                downloads.busy.collect { busy -> if (!busy) stopSelf(lastStartId) }
            }
        }
        // Воскрешать сервис после смерти процесса незачем: очередь попросит его сама,
        // когда пользователь вернётся и нажмёт загрузку.
        return START_NOT_STICKY
    }

    /**
     * Android 15 не даёт сервису типа dataSync работать больше шести часов в сутки.
     * Останавливаем загрузку сами: иначе система убьёт всё приложение.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        log.warn("foreground service ran out of its daily time")
        // Останавливаем всю очередь, а не только текущую загрузку: иначе следом начнётся
        // следующая, уже без защиты сервиса, и система прибьёт приложение целиком.
        downloads.stopAll()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(active: ActiveDownload?): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            // Иначе Android откладывает показ на десяток секунд, и загрузка выглядит незаметной.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentTitle(active?.title ?: "Готовим загрузку")
            .setContentText(active?.let { "${it.percent}%" })
            .setProgress(100, active?.percent ?: 0, active == null)
            .setOngoing(true)
            .setSilent(true)
            .build()
}
