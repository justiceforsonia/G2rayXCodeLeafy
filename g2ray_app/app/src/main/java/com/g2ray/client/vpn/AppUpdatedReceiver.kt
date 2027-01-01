package com.g2ray.client.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import androidx.core.content.ContextCompat
import com.g2ray.client.G2RayApplication

/**
 * Android ends the VPN when it installs a new version of the app, and starts it again only with "Always-on VPN".
 * Without that, all apps would go on with the phone's real address, and nobody would notice.
 */
class AppUpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? G2RayApplication ?: return
        // Only a clear "yes": a VPN that was never set up would block the Internet. "Disconnect" leaves a "no".
        val wasConnected = runCatching {
            app.secureStore.getString(G2RayVpnService.PREF_DESIRED_CONNECTED, null)
        }.getOrNull() == "true"
        // Android asks for consent again once another VPN app has taken over. That one stays.
        if (!wasConnected || runCatching { VpnService.prepare(app) }.getOrElse { return } != null) return
        try {
            ContextCompat.startForegroundService(app,
                Intent(app, G2RayVpnService::class.java).setAction(G2RayVpnService.ACTION_RESTORE))
        } catch (error: IllegalStateException) {
            Log.w("G2RayAppUpdated", "VPN start refused: ${error.javaClass.simpleName}")
        }
    }
}
