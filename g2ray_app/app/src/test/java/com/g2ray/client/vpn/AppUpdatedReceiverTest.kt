package com.g2ray.client.vpn

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import com.g2ray.client.G2RayApplication
import com.g2ray.client.data.EncryptedPrefsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVpnService
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.S], application = G2RayApplication::class)
class AppUpdatedReceiverTest {
    private val app = RuntimeEnvironment.getApplication() as G2RayApplication
    private val store = EncryptedPrefsStore { app.getSharedPreferences("app-updated-fixture", Context.MODE_PRIVATE) }

    @Before
    fun useAnEmptyStore() {
        G2RayApplication::class.java.getDeclaredField("secureStore\$delegate")
            .apply { isAccessible = true }.set(app, lazyOf(store))
        ShadowVpnService.setPrepareResult(null)
    }

    @After
    fun reset() = ShadowVpnService.setPrepareResult(null)

    private fun startedAfter(action: String): Intent? {
        AppUpdatedReceiver().onReceive(app, Intent(action))
        return shadowOf(app).nextStartedService
    }

    @Test
    fun aConnectedVpnComesBackAfterAnUpdate() {
        store.putString("vpn_desired_connected", "true")
        val started = startedAfter(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertEquals(G2RayVpnService.ACTION_RESTORE, started?.action)
        assertEquals(ComponentName(app, G2RayVpnService::class.java), started?.component)
        assertNull("once is enough", shadowOf(app).nextStartedService)
        assertNull(startedAfter(Intent.ACTION_BOOT_COMPLETED))
    }

    @Test
    fun nobodyIsConnectedWhoDidNotWantIt() {
        // Never connected: the service itself would take that for a yes and block the Internet without a profile.
        assertNull(startedAfter(Intent.ACTION_MY_PACKAGE_REPLACED))
        store.putString("vpn_desired_connected", "false")
        assertNull(startedAfter(Intent.ACTION_MY_PACKAGE_REPLACED))
    }

    @Test
    fun theVpnOfAnotherAppIsLeftAlone() {
        store.putString("vpn_desired_connected", "true")
        ShadowVpnService.setPrepareResult(Intent(VpnService.SERVICE_INTERFACE))
        assertNull(startedAfter(Intent.ACTION_MY_PACKAGE_REPLACED))
    }

    @Test
    fun aRefusedStartIsNotKeptSilent() {
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        store.putString("vpn_desired_connected", "true")
        AppUpdatedReceiver().connectAgain(app) { }
        assertEquals(0, notifications.size())
        for (refusal in listOf(IllegalStateException("background"), SecurityException("restricted"))) {
            AppUpdatedReceiver().connectAgain(app) { throw refusal }
            val shown = shadowOf(notifications.allNotifications.single())
            assertTrue(shown.contentText.toString(), "real address" in shown.contentText)
            app.getSystemService(NotificationManager::class.java).cancelAll()
        }
    }

    @Test
    fun androidIsToldAboutTheReceiver() {
        val receivers = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml")).getElementsByTagName("receiver")
        val receiver = (0 until receivers.length).map { receivers.item(it) as Element }
            .single { it.getAttribute("android:name") == ".vpn.AppUpdatedReceiver" }
        val action = receiver.getElementsByTagName("action").item(0) as Element
        assertEquals(Intent.ACTION_MY_PACKAGE_REPLACED, action.getAttribute("android:name"))
        assertEquals("false", receiver.getAttribute("android:exported"))
    }
}
