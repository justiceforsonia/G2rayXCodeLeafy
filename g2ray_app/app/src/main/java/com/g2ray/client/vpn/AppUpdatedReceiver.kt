package com.g2ray.client.vpn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.g2ray.client.G2RayApplication
import com.g2ray.client.MainActivity
import com.g2ray.client.R

/**
 * Android ends the VPN when it installs a new version of the app, and starts it again only with "Always-on VPN".
 * Without that, all apps would go on with the phone's real address, and nobody would notice.
 */
class AppUpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? G2RayApplication ?: return
        connectAgain(app) { ContextCompat.startForegroundService(app, it) }
    }

    internal fun connectAgain(app: G2RayApplication, start: (Intent) -> Unit) {
        // Only a clear "yes": a VPN that was never set up would block the Internet. "Disconnect" leaves a "no".
        val wasConnected = runCatching {
            app.secureStore.getString(G2RayVpnService.PREF_DESIRED_CONNECTED, null)
        }.getOrNull() == "true"
        // Android asks for consent again once another VPN app has taken over. That one stays.
        if (!wasConnected || runCatching { VpnService.prepare(app) }.getOrElse { return } != null) return
        try {
            start(Intent(app, G2RayVpnService::class.java).setAction(G2RayVpnService.ACTION_RESTORE))
        } catch (error: RuntimeException) {
            Log.w("G2RayAppUpdated", "VPN start refused: ${error.javaClass.simpleName}")
            tellThatTheVpnIsOff(app)
        }
    }

    private fun tellThatTheVpnIsOff(app: Context) {
        val manager = app.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "VPN off after an app update", NotificationManager.IMPORTANCE_HIGH))
        manager.notify(NOTIFICATION_ID, NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle("The VPN is off")
            .setContentText("Android did not start it again after the app update. Apps use your real address. Tap to connect.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(app, 4, Intent(app, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build())
    }

    private companion object {
        const val CHANNEL = "g2ray_vpn_off"
        const val NOTIFICATION_ID = 4203
    }
}
