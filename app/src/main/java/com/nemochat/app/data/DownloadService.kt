package com.nemochat.app.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.nemochat.app.App
import com.nemochat.app.MainActivity
import android.app.PendingIntent
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Servicio en primer plano: solo muestra el progreso y evita que Android mate el proceso
 * mientras se descarga. La lógica de descarga vive en [ModelManager].
 */
class DownloadService : Service() {
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Descarga del modelo", NotificationManager.IMPORTANCE_LOW))

        try {
            val n = build("Preparando descarga…", 0, true)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, n)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }

        val app = application as App
        job?.cancel()
        job = app.appScope.launch {
            app.models.download.collect { st ->
                when (st) {
                    is DownloadState.Resolving -> nm.notify(ID, build("Buscando el modelo…", 0, true))
                    is DownloadState.Importing -> nm.notify(ID, build("Importando modelo…", 0, true))
                    is DownloadState.Downloading -> {
                        val pct = if (st.total > 0) (st.done * 100 / st.total).toInt() else 0
                        val txt = if (st.retry > 0) "Reintentando (${st.retry})…"
                        else "$pct %  ·  ${formatBytes(st.done)} / ${formatBytes(st.total)}  ·  ${formatBytes(st.bytesPerSec)}/s"
                        nm.notify(ID, build(txt, pct, st.total <= 0))
                    }
                    else -> { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun build(text: String, progress: Int, indeterminate: Boolean): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Descargando modelo")
            .setContentText(text)
            .setProgress(100, progress, indeterminate)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(pi)
            .build()
    }

    /** Android 15: los servicios dataSync tienen un límite de 6 h; hay que detenerse o el sistema cierra la app. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { job?.cancel(); super.onDestroy() }

    private companion object { const val CHANNEL = "download"; const val ID = 1 }
}
