package io.github.leaandroo.downloadany.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class DownloadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                DownloadEngine.cancelDownload()
                stopServiceCleanly()
                return START_NOT_STICKY
            }

            ACTION_STOP -> {
                stopServiceCleanly()
                return START_NOT_STICKY
            }
        }

        val initialNotification = buildNotification(DownloadEngine.state.value)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, initialNotification, serviceType)

        startObservingEngine()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startObservingEngine() {
        if (observerJob?.isActive == true) return
        val manager = getSystemService(NotificationManager::class.java)
        observerJob = serviceScope.launch {
            var seenRunning = false
            DownloadEngine.state.collectLatest { engineState ->
                when (engineState.downloadStatus) {
                    is DownloadStatus.Running -> {
                        seenRunning = true
                        manager?.notify(NOTIFICATION_ID, buildNotification(engineState))
                    }

                    is DownloadStatus.Success,
                    is DownloadStatus.PendingStickerTrim,
                    is DownloadStatus.Error,
                    -> {
                        stopServiceCleanly()
                    }

                    is DownloadStatus.Idle -> {
                        if (seenRunning) {
                            stopServiceCleanly()
                        }
                    }
                }
            }
        }
    }

    private fun stopServiceCleanly() {
        observerJob?.cancel()
        observerJob = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(engineState: DownloadEngineState): Notification {
        val stage = engineState.currentStage
        val showDeterminate = stage.isDeterminate && engineState.progressPercent > 0f
        val pct = engineState.progressPercent.roundToInt().coerceIn(0, 100)
        val title = stage.title.ifBlank { "Descargando..." }
        val contentText = when {
            showDeterminate && engineState.progressEtaSeconds > 0L ->
                "$pct% · ~${formatEta(engineState.progressEtaSeconds)}"
            showDeterminate -> "$pct%"
            stage.detail.isNotBlank() -> stage.detail
            else -> engineState.progressLine.ifBlank { "Preparando descarga..." }
        }

        val cancelIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_CANCEL,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(100, pct, !showDeterminate)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancelar",
                cancelPendingIntent,
            )

        packageManager.getLaunchIntentForPackage(packageName)?.let { launchIntent ->
            val contentPendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_OPEN,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setContentIntent(contentPendingIntent)
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Descargas",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Progreso de descargas en curso"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "download_any_channel"
        private const val NOTIFICATION_ID = 1001
        private const val REQUEST_CODE_CANCEL = 2001
        private const val REQUEST_CODE_OPEN = 2002

        const val ACTION_START = "io.github.leaandroo.downloadany.action.START"
        const val ACTION_CANCEL = "io.github.leaandroo.downloadany.action.CANCEL"
        const val ACTION_STOP = "io.github.leaandroo.downloadany.action.STOP"

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, DownloadForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(appContext, intent)
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, DownloadForegroundService::class.java)
            appContext.stopService(intent)
        }
    }
}
