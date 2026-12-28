package com.g2ray.client.update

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.g2ray.client.G2RayApplication
import com.g2ray.client.MainActivity
import com.g2ray.client.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps the app alive during an update, which takes minutes, and shows how far it is. */
class CodespaceUpdateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val updater get() = (application as G2RayApplication).codespaceUpdater
    private var watcher: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Codespace updates", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, PROGRESS_ID, progress(updater.state.value),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        if (intent?.action == ACTION_CANCEL) updater.cancel()
        if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "g2ray:codespace-update").apply { acquire(LONGEST_MS) }
        if (watcher == null) watcher = scope.launch {
            updater.state.collect { state ->
                if (state.running) notify(PROGRESS_ID, progress(state)) else {
                    if (state.accounts.isNotEmpty()) notify(RESULT_ID, result(state))
                    ServiceCompat.stopForeground(this@CodespaceUpdateService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        updater.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun notify(id: Int, notification: Notification) =
        getSystemService(NotificationManager::class.java).notify(id, notification)

    private fun builder(title: String, text: String) = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_vpn_notification)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PENDING_FLAGS))

    private fun progress(state: UpdateRun): Notification {
        val total = state.accounts.size
        val busy = state.accounts.values.filter { it.step == UpdateStep.Working }.joinToString("\n") { "${it.title}: ${it.message}" }
        return builder("Updating Codespaces: ${state.finished} of $total done", busy.ifEmpty { "Preparing" })
            .setOngoing(true)
            .setProgress(total, state.finished, state.finished == 0)
            .addAction(0, "Cancel", PendingIntent.getService(this, 3,
                Intent(this, CodespaceUpdateService::class.java).setAction(ACTION_CANCEL), PENDING_FLAGS))
            .build()
    }

    private fun result(state: UpdateRun): Notification {
        val failed = state.accounts.values.filter { it.step == UpdateStep.Failed }
        val text = "${state.accounts.size - failed.size} on the newest version" +
            if (failed.isEmpty()) "." else ", ${failed.size} not: ${failed.joinToString { it.title }}."
        return builder("Codespace update finished", text).setAutoCancel(true).build()
    }

    companion object {
        private const val ACTION_CANCEL = "com.g2ray.client.CANCEL_UPDATE"
        private const val CHANNEL = "g2ray_updates"
        private const val PROGRESS_ID = 4201
        private const val RESULT_ID = 4202
        private const val LONGEST_MS = 3 * 60 * 60_000L
        private const val PENDING_FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        /** Call it while the app is open and only after the update was started. */
        fun show(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, CodespaceUpdateService::class.java))
    }
}
