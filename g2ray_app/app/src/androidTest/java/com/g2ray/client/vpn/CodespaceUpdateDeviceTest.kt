package com.g2ray.client.vpn

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.g2ray.client.G2RayApplication
import com.g2ray.client.update.UpdateStep
import com.g2ray.client.update.UpdateTarget
import java.net.Socket
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Really updates one Codespace, with everything the app itself uses. Runs only with -e updatePort N:
 * there the computer hands over {"token","codespace"} once (adb reverse), so that neither gets into
 * a command line, a file or the log.
 */
@RunWith(AndroidJUnit4::class)
class CodespaceUpdateDeviceTest {
    @Test
    fun oneCodespaceIsBroughtToTheNewestVersion() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("updatePort")?.toIntOrNull()
        assumeTrue("Supply updatePort for a real update", port != null)
        val account = JSONObject(Socket("127.0.0.1", port!!).use { it.getInputStream().bufferedReader().readText() })
        val updater = ApplicationProvider.getApplicationContext<G2RayApplication>().codespaceUpdater
        assertTrue(updater.start(listOf(
            UpdateTarget("test", "Test", account.getString("codespace"), account.getString("token"))), recheck = true))
        var shown = ""
        withTimeout(40 * 60_000L) {
            while (updater.state.value.running) {
                val now = updater.state.value.accounts["test"]?.message.orEmpty()
                if (now != shown) Log.i("G2RayUpdateTest", now)
                shown = now
                delay(200)
            }
        }
        val end = updater.state.value
        Log.i("G2RayUpdateTest", end.error ?: end.accounts.getValue("test").message)
        assertEquals(end.toString(), UpdateStep.Done, end.accounts["test"]?.step)
    }
}
