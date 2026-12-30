package com.g2ray.client.vpn

import android.app.ActivityManager
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.g2ray.client.G2RayApplication
import com.g2ray.client.MainActivity
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.parser.VlessUriParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Opt-in: keeps the VPN up through a private lab server while the computer records every packet
 * at the emulator's network card. See scripts/leak-lab/README.md.
 */
@RunWith(AndroidJUnit4::class)
class LeakLabDeviceTest {
    @Test
    fun holdVpnThroughLabServer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires opt-in leakLab=true", args.getString("leakLab") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        assertNull("Allow the VPN for this app first", VpnService.prepare(context))
        trustLabCertificate(context, decode(requireNotNull(args.getString("labCa"))))
        val link = decode(requireNotNull(args.getString("labLink")))
        val holdMs = (args.getString("holdSeconds") ?: "60").toLong() * 1_000L
        // Leaves the lab server selected, for starts by Android itself (reboot, always-on).
        val keep = args.getString("keepSelected") == "true"
        val profile = VlessUriParser.parse(link).getOrThrow()

        val repository = context.accountRepository
        val selection = repository.activeSelection.value
        val account = repository.addAccount("leak lab", "", null)
        try {
            val saved = repository.importProfile(account.id, "leak lab", profile.rawUri, profile)
            repository.selectAccount(account.id)
            repository.selectProfile(saved.id)
            val asked = SystemClock.elapsedRealtime()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    ContextCompat.startForegroundService(activity, Intent(activity, G2RayVpnService::class.java).apply {
                        action = G2RayVpnService.ACTION_START
                        putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, profile.rawUri)
                        putExtra(G2RayVpnService.EXTRA_ACCOUNT_ID, account.id)
                        args.getString("engine")?.let { putExtra(G2RayVpnService.EXTRA_VPN_ENGINE_MODE, it) }
                    })
                }
                withTimeout(60_000L) {
                    VpnStateRepository.state.first { it.tunnelState == TunnelState.Connected && it.tunnelVerified }
                }
                report("lab=connected after_ms=${SystemClock.elapsedRealtime() - asked} " +
                    "blocking=${VpnStateRepository.state.value.blockConnectionsWithoutVpn}")
                args.getString("meta")?.split(',')?.forEach { askMetaAi(context, it) }
                val end = SystemClock.elapsedRealtime() + holdMs
                var last: TunnelState? = null
                while (SystemClock.elapsedRealtime() < end) {
                    val state = VpnStateRepository.state.value.tunnelState
                    if (state != last) report("lab=state value=$state")
                    last = state
                    delay(100L)
                }
            }
        } finally {
            report("lab=stop asked at_ms=${System.currentTimeMillis()}")
            if (!keep) context.startService(Intent(context, G2RayVpnService::class.java).setAction(G2RayVpnService.ACTION_STOP))
            if (!keep) {
                withTimeout(20_000L) { while (SocketProtector.vpnService != null) delay(50L) }
                report("lab=stopped at_ms=${System.currentTimeMillis()}")
                selection.accountId?.let(repository::selectAccount)
                selection.profileId?.let(repository::selectProfile)
                repository.deleteAccount(account.id)
            }
        }
    }

    /** The browser process: does it answer, does it end with the VPN, and does the VPN outlive it? */
    private suspend fun askMetaAi(context: G2RayApplication, mode: String) = coroutineScope {
        fun probe() = context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .firstOrNull { it.processName.endsWith(":probe") }?.pid
        val asked = SystemClock.elapsedRealtime()
        val answer = async {
            // Pages like Meta's: the refusal comes in a later part, after "allowed".
            val page = "data:text/html,<script>var a='{\\\"isAllowed\\\":true}';" + when (mode) {
                "allowed" -> "</script>"
                "late" -> "setTimeout(function(){document.body.innerHTML='ECTO_GEO_'%2B'REFUSAL'},1200)</script><body>"
                else -> ""
            }
            if (mode in setOf("crash", "allowed", "late")) withContext(Dispatchers.Main) {
                MetaAiCheck.open(context, if (mode == "crash") "chrome://crash" else page)
            } else MetaAiCheck.run(context, VpnStateRepository.state.map { it.tunnelState })
        }
        if (mode == "stop" || mode == "kill") {
            while (probe() == null) delay(20L)
            delay(2_500L)
            report("lab=meta mode=$mode now at_ms=${System.currentTimeMillis()}")
            if (mode == "kill") Process.killProcess(requireNotNull(probe()))
            else context.startService(Intent(context, G2RayVpnService::class.java).setAction(G2RayVpnService.ACTION_STOP))
        }
        val acted = SystemClock.elapsedRealtime()
        val result = answer.await()
        report("lab=meta mode=$mode answer=$result after_ms=${SystemClock.elapsedRealtime() - asked} " +
            "since_action_ms=${SystemClock.elapsedRealtime() - acted}")
        delay(1_500L)
        assertNull("The browser process is still there", probe())
        if (mode != "stop") assertEquals(TunnelState.Connected, VpnStateRepository.state.value.tunnelState)
    }

    /** Only this process trusts the lab certificate, through the core's own environment. */
    private fun trustLabCertificate(context: G2RayApplication, pem: String) {
        val file = File(context.filesDir, "leak-lab-ca.pem").apply { writeText(pem) }
        val bridge = ReflectionXrayBridge()
        val config = JSONObject("""{"log":{"loglevel":"none"},"outbounds":[{"protocol":"blackhole"}]}""")
            .put("env", JSONObject().put("SSL_CERT_FILE", file.absolutePath))
        val started = bridge.runFromJson(bridge.newRunFromJsonRequest(context.filesDir.absolutePath, config.toString()))
        assertTrue("The core refused the lab environment: $started", started.success)
        assertTrue(bridge.stop().success)
    }

    private fun decode(value: String) = String(Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)

    private fun report(line: String) = InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
        putString("stream", "\n$line")
    })
}
