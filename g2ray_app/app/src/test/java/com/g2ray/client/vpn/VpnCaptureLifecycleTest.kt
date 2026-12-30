package com.g2ray.client.vpn

import android.app.Service
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.g2ray.client.G2RayApplication
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.data.EncryptedPrefsStore
import com.g2ray.client.data.AccountRepository
import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.parser.VlessUriParser
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadows.ShadowNetwork

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.S], application = G2RayApplication::class,
    shadows = [VpnCaptureLifecycleTest.CaptureBuilderShadow::class, VpnCaptureLifecycleTest.PolicyShadow::class])
class VpnCaptureLifecycleTest {
    private val originalState = VpnStateRepository.state.value

    @Before fun before() {
        Dispatchers.setMain(StandardTestDispatcher())
        created.clear()
        configs.clear()
        alwaysOn = false
        lockdown = false
        refuseInterface = false
        onEstablish = null
    }
    @After fun after() {
        Dispatchers.resetMain()
        VpnStateRepository.state.value = originalState
        created.forEach { runCatching { it.close() } }
    }

    @Test fun systemStartRejectsASavedProfileFromARetargetedCodespace() = runTest {
        exerciseRetargetedAccount(systemStart = true)
    }

    @Test fun manualStartRejectsASavedProfileFromARetargetedCodespace() = runTest {
        exerciseRetargetedAccount(systemStart = false)
    }

    @Test fun matchingCustomAndUnassociatedProfilesKeepTheirStartupCompatibility() = runTest {
        withService { service ->
            val repository = AccountRepository(fixtureStore(service))
            val account = repository.addAccount("Current", "", "current-fixture")
            setField(service, "accountRepository\$delegate", lazyOf(repository))
            val current = originProfile("current-fixture", "203.0.113.2")
            val custom = VlessUriParser.parse(current.rawUri.replace(
                "current-fixture-443.app.github.dev", "front.example"
            )).getOrThrow()
            assertNull(invoke(service, "profileBindingFailure", current, account.id))
            assertNull(invoke(service, "profileBindingFailure", custom, account.id))
            assertNull(invoke(service, "profileBindingFailure", custom, null))
            assertNotNull(invoke(service, "profileBindingFailure", current, "missing-account"))
        }
    }

    @Test fun staleBindingsCannotCrowdValidBackupsOutOfTheAttemptBudget() = runTest {
        withService { service ->
            val repository = AccountRepository(fixtureStore(service))
            val account = repository.addAccount("Old", "", "old-fixture")
            val old = originProfile("old-fixture", "203.0.113.1")
            val stale = repository.importProfile(account.id, "Stale", old.rawUri, old)
            repository.updateAccount(account.id, "New", "", "new-fixture")
            val current = originProfile("new-fixture", "203.0.113.2")
            val selected = repository.importProfile(account.id, "Current", current.rawUri, current)
            val customUri = current.rawUri.replace("203.0.113.2", "203.0.113.3")
                .replace("new-fixture-443.app.github.dev", "front.example")
            val customParsed = VlessUriParser.parse(customUri).getOrThrow()
            val custom = repository.importProfile(account.id, "Custom", customUri, customParsed)
            val otherAccount = repository.addAccount("Other", "", "other-fixture")
            val other = originProfile("other-fixture", "203.0.113.4")
            repository.importProfile(otherAccount.id, "Other", other.rawUri, other)
            setField(service, "accountRepository\$delegate", lazyOf(repository))
            val selectionBefore = repository.activeSelection.value

            @Suppress("UNCHECKED_CAST")
            val eligible = invoke(service, "profileCandidatesForAccount", account.id) as
                List<com.g2ray.client.model.StoredG2RayProfile>
            assertEquals(setOf(selected.id, custom.id), eligible.map { it.id }.toSet())
            val backup = G2RayVpnService.selectAlternativeProfiles(eligible, account.id,
                selected.rawUri, maxCandidates = 1).single()
            assertEquals(custom.id, backup.id)
            assertEquals(selectionBefore, repository.activeSelection.value)
            assertTrue("Filtering must preserve old profiles for explicit repair",
                repository.profiles.value.any { it.id == stale.id })
        }
    }

    @Test fun syncedRoutesKeepCompatibleBackupsBehindOlderProfilesOnTheSameEdges() = runTest {
        withService { service ->
            val repository = AccountRepository(fixtureStore(service))
            val account = repository.addAccount("Primary", "", "current-fixture")
            val old = (1..12).map { index ->
                val ws = originProfile("current-fixture", "20.0.0.$index")
                VlessUriParser.parse(ws.rawUri.replace("type=ws", "type=xhttp&mode=packet-up&alpn=h2"))
                    .getOrThrow()
            }
            val tuned = old.take(4).map {
                VlessUriParser.parse(it.rawUri + "&extra=%7B%22scMaxEachPostBytes%22%3A60000%7D").getOrThrow()
            }
            repository.importProfiles(account.id, old + tuned)
            setField(service, "accountRepository\$delegate", lazyOf(repository))
            val before = repository.activeSelection.value

            fun routes(control: String? = null) =
                invoke(service, "liveRouteProfilesFor", tuned.first(), account.id, control) as List<*>

            assertEquals(tuned.take(3), routes())
            assertEquals(listOf(tuned[0], tuned[3], tuned[1]), routes(tuned[3].address))
            setField(service, "seamlessFailoverEnabled", false)
            assertEquals(listOf(tuned.first()), routes())
            assertEquals(before, repository.activeSelection.value)
            assertEquals(old.size + tuned.size, repository.profiles.value.size)
        }
    }

    @Test fun repeatedInvalidStartReusesTheIdleCaptureGuard() = runTest {
        withService { service ->
            val request = Intent(G2RayVpnService.ACTION_START)
                .putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, "invalid-profile")
            service.onStartCommand(request, 0, 1)
            finishCleanup(service)
            val guard = field(service, "vpnInterface") as ParcelFileDescriptor
            service.onStartCommand(request, 0, 2)
            finishCleanup(service)
            assertSame(guard, field(service, "vpnInterface"))
            assertTrue(guard.fileDescriptor.valid())
            assertEquals(1, configs.size)
            assertEquals(TunnelState.Blocked, VpnStateRepository.state.value.tunnelState)
        }
    }

    @Test fun terminalFailureKeepsThePhysicalNetworkForManualWake() = runTest {
        withService { service ->
            invoke(service, "installTunInterface", 0L)
            invoke(service, "registerUnderlyingNetworkMonitor")
            val callback = field(service, "underlyingNetworkCallback")
            assertNotNull(callback)
            val physical = ShadowNetwork.newInstance(101)
            invoke(service, "applyUnderlyingNetwork", physical, false)
            invoke(service, "failClosed", "Fixture configuration failure")
            finishCleanup(service)

            assertSame(callback, field(service, "underlyingNetworkCallback"))
            assertEquals(physical, SocketProtector.underlyingNetworks.value)
            assertEquals("203.0.113.1", SocketProtector.lookupControlPlane("203.0.113.1").single().hostAddress)
            assertEquals(TunnelState.Blocked, VpnStateRepository.state.value.tunnelState)

            service.onStartCommand(Intent(G2RayVpnService.ACTION_STOP), 0, 2)
            finishCleanup(service)
            assertNull(field(service, "underlyingNetworkCallback"))
            assertNull(SocketProtector.underlyingNetworks.value)
        }
    }

    @Test fun invalidStartupStillRegistersThePhysicalNetworkForWake() = runTest {
        withService { service ->
            service.onStartCommand(Intent(G2RayVpnService.ACTION_START)
                .putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, "invalid-profile"), 0, 1)
            finishCleanup(service)
            assertEquals(TunnelState.Blocked, VpnStateRepository.state.value.tunnelState)
            assertNotNull("Capture without a working profile must still allow manual wake",
                field(service, "underlyingNetworkCallback"))
        }
    }

    @Test fun onlyMaterialChangesOnTheSelectedLinkInvalidateNetworkWork() = runTest {
        withService { service ->
            invoke(service, "registerUnderlyingNetworkMonitor")
            val callback = field(service, "underlyingNetworkCallback") as ConnectivityManager.NetworkCallback
            val selected = ShadowNetwork.newInstance(101)
            val other = ShadowNetwork.newInstance(102)
            invoke(service, "applyUnderlyingNetwork", selected, false)
            val generation = field(service, "underlyingNetworkGeneration") as AtomicLong
            val before = generation.get()
            val beforeSockets = SocketProtector.underlyingNetworkGeneration()
            fun link(vararg resolvers: String) = LinkProperties().apply {
                interfaceName = "test0"
                setDnsServers(resolvers.map(InetAddress::getByName))
            }

            callback.onLinkPropertiesChanged(selected, link("192.0.2.1", "192.0.2.2"))
            callback.onLinkPropertiesChanged(other, link("192.0.2.2"))
            callback.onLinkPropertiesChanged(selected, link("192.0.2.2", "192.0.2.1"))
            assertEquals(before, generation.get())
            assertEquals(beforeSockets, SocketProtector.underlyingNetworkGeneration())

            callback.onLinkPropertiesChanged(selected, link("192.0.2.2"))
            callback.onLinkPropertiesChanged(selected, link("192.0.2.2"))
            assertEquals(before + 1, generation.get())
            assertEquals(beforeSockets + 1, SocketProtector.underlyingNetworkGeneration())
            assertEquals(selected, SocketProtector.underlyingNetworks.value)
            assertNull("A physical link change must not start an idle tunnel", field(service, "networkHandoffJob"))

            invoke(service, "applyUnderlyingNetwork", other, true)
            val afterSwitch = generation.get()
            callback.onLinkPropertiesChanged(other, link("192.0.2.3"))
            callback.onLinkPropertiesChanged(selected, link("192.0.2.4"))
            assertEquals(afterSwitch, generation.get())
        }
    }

    @Test fun blockedNetworkChangesKeepCaptureWithoutStartingRecovery() = runTest {
        withService { service ->
            val guard = invoke(service, "installTunInterface", 0L) as ParcelFileDescriptor
            invoke(service, "failClosed", "Fixture terminal failure")
            finishCleanup(service)
            val blocked = VpnStateRepository.state.value
            val first = ShadowNetwork.newInstance(101)
            val replacement = ShadowNetwork.newInstance(102)
            for (network in listOf(first, null, replacement)) {
                invoke(service, "applyUnderlyingNetwork", network, true)
                runCurrent()
                assertEquals(network, SocketProtector.underlyingNetworks.value)
                assertNull("An idle error guard must not retry implicitly", field(service, "networkHandoffJob"))
                assertEquals(blocked, VpnStateRepository.state.value)
                assertSame(guard, field(service, "vpnInterface"))
                assertTrue(guard.fileDescriptor.valid())
            }
        }
    }

    @Test fun retiredCleanupCannotOverwriteAReplacementService() = runTest {
        withService { retired ->
            invoke(retired, "installTunInterface", 0L)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            setField(retired, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(false)
                override suspend fun reset() { entered.complete(Unit); release.await() }
            })
            retired.onDestroy()
            runCurrent()
            val cleanupStarted = entered.isCompleted
            val protectorDuringCleanup = SocketProtector.vpnService

            withService { replacement ->
                invoke(replacement, "installTunInterface", 0L)
                val network = ShadowNetwork.newInstance(102)
                invoke(replacement, "applyUnderlyingNetwork", network, false)
                VpnStateRepository.state.value = VpnStateRepository.state.value.copy(
                    tunnelState = TunnelState.Starting, message = "Replacement is starting")
                invoke(replacement, "createNotificationChannel")
                invoke(replacement, "updateNotification", "Replacement is starting")
                val notifications = replacement.getSystemService(NotificationManager::class.java)
                assertTrue(notifications.activeNotifications.any { it.id == G2RayVpnService.NOTIFICATION_ID })
                val starting = VpnStateRepository.state.value
                release.complete(Unit)
                finishCleanup(retired)

                assertTrue(cleanupStarted)
                assertSame("Protect sockets until the old packet engine stops", retired, protectorDuringCleanup)
                assertSame(replacement, SocketProtector.vpnService)
                assertEquals(network, SocketProtector.underlyingNetworks.value)
                assertEquals("Retired cleanup must not publish Disconnected over a newer start",
                    starting, VpnStateRepository.state.value)
                assertTrue("Retired cleanup must not cancel the new service notification",
                    notifications.activeNotifications.any { it.id == G2RayVpnService.NOTIFICATION_ID })
                assertTrue((field(replacement, "vpnInterface") as ParcelFileDescriptor).fileDescriptor.valid())
            }
        }
    }

    @Test fun destroyedServiceReleasesItsOwnProtectorWhenTeardownFinishes() = runTest {
        withService { service ->
            invoke(service, "installTunInterface", 0L)
            service.onDestroy()
            finishCleanup(service)
            assertNull(SocketProtector.vpnService)
        }
    }

    @Test fun destroyedServiceCannotQueueAnotherStartOrPublishStalePolicy() = runTest {
        withService { service ->
            alwaysOn = true
            lockdown = true
            service.onDestroy()
            assertEquals(Service.START_NOT_STICKY,
                service.onStartCommand(Intent(G2RayVpnService.ACTION_START), 0, 1))
            assertNull(field(service, "startJob"))
            assertNull(VpnStateRepository.state.value.alwaysOnVpn)
            assertNull(VpnStateRepository.state.value.blockConnectionsWithoutVpn)
        }
    }

    @Test fun systemAlwaysOnStartIsHandled() = runTest {
        withService { service ->
            assertEquals(Service.START_STICKY,
                service.onStartCommand(Intent(VpnService.SERVICE_INTERFACE), 0, 1))
            assertNotNull("System startup must actually schedule a VPN connection", field(service, "startJob"))
        }
    }

    @Test fun terminalFailureDoesNotReleaseTheCapturedTraffic() = runTest {
        withService { service ->
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                setField(service, "vpnInterface", pipe[0])
                setField(service, "desiredConnected", true)
                invoke(service, "failClosed", "Fixture rejected configuration")
                runCurrent()
                assertSame("A terminal error must keep the capture interface", pipe[0], field(service, "vpnInterface"))
                assertTrue("The capture descriptor must remain open", pipe[0].fileDescriptor.valid())
                assertFalse(VpnStateRepository.state.value.tunnelVerified)
                assertEquals("Blocked", VpnStateRepository.state.value.tunnelState.name)
            } finally {
                setField(service, "vpnInterface", null)
                pipe.forEach { it.close() }
            }
        }
    }

    @Test fun malformedProfileIsRejectedAfterTrafficCapture() = runTest {
        withService { service ->
            service.onStartCommand(Intent(G2RayVpnService.ACTION_START)
                .putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, "invalid-profile"), 0, 1)
            finishCleanup(service)
            assertEquals(1, configs.size)
            val guard = field(service, "vpnInterface") as ParcelFileDescriptor
            assertTrue(guard.fileDescriptor.valid())
            assertEquals("Blocked", VpnStateRepository.state.value.tunnelState.name)
        }
    }

    @Test fun savedSettingsShapeTheFirstInterfaceSoThatOneIsEnough() = runTest {
        withService { service ->
            VpnEnginePreferences(fixtureStore(service)).apply {
                setIpv4OnlyEnabled(true)
                setFastDnsEnabled(false)
                setRoutingPolicy(RoutingPolicy(excludedPackages = setOf("com.example.direct")))
            }
            service.onStartCommand(Intent(G2RayVpnService.ACTION_START)
                .putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, "invalid-profile"), 0, 1)
            finishCleanup(service)

            val config = configs.single()
            assertFalse(ReflectionHelpers.getField(config, "allowIPv6"))
            assertEquals(listOf("1.1.1.1", "8.8.8.8"), ReflectionHelpers.getField<List<String>>(config, "dnsServers"))
            assertEquals(listOf("com.example.direct"),
                ReflectionHelpers.getField<List<String>>(config, "disallowedApplications"))
        }
    }

    @Test fun settingsChangedSinceTheLastStartStillReplaceAHeldInterface() = runTest {
        withService { service ->
            val request = Intent(G2RayVpnService.ACTION_START)
                .putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, "invalid-profile")
            service.onStartCommand(request, 0, 1)
            finishCleanup(service)
            VpnEnginePreferences(fixtureStore(service)).setIpv4OnlyEnabled(true)
            service.onStartCommand(request, 0, 2)
            finishCleanup(service)
            assertEquals(listOf(true, false), configs.map { ReflectionHelpers.getField<Boolean>(it, "allowIPv6") })
        }
    }

    @Test fun newSystemStartOverridesAnEarlierUserStop() = runTest {
        withService { service ->
            val store = fixtureStore(service).apply { putString("vpn_desired_connected", "false") }
            setField(service, "secureStore\$delegate", lazyOf(store))
            service.onStartCommand(Intent(VpnService.SERVICE_INTERFACE), 0, 1)
            finishCleanup(service)
            assertNotNull("A new system start must not be suppressed by the old Stop", field(service, "vpnInterface"))
            assertEquals("Blocked", VpnStateRepository.state.value.tunnelState.name)
            assertEquals("true", store.getString("vpn_desired_connected", null))
        }
    }

    @Test fun stickyRestartAfterExplicitStopDoesNotReconnect() = runTest {
        withService { service ->
            val store = fixtureStore(service).apply { putString("vpn_desired_connected", "false") }
            setField(service, "secureStore\$delegate", lazyOf(store))
            service.onStartCommand(null, 0, 1)
            finishCleanup(service)
            assertNull(field(service, "vpnInterface"))
            assertEquals(TunnelState.Disconnected, VpnStateRepository.state.value.tunnelState)
        }
    }

    @Test fun unreadablePreferencesCannotRemoveTheCaptureGuard() = runTest {
        withService { service ->
            val store = EncryptedPrefsStore { throw IOException("Fixture unavailable preferences") }
            setField(service, "secureStore\$delegate", lazyOf(store))
            service.onStartCommand(Intent(G2RayVpnService.ACTION_START), 0, 1)
            finishCleanup(service)
            assertEquals("Blocked", VpnStateRepository.state.value.tunnelState.name)
            assertNotNull(field(service, "vpnInterface"))
        }
    }

    @Test fun refusedInterfaceNeverReportsProtectionOrConnection() = runTest {
        withService { service ->
            refuseInterface = true
            service.onStartCommand(Intent(G2RayVpnService.ACTION_START), 0, 1)
            finishCleanup(service)
            assertNull(field(service, "vpnInterface"))
            assertEquals(TunnelState.Error, VpnStateRepository.state.value.tunnelState)
            assertFalse(VpnStateRepository.state.value.tunnelVerified)
            assertTrue(VpnStateRepository.state.value.message.contains("No capture interface"))
        }
    }

    @Test fun explicitStopOverridesInFlightErrorCleanup() = runTest {
        withService { service ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(false)
                override suspend fun reset() { entered.complete(Unit); release.await() }
            })
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                setField(service, "vpnInterface", pipe[0])
                setField(service, "desiredConnected", true)
                invoke(service, "failClosed", "Fixture configuration failure")
                runCurrent()
                assertTrue(entered.isCompleted)
                service.onStartCommand(Intent(G2RayVpnService.ACTION_STOP), 0, 2)
                release.complete(Unit)
                finishCleanup(service)
                assertNull(field(service, "vpnInterface"))
                assertFalse(pipe[0].fileDescriptor.valid())
                assertEquals(TunnelState.Disconnected, VpnStateRepository.state.value.tunnelState)
                assertFalse(field(service, "desiredConnected") as Boolean)
            } finally { release.complete(Unit); pipe.forEach { runCatching { it.close() } } }
        }
    }

    @Test fun startQueuedBehindCleanupPromotesTheServiceImmediately() = runTest {
        withService { service ->
            val cleanup = Job()
            setField(service, "cleanupJob", cleanup)
            try {
                val shadow = shadowOf(service)
                assertNull(shadow.lastForegroundNotification)
                assertEquals(Service.START_STICKY,
                    service.onStartCommand(Intent(G2RayVpnService.ACTION_START), 0, 1))
                assertNotNull(shadow.lastForegroundNotification)
                assertEquals(true, field(service, "pendingStartAfterCleanup"))
                assertNull(field(service, "startJob"))
            } finally {
                cleanup.cancel()
                setField(service, "cleanupJob", null)
            }
        }
    }

    @Test fun cleanupInvalidatesAnIdleWakeWindowWithTheOldTunnel() = runTest {
        withService { service ->
            val timer = field(service, "codespaceIdleWakeTimer") as CodespaceIdleWakeTimer
            val lastUsedMs = 1_767_225_600_000L
            timer.observe(
                IdleWakeTarget(1, "account", "fixture"),
                GitHubCodespaceResponse("fixture", "Available", false, "2026-01-01T00:00:00Z", 89),
                lastUsedMs + 89 * 60_000L,
                5_000L
            )
            assertTrue(timer.isNear(5_000))
            service.onStartCommand(Intent(G2RayVpnService.ACTION_STOP), 0, 1)
            assertFalse(timer.isNear(5_000))
            finishCleanup(service)
        }
    }

    @Test fun explicitStopDemotesABoundServiceAndNextStartPromotesItAgain() = runTest {
        withService { service ->
            val shadow = shadowOf(service)
            refuseInterface = true
            service.onStartCommand(Intent(G2RayVpnService.ACTION_START), 0, 1)
            assertNotNull(shadow.lastForegroundNotification)
            assertEquals(true, field(service, "foregroundStarted"))
            service.onStartCommand(Intent(G2RayVpnService.ACTION_STOP), 0, 2)
            finishCleanup(service)
            assertTrue(shadow.isForegroundStopped)
            assertEquals(false, field(service, "foregroundStarted"))
            service.onStartCommand(Intent(G2RayVpnService.ACTION_START), 0, 3)
            assertEquals(true, field(service, "foregroundStarted"))
            assertNotNull(shadow.lastForegroundNotification)
            finishCleanup(service)
        }
    }

    @Test fun destructionReleasesGuardAndCancelsQueuedRepair() = runTest {
        withService { service ->
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                setField(service, "vpnInterface", pipe[0])
                setField(service, "desiredConnected", true)
                invoke(service, "restartTunnelAfterAppResume")
                service.onDestroy()
                finishCleanup(service)
                assertNull(field(service, "vpnInterface"))
                assertFalse(pipe[0].fileDescriptor.valid())
                assertFalse(field(service, "pendingStartAfterCleanup") as Boolean)
                assertNull(field(service, "startJob"))
            } finally { pipe.forEach { runCatching { it.close() } } }
        }
    }

    @Test fun revocationReleasesAnErrorGuard() = runTest {
        withService { service ->
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                setField(service, "vpnInterface", pipe[0])
                invoke(service, "failClosed", "Fixture terminal failure")
                finishCleanup(service)
                service.onRevoke()
                finishCleanup(service)
                assertNull(field(service, "vpnInterface"))
                assertFalse(pipe[0].fileDescriptor.valid())
            } finally { pipe.forEach { runCatching { it.close() } } }
        }
    }

    @Test fun captureHasDefaultRoutesWithoutBypassOrAppExemptions() = runTest {
        withService { service ->
            for (ipv4Only in listOf(false, true)) {
                setField(service, "ipv4Only", ipv4Only)
                invoke(service, "establishTunInterface")
                val config = configs.last()
                val routes: List<android.net.RouteInfo> = ReflectionHelpers.getField(config, "routes")
                assertTrue(routes.any { it.destination.toString() == "0.0.0.0/0" })
                assertEquals(!ipv4Only, routes.any { it.destination.prefixLength == 0 && it.destination.address is java.net.Inet6Address })
                assertFalse(ReflectionHelpers.getField<Boolean>(config, "allowBypass"))
                assertEquals(!ipv4Only, ReflectionHelpers.getField<Boolean>(config, "allowIPv6"))
                assertNull(ReflectionHelpers.getField<Any?>(config, "allowedApplications"))
                assertNull(ReflectionHelpers.getField<Any?>(config, "disallowedApplications"))
                assertEquals(listOf("198.18.0.2"), ReflectionHelpers.getField<List<String>>(config, "dnsServers"))
                setField(service, "fastDnsEnabled", false)
                invoke(service, "establishTunInterface")
                assertEquals(listOf("1.1.1.1", "8.8.8.8"), ReflectionHelpers.getField<List<String>>(configs.last(), "dnsServers"))
                setField(service, "fastDnsEnabled", true)
            }
        }
    }

    @Test fun replacementIsEstablishedBeforeOldGuardIsClosed() = runTest {
        withService { service ->
            val old = invoke(service, "installTunInterface", 0L) as ParcelFileDescriptor
            onEstablish = { assertTrue("Hold the old guard during replacement", old.fileDescriptor.valid()) }
            setField(service, "ipv4Only", true)
            val replacement = invoke(service, "installTunInterface", 0L) as ParcelFileDescriptor
            assertFalse(old.fileDescriptor.valid())
            assertTrue(replacement.fileDescriptor.valid())
            assertSame(replacement, field(service, "vpnInterface"))
            assertEquals(true, field(service, "vpnInterfaceIpv4Only"))
        }
    }

    @Test fun failedReplacementKeepsOldGuard() = runTest {
        withService { service ->
            val old = invoke(service, "installTunInterface", 0L) as ParcelFileDescriptor
            refuseInterface = true
            assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                invoke(service, "installTunInterface", 0L)
            }
            assertTrue(old.fileDescriptor.valid())
            assertSame(old, field(service, "vpnInterface"))
        }
    }

    @Test fun stopDuringEstablishRejectsAndClosesTheObsoleteDescriptor() = runTest {
        withService { service ->
            onEstablish = { invoke(service, "stopTunnel") }
            val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                invoke(service, "installTunInterface", 0L)
            }
            assertTrue(error.cause is kotlinx.coroutines.CancellationException)
            assertNull(field(service, "vpnInterface"))
            assertFalse(created[0].fileDescriptor.valid())
            finishCleanup(service)
        }
    }

    @Test fun anIdleErrorGuardAllowsRetryWithoutARecursiveCleanup() = runTest {
        withService { service ->
            invoke(service, "installTunInterface", 0L)
            assertEquals(false, invoke(service, "handleExistingTunnelStart", null))
        }
    }

    @Test @Config(sdk = [Build.VERSION_CODES.S])
    fun alwaysOnStopIsManagedByAndroidAndPolicyIsReported() = runTest {
        withService { service ->
            alwaysOn = true
            lockdown = true
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                setField(service, "vpnInterface", pipe[0])
                setField(service, "desiredConnected", true)
                assertEquals(Service.START_STICKY, service.onStartCommand(Intent(G2RayVpnService.ACTION_STOP), 0, 1))
                assertSame(pipe[0], field(service, "vpnInterface"))
                assertTrue(VpnStateRepository.state.value.alwaysOnVpn == true)
                assertTrue(VpnStateRepository.state.value.blockConnectionsWithoutVpn == true)
            } finally { setField(service, "vpnInterface", null); pipe.forEach { it.close() } }
        }
    }

    @Test fun repairDoesNotReleaseTheInterfaceBeforeRestartCanRun() = runTest {
        withService { service ->
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                setField(service, "vpnInterface", pipe[0])
                setField(service, "desiredConnected", true)
                invoke(service, "restartTunnelAfterAppResume")
                // Before cleanup/restart coroutines run, the guard must still
                // be owned by the service, including a concurrent Stop.
                assertSame(pipe[0], field(service, "vpnInterface"))
                assertTrue(pipe[0].fileDescriptor.valid())
            } finally {
                setField(service, "pendingStartAfterCleanup", false)
                setField(service, "vpnInterface", null)
                pipe.forEach { it.close() }
            }
        }
    }

    @Test fun changingTheExitKeepsTheInterfaceWhileTheEngineRestarts() = runTest {
        withService { service ->
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                // Without a running VPN there is nothing to restart, and none may be started.
                assertEquals(Service.START_STICKY, service.onStartCommand(Intent(G2RayVpnService.ACTION_APPLY_EXIT), 0, 1))
                assertNull(field(service, "vpnInterface"))
                assertNull(field(service, "startJob"))

                setField(service, "vpnInterface", pipe[0])
                setField(service, "desiredConnected", true)
                assertEquals(Service.START_STICKY, service.onStartCommand(Intent(G2RayVpnService.ACTION_APPLY_EXIT), 0, 2))
                assertTrue(field(service, "pendingStartAfterCleanup") as Boolean)
                assertSame(pipe[0], field(service, "vpnInterface"))
                assertTrue(pipe[0].fileDescriptor.valid())
            } finally {
                setField(service, "pendingStartAfterCleanup", false)
                setField(service, "vpnInterface", null)
                pipe.forEach { it.close() }
            }
        }
    }

    private suspend fun TestScope.withService(block: suspend (G2RayVpnService) -> Unit) {
        val service = Robolectric.buildService(G2RayVpnService::class.java).create().get()
        setField(service, "scope", CoroutineScope(backgroundScope.coroutineContext +
            SupervisorJob(backgroundScope.coroutineContext[Job])))
        setField(service, "secureStore\$delegate", lazyOf(fixtureStore(service)))
        setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
            override suspend fun probe() = RunningRouteResult(false, "Unexpected health request")
        })
        try { block(service) } finally {
            setField(service, "pendingStartAfterCleanup", false)
            service.onDestroy()
            finishCleanup(service)
        }
    }

    private fun fixtureStore(service: G2RayVpnService): EncryptedPrefsStore = EncryptedPrefsStore {
        service.getSharedPreferences("vpn-privacy-fixture", android.content.Context.MODE_PRIVATE)
    }

    private suspend fun TestScope.exerciseRetargetedAccount(systemStart: Boolean) {
        withService { service ->
            val store = fixtureStore(service)
            val repository = AccountRepository(store)
            val account = repository.addAccount("Old host", "", "old-fixture")
            val parsed = originProfile("old-fixture", "203.0.113.1")
            val profile = repository.importProfile(account.id, "Old", parsed.rawUri, parsed)
            repository.selectProfile(profile.id)
            repository.updateAccount(account.id, "New host", "", "new-fixture")
            setField(service, "accountRepository\$delegate", lazyOf(repository))
            val request = if (systemStart) Intent(VpnService.SERVICE_INTERFACE) else
                Intent(G2RayVpnService.ACTION_START)
                    .putExtra(G2RayVpnService.EXTRA_ACCOUNT_ID, account.id)
                    .putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, profile.rawUri)
            service.onStartCommand(request, 0, 1)
            finishCleanup(service)

            assertEquals(TunnelState.Blocked, VpnStateRepository.state.value.tunnelState)
            assertTrue(VpnStateRepository.state.value.message.contains("different Codespace"))
            assertNotNull(field(service, "vpnInterface"))
            assertNull(field(service, "activeProfile"))
            assertNull("Do not cache a mismatched route as a usable session", store.getString("last_raw_profile_uri"))
        }
    }

    private fun originProfile(name: String, address: String) = VlessUriParser.parse(
        "vless://00000000-0000-4000-8000-000000000001@$address:443" +
            "?encryption=none&security=tls&type=ws&path=%2Fws" +
            "&sni=$name-443.app.github.dev&host=$name-443.app.github.dev"
    ).getOrThrow()

    private suspend fun TestScope.finishCleanup(service: G2RayVpnService) {
        runCurrent()
        (field(service, "cleanupJob") as? Job)?.join()
        runCurrent()
    }

    companion object {
        private val created = mutableListOf<ParcelFileDescriptor>()
        private val configs = mutableListOf<Any>()
        private var alwaysOn = false
        private var lockdown = false
        private var refuseInterface = false
        private var onEstablish: (() -> Unit)? = null
    }

    @Implements(VpnService.Builder::class)
    class CaptureBuilderShadow {
        @RealObject private lateinit var builder: VpnService.Builder
        // Android's String overloads call a libcore-only InetAddress method
        // absent on the desktop JVM. Exercise the real Builder's InetAddress
        // overloads, preserving its actual route/family/application config.
        @Implementation fun addAddress(address: String, prefix: Int): VpnService.Builder =
            builder.addAddress(java.net.InetAddress.getByName(address), prefix)
        @Implementation fun addRoute(address: String, prefix: Int): VpnService.Builder {
            val parsed = java.net.InetAddress.getByName(address)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return builder.addRoute(parsed, prefix)
            // Old RouteInfo constructors refer to Android-only Inet4Address.ANY.
            // Supply the equivalent explicit gateway in this JVM fixture.
            val routes: MutableList<android.net.RouteInfo> = ReflectionHelpers.getField(builder, "mRoutes")
            routes += android.net.RouteInfo::class.java.getDeclaredConstructor(
                android.net.IpPrefix::class.java, java.net.InetAddress::class.java, String::class.java
            ).apply { isAccessible = true }.newInstance(android.net.IpPrefix(parsed, prefix),
                java.net.InetAddress.getByAddress(ByteArray(parsed.address.size)), null)
            return builder
        }
        @Implementation fun addDnsServer(address: String): VpnService.Builder =
            builder.addDnsServer(java.net.InetAddress.getByName(address))
        // The real one asks the package service, which this fixture does not have.
        @Implementation fun addDisallowedApplication(app: String): VpnService.Builder = builder.also {
            ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(builder, "mConfig"),
                "disallowedApplications", mutableListOf(app))
        }
        @Implementation fun establish(): ParcelFileDescriptor? {
            onEstablish?.invoke()
            val config = ReflectionHelpers.getField<Any>(builder, "mConfig")
            // These two assignments are normally performed by establish()
            // immediately before crossing the Android system-service boundary.
            ReflectionHelpers.setField(config, "routes", ReflectionHelpers.getField<Any>(builder, "mRoutes"))
            ReflectionHelpers.setField(config, "addresses", ReflectionHelpers.getField<Any>(builder, "mAddresses"))
            configs += config
            if (refuseInterface) return null
            val pipe = ParcelFileDescriptor.createPipe()
            created.addAll(pipe)
            return pipe[0]
        }
    }

    @Implements(VpnService::class)
    class PolicyShadow : org.robolectric.shadows.ShadowVpnService() {
        @Implementation(minSdk = 29) fun isAlwaysOn(): Boolean = alwaysOn
        @Implementation(minSdk = 29) fun isLockdownEnabled(): Boolean = lockdown
    }

    private fun field(service: G2RayVpnService, name: String): Any? =
        G2RayVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)

    private fun setField(service: G2RayVpnService, name: String, value: Any?) {
        G2RayVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
    }

    private fun invoke(service: G2RayVpnService, name: String, vararg args: Any?): Any? =
        G2RayVpnService::class.java.declaredMethods.single { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(service, *args)
}
