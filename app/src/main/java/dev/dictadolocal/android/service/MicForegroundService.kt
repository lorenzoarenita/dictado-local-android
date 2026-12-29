package dev.dictadolocal.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servicio en primer plano efímero (solo activo mientras el micrófono está capturando).
 * Requerido por Android 14+ para acceso al micrófono desde segundo plano.
 * En reposo se detiene completamente: cero notificación persistente.
 */
class MicForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            activeOrPending.set(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val label = intent?.getStringExtra(EXTRA_STATUS) ?: "Grabando dictado"
        ensureChannel()
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Dictado local")
            .setContentText(label)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            activeOrPending.set(true)
        } catch (err: Exception) {
            Log.w(TAG, "No se pudo promocionar MicForegroundService a primer plano", err)
            activeOrPending.set(false)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeOrPending.set(false)
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Dictado activo",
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
        private const val TAG = "MicForegroundService"
        private const val CHANNEL_ID = "dictado_active_mic"
        private const val NOTIFICATION_ID = 4102
        private const val ACTION_STOP = "dev.dictadolocal.android.MIC_STOP"
        private const val EXTRA_STATUS = "status"
        private val activeOrPending = AtomicBoolean(false)

        fun start(context: Context, status: String) {
            val intent = Intent(context, MicForegroundService::class.java).putExtra(EXTRA_STATUS, status)
            try {
                activeOrPending.set(true)
                context.startForegroundService(intent)
            } catch (err: Exception) {
                activeOrPending.set(false)
                Log.w(TAG, "startForegroundService rechazado", err)
            }
        }

        fun stop(context: Context) {
            if (!activeOrPending.getAndSet(false)) return
            val intent = Intent(context, MicForegroundService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (_: Exception) {
                try { context.stopService(Intent(context, MicForegroundService::class.java)) } catch (_: Exception) {}
            }
        }
    }
}
