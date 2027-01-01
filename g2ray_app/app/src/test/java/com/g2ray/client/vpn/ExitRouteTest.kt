package com.g2ray.client.vpn

import android.content.ComponentName
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.g2ray.client.data.AccountRepositoryTest.InMemorySecureStore
import com.g2ray.client.model.TunnelState
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.update.CodespaceRemote
import com.g2ray.client.update.RemoteResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ExitRouteTest {
    private val host = "test-space-abc123-443.app.github.dev"
    private val profile = VlessUriParser.parse(
        "vless://11111111-2222-4333-8444-555555555555@203.0.113.10:443?encryption=none&security=tls&sni=$host" +
            "&type=xhttp&host=$host&path=%2F&mode=auto&alpn=h2#Test"
    ).getOrThrow()

    @Test
    fun onlyTheGroupThatXrayLeavesOutIsChangedAndOnlyForAServerThatIsSetUp() {
        assertEquals("11111111-2222-0001-8444-555555555555", CloudflareExit.mark(profile).uuid)
        assertEquals(profile.copy(uuid = "11111111-2222-0001-8444-555555555555"), CloudflareExit.mark(profile))
        // Xray also takes short names as IDs. They have no such group.
        assertEquals("my-name", CloudflareExit.mark(profile.copy(uuid = "my-name")).uuid)

        assertSame(profile, CloudflareExit.markIfReady(profile, emptySet()))
        assertSame(profile, CloudflareExit.markIfReady(profile, setOf("other-space-xyz789")))
        assertEquals("11111111-2222-0001-8444-555555555555",
            CloudflareExit.markIfReady(profile, setOf("other-space-xyz789", "test-space-abc123")).uuid)
    }

    @Test
    fun theMarkedIdReachesEveryRouteOfTheRunningConfig() {
        val marked = CloudflareExit.mark(profile)
        val config = JSONObject(XrayConfigBuilder.buildVpnConfig(
            marked, fallbackProfiles = listOf(CloudflareExit.mark(profile.copy(address = "203.0.113.11")))))
        val outbounds = config.getJSONArray("outbounds")
        val ids = (0 until outbounds.length()).map(outbounds::getJSONObject).filter { it.getString("protocol") == "vless" }
            .map { it.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getJSONArray("users").getJSONObject(0).getString("id") }
        assertEquals(List(2) { "11111111-2222-0001-8444-555555555555" }, ids)
    }

    @Test
    fun theChoiceAndTheReadyServersAreSaved() {
        val store = InMemorySecureStore()
        val preferences = VpnEnginePreferences(store)
        assertEquals(ExitRoute.Codespace, preferences.getExitRoute())
        assertEquals(emptySet<String>(), preferences.getCloudflareReady())
        preferences.setExitRoute(ExitRoute.Cloudflare)
        preferences.addCloudflareReady("Test-Space-abc123")
        preferences.addCloudflareReady("test-space-abc123")
        preferences.addCloudflareReady("other-space-xyz789")
        val saved = VpnEnginePreferences(store).readSettings()
        assertEquals(ExitRoute.Cloudflare, saved.exitRoute)
        assertEquals(setOf("test-space-abc123", "other-space-xyz789"), saved.cloudflareReady)
        val moved = InMemorySecureStore().also { it.putStrings(preferences.transferValues(saved)) }
        assertEquals(saved, VpnEnginePreferences(moved).readSettings())
    }

    @Test
    fun aPageCountsAsAcceptedOnlyWhenItIsCompleteAndNotRefused() {
        assertEquals(MetaAiAnswer.Accepted, MetaAiCheck.read("\"true,false,true\""))
        // Meta says "allowed" first and refuses in a later part of the same page.
        assertEquals(MetaAiAnswer.Refused, MetaAiCheck.read("\"true,true,true\""))
        assertEquals(MetaAiAnswer.Refused, MetaAiCheck.read("\"false,true,true\""))
        assertNull(MetaAiCheck.read("\"false,false,true\""))
        // A browser check, an error page or some other switch in it says nothing about the address.
        // Only the mark may: "refused" restarts servers.
        assertNull(MetaAiCheck.read("\"true,false,false\""))
        assertNull(MetaAiCheck.read("null"))
        assertNull(MetaAiCheck.read(null))
        assertTrue(MetaAiCheck.staysOnPage("www.meta.ai"))
        assertFalse(MetaAiCheck.staysOnPage("meta.ai.example.com"))
        assertFalse(MetaAiCheck.staysOnPage(null))
    }

    private val app = RuntimeEnvironment.getApplication()
    private val networks = app.getSystemService(ConnectivityManager::class.java)

    private fun capabilities(transport: Int): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(transport) }

    private fun use(transport: Int) =
        shadowOf(networks).setNetworkCapabilities(networks.activeNetwork, capabilities(transport))

    @Test
    fun withoutTheVpnTheAppAsksNobodyForAnAddress() = runTest {
        // Android never blocks the VPN app itself, so these questions would show the phone's own address.
        use(NetworkCapabilities.TRANSPORT_CELLULAR)
        assertNull(networks.activeVpn())
        assertNull(ExitManager.readAddress(app))
        val probe = Robolectric.buildService(MetaAiProbe::class.java).create().get()
        assertEquals(MetaAiAnswer.NoVpn, ask(probe.onBind(null)))
        assertNull("nothing may be opened", networks.boundNetworkForProcess)
        use(NetworkCapabilities.TRANSPORT_VPN)
        assertEquals(networks.activeNetwork, networks.activeVpn())
    }

    @Test
    fun theBrowserProcessIsTiedToTheVpnBeforeItOpensAnything() {
        use(NetworkCapabilities.TRANSPORT_VPN)
        val probe = Robolectric.buildService(MetaAiProbe::class.java).create().get()
        ask(probe.onBind(null))
        assertEquals(networks.activeVpn(), networks.boundNetworkForProcess)
        networks.bindProcessToNetwork(null)
    }

    private fun ask(probe: IBinder): MetaAiAnswer? {
        var answer: MetaAiAnswer? = null
        val replies = Messenger(Handler(Looper.getMainLooper()) { answer = MetaAiAnswer.entries[it.what]; true })
        Messenger(probe).send(Message.obtain().apply { replyTo = replies })
        shadowOf(Looper.getMainLooper()).idle()
        return answer
    }

    @Test
    fun theVpnProcessOnlyWaitsForTheBrowserAndLetsItGo() = runTest {
        for ((answer, state, expected) in listOf(
            Triple(MetaAiAnswer.Refused, TunnelState.Connected, MetaAiAnswer.Refused),
            Triple(null, TunnelState.Stopping, MetaAiAnswer.NoVpn),
            Triple(null, TunnelState.Error, MetaAiAnswer.NoVpn),
            // The browser crashed, or the phone needed its memory.
            Triple(null, null, MetaAiAnswer.Unclear)
        )) {
            val probe = Messenger(Handler(Looper.getMainLooper()) { question ->
                if (answer != null) question.replyTo.send(Message.obtain(null, answer.ordinal)); true
            })
            val name = ComponentName(app, MetaAiProbe::class.java)
            shadowOf(app).setComponentNameAndServiceForBindService(name, probe.binder)
            val states = MutableStateFlow(TunnelState.Connected)
            var seen: MetaAiAnswer? = null
            backgroundScope.launch { seen = MetaAiCheck.run(app, states) }
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            // A new start of the engine keeps the interface, so the check goes on.
            if (answer == null) { states.value = TunnelState.Starting; runCurrent(); assertNull(seen) }
            val connection = shadowOf(app).boundServiceConnections.single()
            if (state != null) states.value = state else connection.onServiceDisconnected(name)
            runCurrent()
            assertEquals(expected, seen)
            assertEquals(emptyList<ServiceConnection>(), shadowOf(app).boundServiceConnections)
        }
    }

    @Test
    fun aPageThatGetsStuckIsOpenedOnceMoreInANewBrowser() = runTest {
        for ((answers, expected) in listOf(
            listOf(MetaAiAnswer.Unclear, MetaAiAnswer.Accepted) to MetaAiAnswer.Accepted,
            listOf(MetaAiAnswer.Unclear, MetaAiAnswer.Unclear) to MetaAiAnswer.Unclear,
            // These are answers. Asking again would only cost time, and without the VPN nobody may ask.
            listOf(MetaAiAnswer.Accepted) to MetaAiAnswer.Accepted,
            listOf(MetaAiAnswer.Refused) to MetaAiAnswer.Refused,
            listOf(MetaAiAnswer.NoVpn) to MetaAiAnswer.NoVpn
        )) {
            val limits = mutableListOf<Long>()
            assertEquals(expected, MetaAiCheck.askTwice { limit -> answers[limits.size].also { limits += limit } })
            assertEquals(answers.size, limits.size)
            assertEquals("the second one is for slow lines", limits.sorted().distinct(), limits)
        }
        // The limit counts from the outside: a browser that says nothing at all is let go as well.
        shadowOf(app).setComponentNameAndServiceForBindService(ComponentName(app, MetaAiProbe::class.java),
            Messenger(Handler(Looper.getMainLooper()) { true }).binder)
        val started = testScheduler.currentTime
        assertEquals(MetaAiAnswer.Unclear, MetaAiCheck.run(app, MutableStateFlow(TunnelState.Connected), 15_000L))
        assertEquals(20_000L, testScheduler.currentTime - started)
        assertEquals(emptyList<ServiceConnection>(), shadowOf(app).boundServiceConnections)
    }

    @Test
    fun theSearchStopsWithTheVpn() = runTest {
        val lab = Lab(this, emptySet())
        lab.metaAnswer = MetaAiAnswer.NoVpn
        lab.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), lab.actions)
        assertEquals("The VPN stopped, so the check stopped as well. Meta AI must not see your own address.",
            lab.manager.state.value.message)
    }

    @Test
    fun theServerCommandRunsOncePerIdAndRefusesAnythingElse() {
        val script = ExitManager.serverScript("renew", "0a1b2c3d")
        assertTrue("bash g2ray.sh --warp renew" in script)
        assertTrue("out=data/warp-command.0a1b2c3d" in script)
        // Another phone or profile may still wait for its own answer.
        assertFalse("rm -f data/warp-command" in script)
        assertTrue("find data -maxdepth 1 -name 'warp-command.*' -mmin +10 -delete" in script)
        assertTrue("grep -q -- '\"--warp\"' g2ray.sh || exit 2" in script)
        // The connection may run through the server that restarts, so the answer has to come before that.
        // Only the first one: whoever asks again wants to know how it ended.
        assertTrue("[ -n \"\${first:-}\" ] && grep -qs '^restarting=yes' \"\$out\" && { echo \"restarting=yes\"; exit 0; }" in script)
        for ((action, id) in listOf("disable; id" to "0a1b2c3d", "enable" to "x; id")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { ExitManager.serverScript(action, id) }
        }
    }

    /** A server whose address changes with every restart, and a VPN that follows it. */
    private inner class Lab(private val scope: TestScope, val accepted: Set<String>, val running: Boolean = true) {
        val preferences = VpnEnginePreferences(InMemorySecureStore())
        val connected = MutableStateFlow(running)
        val actions = mutableListOf<String>()
        var address = 1
        var cloudflareAddress = 1
        var cloudflareAnswers = true
        var metaAnswer: MetaAiAnswer? = null
        var cloudflareOnServer = false
        var cloudflareState: String? = null
        var statusReply: RemoteResult? = null
        var onStop: () -> Unit = {}
        var beforeAddress: () -> Unit = {}
        var dropOnStop = true
        var addressAnswers = true
        var codespace = "test-space-abc123"
        var token = "token"
        val stoppedWith = mutableListOf<String>()
        var onCommand: () -> Unit = {}
        var readDelay: () -> Long = { 0L }
        var remoteAnswers = ArrayDeque<RemoteResult>()
        val ready = RemoteResult(0, mapOf("warp" to "ready"))
        private fun seen() = if (preferences.getExitRoute() == ExitRoute.Cloudflare && cloudflareAnswers)
            SeenAddress("104.28.0.$address", "US", cloudflare = true) else SeenAddress("20.0.0.$address", "US")

        private fun drop() {
            connected.value = false
            scope.launchLater { connected.value = true }
        }

        val manager = ExitManager(
            preferences = preferences,
            target = { ExitTarget(codespace, token) },
            remote = CodespaceRemote { _, _, script, _, _ ->
                actions += Regex("--warp (\\w+) >").find(script)!!.groupValues[1] + Regex("command\\.(\\w+)").find(script)!!.groupValues[1]
                onCommand()
                if (actions.last().startsWith("status")) statusReply ?: RemoteResult(0, mapOf("warp" to (cloudflareState ?: if (cloudflareOnServer) "ready" else "off")))
                else { if (actions.last().startsWith("renew")) cloudflareAddress++; remoteAnswers.removeFirstOrNull() ?: ready }
            },
            stopServer = { name, with -> stoppedWith += "$name $with"; actions += "stop"; address++; if (dropOnStop) drop(); onStop(); true },
            readAddress = { beforeAddress(); (if (connected.value && addressAnswers) seen() else null).also { delay(readDelay()) } },
            askMetaAi = { metaAnswer ?: if ((if (cloudflareOnServer) "104.28.0.$cloudflareAddress" else seen().ip) in accepted) MetaAiAnswer.Accepted else MetaAiAnswer.Refused },
            connected = connected,
            reconnect = { actions += "reconnect"; if (running) drop(); running },
            scope = scope,
            newId = { "0a1b2c3d" }
        )
    }

    private fun TestScope.launchLater(block: () -> Unit) {
        backgroundScope.launch { delay(60_000L); block() }
    }

    @Test
    fun cloudflareIsSetUpOnceAndTheResultSaysWhatWebsitesReallySee() = runTest {
        val lab = Lab(this, emptySet())
        // The server restarts while it answers, so the first connection is lost. The same command is asked again.
        lab.remoteAnswers += RemoteResult(null, error = "The connection to the Codespace was lost.")
        assertTrue(lab.manager.needsSetup())
        lab.manager.choose(ExitRoute.Cloudflare)
        advanceUntilIdle()
        assertEquals(listOf("enable0a1b2c3d", "enable0a1b2c3d", "reconnect"), lab.actions)
        assertEquals("All websites now see 104.28.0.1 (US, Cloudflare).", lab.manager.state.value.message)
        assertEquals(ExitRoute.Cloudflare, lab.manager.state.value.route)
        assertFalse(lab.manager.needsSetup())
        assertFalse(lab.manager.state.value.busy)

        lab.cloudflareAnswers = false
        lab.actions.clear()
        lab.manager.choose(ExitRoute.Cloudflare)
        advanceUntilIdle()
        assertEquals(listOf("reconnect"), lab.actions)
        assertEquals("Cloudflare does not answer, so the server uses its own address: 20.0.0.1 (US, Codespace).",
            lab.manager.state.value.message)
    }

    @Test
    fun aServerThatCannotDoItChangesNothing() = runTest {
        for ((answer, message) in listOf(
            RemoteResult(2) to "The server is too old for this. Update it first: Settings, Update all Codespaces.",
            RemoteResult(1, mapOf("error" to "Cloudflare did not register this server")) to "Cloudflare did not register this server."
        )) {
            val lab = Lab(this, emptySet())
            lab.remoteAnswers += answer
            lab.manager.choose(ExitRoute.Cloudflare)
            advanceUntilIdle()
            assertEquals(message, lab.manager.state.value.message)
            assertEquals(listOf("enable0a1b2c3d"), lab.actions)
            assertEquals(ExitRoute.Codespace, lab.preferences.getExitRoute())
            assertTrue(lab.manager.needsSetup())
        }
    }

    @Test
    fun aChoiceWithoutARunningVpnIsOnlySaved() = runTest {
        val lab = Lab(this, emptySet(), running = false)
        lab.preferences.setExitRoute(ExitRoute.Cloudflare)
        lab.manager.choose(ExitRoute.Codespace)
        advanceUntilIdle()
        assertEquals("Saved for the next connection.", lab.manager.state.value.message)
        assertEquals(ExitRoute.Codespace, lab.preferences.getExitRoute())
    }

    @Test
    fun theSearchStopsAtTheFirstAcceptedAddress() = runTest {
        val lab = Lab(this, setOf("20.0.0.3"))
        lab.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d", "stop", "stop"), lab.actions)
        assertEquals("Meta AI opens.", lab.manager.state.value.message)
        assertEquals("20.0.0.3", lab.manager.state.value.seen?.ip)
        // Coming back to the screen reads the address again and keeps the result.
        lab.manager.refresh()
        advanceUntilIdle()
        assertEquals("Meta AI opens.", lab.manager.state.value.message)
        // It says nothing about another address.
        lab.address = 4
        lab.manager.refresh()
        advanceUntilIdle()
        assertEquals("20.0.0.4", lab.manager.state.value.seen?.ip)
        assertEquals("", lab.manager.state.value.message)
    }

    @Test
    fun theSearchNeverRestartsTheServerMoreThanThreeTimes() = runTest {
        val lab = Lab(this, emptySet())
        lab.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d", "stop", "stop", "stop"), lab.actions)
        assertEquals("Meta AI refused 3 new addresses as well. Set up Cloudflare instead: it does not depend on luck.",
            lab.manager.state.value.message)
    }

    @Test
    fun theSearchAsksCloudflareWhenTheServerOpensMetaAiThroughIt() = runTest {
        // Set up by another device: this one still shows the server's own address and knows nothing of it.
        val lab = Lab(this, setOf("104.28.0.3"))
        lab.cloudflareOnServer = true
        assertTrue(lab.manager.needsSetup())
        lab.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d", "renew0a1b2c3d", "renew0a1b2c3d"), lab.actions)
        assertEquals("Meta AI opens.", lab.manager.state.value.message)
        assertEquals(ExitRoute.Codespace, lab.manager.state.value.route)
        assertFalse(lab.manager.needsSetup())

        val unlucky = Lab(this, emptySet())
        unlucky.cloudflareOnServer = true
        unlucky.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d") + List(3) { "renew0a1b2c3d" }, unlucky.actions)
        assertEquals("Meta AI refused 3 new addresses as well. Try again later.", unlucky.manager.state.value.message)
    }

    @Test
    fun cloudflareThatDoesNotAnswerIsNoReasonToRestartTheServer() = runTest {
        for (state in listOf("unreachable", "waiting")) {
            val lab = Lab(this, setOf("20.0.0.2"))
            lab.cloudflareState = state
            lab.remoteAnswers += RemoteResult(1, mapOf("error" to "Cloudflare WARP does not answer from this server"))
            lab.manager.findForMetaAi()
            advanceUntilIdle()
            assertEquals(listOf("status0a1b2c3d", "renew0a1b2c3d"), lab.actions)
            assertEquals("Cloudflare WARP does not answer from this server.", lab.manager.state.value.message)
        }
    }

    @Test
    fun theSearchRestartsAServerOnlyIfItIsSureToHaveNoCloudflare() = runTest {
        val lost = Lab(this, setOf("20.0.0.2"))
        lost.statusReply = RemoteResult(null, error = "The connection to the Codespace was lost.")
        lost.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d"), lost.actions)
        assertEquals("The connection to the Codespace was lost.", lost.manager.state.value.message)

        val old = Lab(this, setOf("20.0.0.2"))
        old.statusReply = RemoteResult(2)
        old.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d", "stop"), old.actions)
        assertEquals("Meta AI opens.", old.manager.state.value.message)
    }

    @Test
    fun theSearchNeverRestartsTheServerOfAnotherAccount() = runTest {
        val lab = Lab(this, emptySet())
        lab.onStop = { lab.codespace = "other-space-xyz789" }
        lab.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d", "stop"), lab.actions)
        assertEquals("Another Codespace is active now, so nothing was changed.", lab.manager.state.value.message)
    }

    /** Reading the address takes seconds, and the server stops for all devices. */
    @Test
    fun aChangeWhileTheAddressIsReadStopsNoServer() = runTest {
        for (restarts in listOf(true, false)) {
            val switched = Lab(this, emptySet())
            if (!restarts) switched.cloudflareOnServer = true
            switched.beforeAddress = { switched.codespace = "other-space-xyz789" }
            switched.manager.findForMetaAi()
            advanceUntilIdle()
            assertEquals(listOf("status0a1b2c3d"), switched.actions)
            assertEquals("Another Codespace is active now, so nothing was changed.", switched.manager.state.value.message)
        }
        // Without a VPN nobody would start the server again.
        val ended = Lab(this, emptySet())
        ended.beforeAddress = { ended.connected.value = false }
        ended.manager.newAddress()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), ended.actions)
        assertEquals("The VPN is not connected, so nothing was changed.", ended.manager.state.value.message)
    }

    /** The VPN can go over to the standby between the question and "Continue", or right after it. */
    @Test
    fun onlyTheServerOfTheQuestionIsChanged() = runTest {
        val asked = Lab(this, emptySet())
        val server = asked.manager.activeServer()
        asked.codespace = "other-space-xyz789"
        asked.manager.newAddress(server)
        advanceUntilIdle()
        val tapped = Lab(this, emptySet())
        tapped.manager.newAddress()
        tapped.codespace = "other-space-xyz789"
        advanceUntilIdle()
        val cloudflare = Lab(this, emptySet())
        cloudflare.manager.choose(ExitRoute.Cloudflare)
        cloudflare.codespace = "other-space-xyz789"
        advanceUntilIdle()
        for (lab in listOf(asked, tapped, cloudflare)) {
            assertEquals(emptyList<String>(), lab.actions)
            assertEquals("Another Codespace is active now, so nothing was changed.", lab.manager.state.value.message)
        }
    }

    @Test
    fun aTokenThatWasReplacedMeanwhileIsNotUsed() = runTest {
        val lab = Lab(this, emptySet())
        lab.beforeAddress = { lab.token = "new-token" }
        lab.manager.newAddress()
        advanceUntilIdle()
        assertEquals(listOf("test-space-abc123 new-token"), lab.stoppedWith)
    }

    @Test
    fun aSetUpThatEndsAfterASwitchLeavesTheOtherConnectionAlone() = runTest {
        val lab = Lab(this, emptySet())
        lab.onCommand = { lab.codespace = "other-space-xyz789" }
        lab.manager.choose(ExitRoute.Cloudflare)
        advanceUntilIdle()
        assertEquals(listOf("enable0a1b2c3d"), lab.actions)
        assertEquals("the work is not lost", setOf("test-space-abc123"), lab.preferences.getCloudflareReady())
        assertEquals(ExitRoute.Codespace, lab.preferences.getExitRoute())
        assertTrue(lab.manager.state.value.message.startsWith("Cloudflare is set up, but another Codespace is active now."))
    }

    /** The other one can have Cloudflare already, so nothing would have to be set up there. */
    @Test
    fun aYesToOneServerDoesNotCutTheConnectionOfAnother() = runTest {
        val lab = Lab(this, emptySet())
        val asked = lab.manager.activeServer()
        lab.codespace = "other-space-xyz789"
        lab.preferences.addCloudflareReady("other-space-xyz789")
        lab.manager.choose(ExitRoute.Cloudflare, asked)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), lab.actions)
        assertEquals(ExitRoute.Codespace, lab.preferences.getExitRoute())
        assertEquals("Another Codespace is active now, so nothing was changed.", lab.manager.state.value.message)
    }

    @Test
    fun withoutTheVpnNothingIsSetUp() = runTest {
        val lab = Lab(this, emptySet())
        lab.connected.value = false
        lab.manager.choose(ExitRoute.Cloudflare)
        advanceUntilIdle()
        assertEquals("GitHub would see the phone's own address", emptyList<String>(), lab.actions)
        assertEquals("The VPN is not connected, so nothing was changed.", lab.manager.state.value.message)
    }

    @Test
    fun anAnswerOfMetaIsNotShownForAnotherServer() = runTest {
        val lab = Lab(this, emptySet())
        lab.beforeAddress = { lab.codespace = "other-space-xyz789"; lab.address = 2 }
        lab.manager.checkMetaAi()
        advanceUntilIdle()
        assertEquals("20.0.0.2", lab.manager.state.value.seen?.ip)
        assertEquals("Another Codespace is active now. Check again.", lab.manager.state.value.message)
    }

    @Test
    fun aHalfAnswerOfTheServerRestartsNothing() = runTest {
        val lab = Lab(this, emptySet())
        lab.statusReply = RemoteResult(null, mapOf("warp" to "off"), error = "The connection to the Codespace was lost.")
        lab.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d"), lab.actions)
        assertEquals("The connection to the Codespace was lost.", lab.manager.state.value.message)
    }

    @Test
    fun aCancelBeforeTheFirstStepFreesTheCard() = runTest {
        val lab = Lab(this, emptySet())
        lab.manager.checkMetaAi()
        lab.manager.cancel()
        advanceUntilIdle()
        assertFalse(lab.manager.state.value.busy)
    }

    /** The server's command was killed: it ended, but without a reason. */
    @Test
    fun aCommandThatEndedIsNotTakenForOneThatRestarts() = runTest {
        val lab = Lab(this, emptySet())
        repeat(5) { lab.remoteAnswers += RemoteResult(137, mapOf("restarting" to "yes", "code" to "137")) }
        lab.manager.choose(ExitRoute.Cloudflare)
        advanceUntilIdle()
        assertTrue(lab.manager.needsSetup())
        assertEquals("The server did not answer.", lab.manager.state.value.message)
    }

    @Test
    fun onlyACleanEndCountsAsSetUp() = runTest {
        val lab = Lab(this, emptySet())
        repeat(5) { lab.remoteAnswers += RemoteResult(1, mapOf("warp" to "ready"), error = "cut off") }
        lab.manager.choose(ExitRoute.Cloudflare)
        advanceUntilIdle()
        assertTrue(lab.manager.needsSetup())
        assertEquals("cut off", lab.manager.state.value.message)
    }

    @Test
    fun aRestartThatNobodyNoticedIsNotAskedForAgain() = runTest {
        val moved = Lab(this, emptySet())
        moved.dropOnStop = false
        moved.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d", "stop"), moved.actions)
        assertEquals("New address: 20.0.0.2 (US, Codespace).", moved.manager.state.value.message)

        val still = Lab(this, emptySet())
        still.dropOnStop = false
        still.onStop = { still.address-- }
        still.manager.findForMetaAi()
        advanceUntilIdle()
        assertEquals(listOf("status0a1b2c3d", "stop"), still.actions)
        assertTrue(still.manager.state.value.message, still.manager.state.value.message.startsWith("GitHub accepted the restart, but"))
    }

    @Test
    fun aRestartThatFailsIsNotSavedAsSetUp() = runTest {
        val restarting = RemoteResult(0, mapOf("restarting" to "yes"))
        val failed = Lab(this, emptySet())
        failed.remoteAnswers += restarting
        failed.remoteAnswers += RemoteResult(1, mapOf("restarting" to "yes", "error" to "The server did not restart"))
        failed.manager.choose(ExitRoute.Cloudflare)
        advanceUntilIdle()
        assertEquals("The same command only reads the result", List(2) { "enable0a1b2c3d" }, failed.actions)
        assertEquals("The server did not restart.", failed.manager.state.value.message)
        assertTrue(failed.manager.needsSetup())
        assertEquals(ExitRoute.Codespace, failed.preferences.getExitRoute())

        val silent = Lab(this, emptySet())
        silent.remoteAnswers += restarting
        repeat(9) { silent.remoteAnswers += RemoteResult(null, error = "The connection to the Codespace was lost.") }
        silent.manager.choose(ExitRoute.Cloudflare)
        advanceUntilIdle()
        assertTrue(silent.manager.needsSetup())
        assertEquals("The server restarts, but has not confirmed it yet. Try again in a minute.", silent.manager.state.value.message)
    }

    @Test
    fun anAnswerOfMetaDoesNotOutliveItsAddress() = runTest {
        val lab = Lab(this, emptySet())
        lab.manager.checkMetaAi()
        advanceUntilIdle()
        // One lost answer is no new address.
        lab.addressAnswers = false
        lab.manager.refresh()
        advanceUntilIdle()
        assertEquals("Meta AI refuses this address.", lab.manager.state.value.message)
        lab.connected.value = false
        lab.manager.refresh()
        advanceUntilIdle()
        assertEquals("", lab.manager.state.value.message)

        // A lost answer in between must not hide that the address is another one.
        val moved = Lab(this, emptySet())
        moved.manager.checkMetaAi()
        advanceUntilIdle()
        moved.addressAnswers = false
        moved.manager.refresh()
        advanceUntilIdle()
        moved.addressAnswers = true
        moved.address = 2
        moved.manager.refresh()
        advanceUntilIdle()
        assertEquals("20.0.0.2", moved.manager.state.value.seen?.ip)
        assertEquals("", moved.manager.state.value.message)

        // The VPN ends right after the answer, while the card is still busy and looks at nothing else.
        val ended = Lab(this, emptySet())
        ended.manager.refresh()
        advanceUntilIdle()
        ended.beforeAddress = { ended.connected.value = false }
        ended.manager.checkMetaAi()
        advanceUntilIdle()
        assertTrue(ended.manager.state.value.message.startsWith("The VPN stopped"))
        assertNull(ended.manager.state.value.seen)

        val stopped = Lab(this, emptySet())
        stopped.manager.refresh()
        advanceUntilIdle()
        stopped.metaAnswer = MetaAiAnswer.NoVpn
        stopped.manager.checkMetaAi()
        advanceUntilIdle()
        stopped.connected.value = false
        stopped.manager.refresh()
        advanceUntilIdle()
        assertTrue("The reason must stay readable", stopped.manager.state.value.message.startsWith("The VPN stopped"))
    }

    @Test
    fun aSlowAnswerDoesNotReplaceANewerOne() = runTest {
        val lab = Lab(this, emptySet())
        var reads = 0
        lab.readDelay = { if (++reads == 1) 5_000L else 0L }
        lab.manager.refresh()
        runCurrent()
        lab.address = 2
        lab.manager.refresh()
        advanceUntilIdle()
        assertEquals("20.0.0.2", lab.manager.state.value.seen?.ip)
    }

    @Test
    fun anAccountWhoseServerHasNoCloudflareRestartsOnlyAfterAQuestion() = runTest {
        // The choice was made with another account.
        val lab = Lab(this, emptySet())
        lab.preferences.setExitRoute(ExitRoute.Cloudflare)
        lab.preferences.addCloudflareReady("other-space-xyz789")
        assertTrue(lab.manager.newAddressRestartsServer())
        lab.preferences.addCloudflareReady("test-space-abc123")
        assertFalse(lab.manager.newAddressRestartsServer())
        lab.preferences.setExitRoute(ExitRoute.Codespace)
        assertTrue(lab.manager.newAddressRestartsServer())

        // Switched off on the server meanwhile: the app must offer the set-up again.
        lab.manager.findForMetaAi()
        advanceUntilIdle()
        assertTrue(lab.manager.needsSetup())
        assertEquals(setOf("other-space-xyz789"), lab.preferences.getCloudflareReady())
    }

    @Test
    fun theServersOwnAddressIsNoNewCloudflareAddress() = runTest {
        val lab = Lab(this, emptySet())
        lab.preferences.setExitRoute(ExitRoute.Cloudflare)
        lab.preferences.addCloudflareReady("test-space-abc123")
        lab.cloudflareAnswers = false
        lab.manager.newAddress()
        advanceUntilIdle()
        assertEquals(listOf("renew0a1b2c3d"), lab.actions)
        assertEquals("Cloudflare does not answer, so the server uses its own address: 20.0.0.1 (US, Codespace).",
            lab.manager.state.value.message)
    }

    @Test
    fun withCloudflareANewAddressNeedsNoRestart() = runTest {
        val lab = Lab(this, emptySet())
        lab.preferences.setExitRoute(ExitRoute.Cloudflare)
        lab.preferences.addCloudflareReady("test-space-abc123")
        lab.remoteAnswers += RemoteResult(0, mapOf("restarting" to "yes"))
        lab.manager.newAddress()
        advanceUntilIdle()
        assertEquals("The second one only reads the result", List(2) { "renew0a1b2c3d" }, lab.actions)
        assertEquals("The address stayed 104.28.0.1 (US, Cloudflare).", lab.manager.state.value.message)
    }
}
