package dev.dictadolocal.android.service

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
import dev.dictadolocal.android.core.ParakeetModelManager
import dev.dictadolocal.android.core.ParakeetModelManager.DownloadPhase
import dev.dictadolocal.android.core.ParakeetModelManager.DownloadState
import dev.dictadolocal.android.ui.MainActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servicio en primer plano para descargar e instalar Parakeet v3 en segundo plano
 * con notificación persistente de progreso (%) y barra de progreso nativa.
 */
class ParakeetDownloadService : Service() {

    private val serviceLock = Any()
    private var cancelFlag: AtomicBoolean? = null
    private var workerThread: Thread? = null
    private var latestStartId: Int = -1
    private var lastNotifyMs: Long = 0L
    private var lastNotifyPct: Int = -1
    private var lastNotifyPhase: DownloadPhase? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            val hasWorker: Boolean
            synchronized(serviceLock) {
                latestStartId = startId
                cancelFlag?.set(true)
                ParakeetModelManager.cancelActiveNetworkCall()
                workerThread?.interrupt()
                hasWorker = workerThread?.isAlive == true
            }
            if (!hasWorker) {
                serviceActive.set(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        ensureChannel()
        val initial = buildProgressNotification(
            DownloadState(phase = DownloadPhase.CONNECTING, message = "Conectando…")
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    initial,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, initial)
            }
            serviceActive.set(true)
        } catch (err: Exception) {
            Log.w(TAG, "No se pudo promocionar ParakeetDownloadService a primer plano", err)
            serviceActive.set(false)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        synchronized(serviceLock) {
            latestStartId = startId
            if (workerThread?.isAlive == true) {
                return START_NOT_STICKY
            }
            val cancel = AtomicBoolean(false)
            cancelFlag = cancel
            lastNotifyMs = 0L
            lastNotifyPct = -1
            lastNotifyPhase = null

            val thread = Thread({
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                try {
                    // Si un hilo residual de una instancia anterior aún está cerrando, esperar brevemente
                    val waitDeadline = System.currentTimeMillis() + 5_000L
                    while (ParakeetModelManager.isDownloading && !cancel.get() && !Thread.currentThread().isInterrupted) {
                        if (System.currentTimeMillis() >= waitDeadline) {
                            throw IllegalStateException("Otra descarga sigue cerrándose; reintenta")
                        }
                        Thread.sleep(50L)
                    }
                    if (cancel.get() || Thread.currentThread().isInterrupted) {
                        throw InterruptedException("Descarga cancelada")
                    }
                    ParakeetModelManager.install(applicationContext, cancel) { state ->
                        val now = System.currentTimeMillis()
                        val phaseChanged = state.phase != lastNotifyPhase
                        val pctChanged = state.percent != lastNotifyPct
                        if (phaseChanged || (pctChanged && (now - lastNotifyMs) >= 400L)) {
                            lastNotifyMs = now
                            lastNotifyPct = state.percent
                            lastNotifyPhase = state.phase
                            nm.notify(NOTIFICATION_ID, buildProgressNotification(state))
                        }
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    nm.notify(DONE_NOTIFICATION_ID, buildDoneNotification())
                } catch (_: InterruptedException) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (err: Throwable) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    val msg = if (err is OutOfMemoryError) "Sin memoria suficiente" else (err.message ?: "Descarga interrumpida")
                    nm.notify(DONE_NOTIFICATION_ID, buildErrorNotification(msg))
                } finally {
                    val stopId: Int
                    synchronized(serviceLock) {
                        if (workerThread === Thread.currentThread()) {
                            cancelFlag = null
                            workerThread = null
                        }
                        stopId = latestStartId
                        serviceActive.set(false)
                    }
                    if (stopId > 0) stopSelf(stopId) else stopSelf()
                }
            }, "parakeet-download-svc")
            workerThread = thread
            thread.start()
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Timeout FGS dataSync alcanzado (startId=$startId, type=$fgsType)")
        synchronized(serviceLock) {
            cancelFlag?.set(true)
            ParakeetModelManager.cancelActiveNetworkCall()
            workerThread?.interrupt()
        }
        serviceActive.set(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        synchronized(serviceLock) {
            cancelFlag?.set(true)
            ParakeetModelManager.cancelActiveNetworkCall()
            workerThread?.interrupt()
        }
        serviceActive.set(false)
        super.onDestroy()
    }

    private fun openSettingsPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
        }
        return PendingIntent.getActivity(
            this,
            10,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelPendingIntent(): PendingIntent {
        val intent = Intent(this, ParakeetDownloadService::class.java).setAction(ACTION_CANCEL)
        return PendingIntent.getService(
            this,
            11,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildProgressNotification(state: DownloadState): Notification {
        val title = when (state.phase) {
            DownloadPhase.VERIFYING -> "Verificando Parakeet"
            DownloadPhase.EXTRACTING -> "Extrayendo Parakeet"
            else -> "Descargando Parakeet"
        }
        val indeterminate = state.phase != DownloadPhase.DOWNLOADING || state.totalBytes <= 0L
        val text = state.message.ifBlank {
            if (!indeterminate) "${state.percent} %" else "Conectando…"
        }
        val cancelAction = Notification.Action.Builder(
            null,
            "Cancelar",
            cancelPendingIntent()
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, state.percent.coerceIn(0, 100), indeterminate)
            .setContentIntent(openSettingsPendingIntent())
            .addAction(cancelAction)
            .build()
    }

    private fun buildDoneNotification(): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Parakeet instalado")
            .setContentText("Listo para dictar sin conexión")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(openSettingsPendingIntent())
            .build()
    }

    private fun buildErrorNotification(reason: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Descarga de Parakeet interrumpida")
            .setContentText(reason)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
            .setContentIntent(openSettingsPendingIntent())
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Descargas",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val TAG = "ParakeetDownloadSvc"
        private const val CHANNEL_ID = "dictado_downloads"
        private const val NOTIFICATION_ID = 4103
        private const val DONE_NOTIFICATION_ID = 4104
        private const val ACTION_START = "dev.dictadolocal.android.PARAKEET_START"
        private const val ACTION_CANCEL = "dev.dictadolocal.android.PARAKEET_CANCEL"
        private val serviceActive = AtomicBoolean(false)

        fun start(context: Context) {
            val intent = Intent(context, ParakeetDownloadService::class.java).setAction(ACTION_START)
            try {
                serviceActive.set(true)
                context.startForegroundService(intent)
            } catch (err: Exception) {
                serviceActive.set(false)
                Log.w(TAG, "No se pudo iniciar ParakeetDownloadService", err)
            }
        }

        fun cancel(context: Context) {
            ParakeetModelManager.cancelActiveNetworkCall()
            if (!serviceActive.get() && !ParakeetModelManager.isDownloading) return
            val intent = Intent(context, ParakeetDownloadService::class.java).setAction(ACTION_CANCEL)
            try {
                context.startService(intent)
            } catch (_: Exception) {}
        }
    }
}
