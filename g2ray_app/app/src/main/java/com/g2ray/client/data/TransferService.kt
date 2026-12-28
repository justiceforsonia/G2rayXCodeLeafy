package com.g2ray.client.data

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
import com.g2ray.client.G2RayApplication
import com.g2ray.client.MainActivity
import com.g2ray.client.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android pauses apps in the background, but the sender is in the background as soon as the other
 * G2Ray is opened. This keeps it running and shows the code there, where it has to be typed.
 */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sender get() = (application as G2RayApplication).directSender
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Transfer to another G2Ray", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, ID, notification(sender.offer.value),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        if (intent?.action == ACTION_STOP) sender.close()
        if (watcher == null) watcher = scope.launch {
            sender.offer.collect { offer ->
                if (offer != null) getSystemService(NotificationManager::class.java).notify(ID, notification(offer)) else {
                    ServiceCompat.stopForeground(this@TransferService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) = sender.close()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(offer: TransferOffer?): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_vpn_notification)
        .setContentTitle(when {
            offer == null -> "Transfer closed"
            offer.sent > 0 -> "Sent to another G2Ray"
            else -> "Transfer code ${offer.code}"
        })
        .setContentText("In the other G2Ray tap Receive and type ${offer?.code.orEmpty()}.")
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PENDING_FLAGS))
        .addAction(0, "Stop", PendingIntent.getService(this, 5,
            Intent(this, TransferService::class.java).setAction(ACTION_STOP), PENDING_FLAGS))
        .build()

    companion object {
        private const val ACTION_STOP = "com.g2ray.client.STOP_TRANSFER"
        private const val CHANNEL = "g2ray_transfer"
        private const val ID = 4203
        private const val PENDING_FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        /** Call it while the app is open and only after the offer was opened. */
        fun show(context: Context) = ContextCompat.startForegroundService(context, Intent(context, TransferService::class.java))
    }
}
