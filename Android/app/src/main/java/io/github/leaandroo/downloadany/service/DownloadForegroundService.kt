package io.github.leaandroo.downloadany.service

import android.app.ForegroundServiceStartNotAllowedException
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
import android.util.Log
import androidx.annotation.RequiresApi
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
    private var lastStartId: Int? = null

    override fun onCreate() {
        super.onCreate()
        lifecycleController.onServiceCreated()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val command = parseForegroundServiceCommand(intent?.action)
        lifecycleController.handleStartCommand(
            command = command,
            promoteForeground = { promoteToForeground(buildNotification(DownloadEngine.state.value)) },
            cancelDownload = { DownloadEngine.cancelDownload() },
            stopForegroundAndSelf = { stopServiceCleanly(startId) },
            startObserving = { startObservingEngine() },
        )
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(
            TAG,
            "Foreground service timeout reached (startId=$startId, fgsType=$fgsType); cancelling active download and stopping service.",
        )
        lifecycleController.handleTimeout(
            cancelDownload = { DownloadEngine.cancelDownload(reason = FOREGROUND_TIMEOUT_CANCEL_REASON) },
            stopForegroundAndSelf = { stopServiceCleanly(startId = null) },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observerJob?.cancel()
        observerJob = null
        serviceScope.cancel()
        lifecycleController.onServiceDestroyed()
        super.onDestroy()
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException while promoting download service to foreground", e)
            false
        } catch (e: IllegalStateException) {
            if (isForegroundServiceStartNotAllowed(e)) {
                Log.w(TAG, "OS disallowed promoting download service to foreground", e)
            } else {
                Log.w(TAG, "IllegalStateException while promoting download service to foreground", e)
            }
            false
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unexpected runtime failure promoting download service to foreground", e)
            false
        }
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
                        if (lifecycleController.isCurrentlyForeground) {
                            runCatching {
                                manager?.notify(NOTIFICATION_ID, buildNotification(engineState))
                            }.onFailure { err ->
                                Log.w(TAG, "Failed to update download notification", err)
                            }
                        }
                    }

                    is DownloadStatus.Success,
                    is DownloadStatus.PendingStickerTrim,
                    is DownloadStatus.Error,
                    -> {
                        if (lifecycleController.canStopFromObserver() && !DownloadEngine.hasActiveDownload()) {
                            lifecycleController.onStoppingSelf()
                            stopServiceCleanly(lastStartId)
                        }
                    }

                    is DownloadStatus.Idle -> {
                        if (
                            (seenRunning || !DownloadEngine.hasActiveDownload()) &&
                            lifecycleController.canStopFromObserver()
                        ) {
                            lifecycleController.onStoppingSelf()
                            stopServiceCleanly(lastStartId)
                        }
                    }
                }
            }
        }
    }

    private fun stopServiceCleanly(startId: Int? = null) {
        observerJob?.cancel()
        observerJob = null
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }.onFailure { err ->
            Log.w(TAG, "stopForeground failed while stopping download service", err)
        }
        if (startId != null) {
            stopSelf(startId)
        } else {
            stopSelf()
        }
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
        private const val TAG = "DownloadForegroundSvc"
        const val CHANNEL_ID = "download_any_channel"
        private const val NOTIFICATION_ID = 1001
        private const val REQUEST_CODE_CANCEL = 2001
        private const val REQUEST_CODE_OPEN = 2002

        const val ACTION_START = FOREGROUND_ACTION_START
        const val ACTION_CANCEL = FOREGROUND_ACTION_CANCEL
        const val ACTION_STOP = FOREGROUND_ACTION_STOP

        internal val lifecycleController = ForegroundServiceLifecycleController()

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, DownloadForegroundService::class.java).apply {
                action = ACTION_START
            }
            val generation = lifecycleController.requestStart()
            try {
                ContextCompat.startForegroundService(appContext, intent)
            } catch (e: SecurityException) {
                lifecycleController.onStartDispatchFailed(generation)
                Log.w(TAG, "SecurityException while starting download foreground service", e)
            } catch (e: IllegalStateException) {
                lifecycleController.onStartDispatchFailed(generation)
                if (isForegroundServiceStartNotAllowed(e)) {
                    Log.w(TAG, "OS disallowed starting download foreground service", e)
                } else {
                    Log.w(TAG, "IllegalStateException while starting download foreground service", e)
                }
            } catch (e: RuntimeException) {
                lifecycleController.onStartDispatchFailed(generation)
                Log.w(TAG, "Unexpected runtime failure starting download foreground service", e)
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            when (lifecycleController.requestStop()) {
                StopRequestDecision.NO_OP,
                StopRequestDecision.DEFER_UNTIL_PROMOTED,
                -> Unit

                StopRequestDecision.STOP_SERVICE_NOW -> {
                    val intent = Intent(appContext, DownloadForegroundService::class.java)
                    val stopped = runCatching {
                        appContext.stopService(intent)
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to stop download foreground service", err)
                    }.getOrDefault(false)
                    if (!stopped) {
                        lifecycleController.onServiceDestroyed()
                    }
                }
            }
        }

        private fun isForegroundServiceStartNotAllowed(throwable: Throwable): Boolean {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                Api31Helper.isForegroundServiceStartNotAllowed(throwable)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31Helper {
        fun isForegroundServiceStartNotAllowed(throwable: Throwable): Boolean {
            return throwable is ForegroundServiceStartNotAllowedException
        }
    }
}
