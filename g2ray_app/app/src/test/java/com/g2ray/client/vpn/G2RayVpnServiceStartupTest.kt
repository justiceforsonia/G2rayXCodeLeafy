package com.g2ray.client.vpn

import android.os.Build
import android.net.Network
import android.net.DnsResolver
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.g2ray.client.data.AccountRepository
import com.g2ray.client.data.QuotaEstimateStore
import com.g2ray.client.G2RayApplication
import com.g2ray.client.data.AccountRepositoryTest.InMemorySecureStore
import com.g2ray.client.model.ActiveVpnEngine
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.CodespaceWakeMode
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.VpnEngineMode
import com.g2ray.client.network.WakeRetryCooldown
import com.g2ray.client.network.CodespaceWakeCoordinator
import com.g2ray.client.network.GitHubCodespaceOutcome
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.network.confirmsStoppedCodespace
import com.g2ray.client.network.GitHubCodespacesApiService
import com.g2ray.client.parser.VlessUriParser
import java.io.Closeable
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Executor
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock
import org.json.JSONObject
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.S], application = G2RayApplication::class, shadows = [
    G2RayVpnServiceStartupTest.EndpointNetworkShadow::class,
    G2RayVpnServiceStartupTest.EndpointResolverShadow::class
])
class G2RayVpnServiceStartupTest {
    @Test
    fun earlyRefusalKeepsTheCoreForAHealthyObserverBackup() = runTest {
        checkObserverStartup(backupReady = true)
    }

    @Test
    fun allRefusedObserversStillReturnRouteFailureAfterOneConfirmation() = runTest {
        checkObserverStartup(backupReady = false)
    }

    private suspend fun TestScope.checkObserverStartup(backupReady: Boolean) {
        var socksChecks = 0
        withRejectedConfigService(runningRouteProbe = RunningRouteProbe {
            socksChecks++
            RunningRouteResult(false, "selected edge refused")
        }) { service, tun, bridge ->
            val repository = AccountRepository(InMemorySecureStore())
            val account = repository.addAccount("Fixture", "", "fixture-space")
            val backup = profile("1.1.1.1")
            repository.importProfile(account.id, "Sibling", backup.rawUri, backup)
            setField(service, "accountRepository\$delegate", lazyOf(repository))
            setField(service, "activeAccountId", account.id)
            setField(service, "seamlessFailoverEnabled", true)
            bridge.rejectedAddresses = emptySet()
            var probes = 0
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    probes++
                    return if (probes > 1 && backupReady) RunningRouteResult(true)
                    else RunningRouteResult(false, "selected edge refused")
                }
            })

            val result = invokeRoute(service, "startEngineAndVerify", profile("8.8.8.8"), tun,
                ActiveVpnEngine.XrayNative, 0L, null)
            assertEquals(2, probes)
            assertEquals(1, socksChecks)
            assertEquals(1, bridge.starts)
            assertEquals(backupReady, result.success)
            assertEquals(if (backupReady) RouteFailureScope.None else RouteFailureScope.XrayRoute, result.failureScope)
        }
    }

    @Test
    fun nativeStartupConfirmsThePacketPathWithoutRestartingHealthyCore() = runTest {
        withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
            bridge.rejectedAddresses = emptySet()
            var probes = 0
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    probes++
                    return if (probes == 1) RunningRouteResult(false, "initial TLS timeout") else RunningRouteResult(true)
                }
            })

            val result = invokeRoute(service, "startEngineAndVerify", profile(), tun, ActiveVpnEngine.XrayNative, 0L, null)

            assertTrue(result.success)
            assertEquals(0L, result.verifiedNetworkGeneration)
            assertEquals(2, probes)
            assertEquals(1, bridge.starts)
            assertTrue(bridge.running)
        }
    }

    @Test
    fun nativeStartupConfirmationStillRejectsABrokenPacketPath() = runTest {
        withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
            bridge.rejectedAddresses = emptySet()
            var probes = 0
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    probes++
                    return RunningRouteResult(false, "packet path still unavailable")
                }
            })

            val result = invokeRoute(service, "startEngineAndVerify", profile(), tun, ActiveVpnEngine.XrayNative, 0L, null)

            assertFalse(result.success)
            assertEquals(RouteFailureScope.PacketEngine, result.failureScope)
            assertEquals(2, probes)
            assertEquals(1, bridge.starts)
        }
    }

    @Test
    fun nativeStartupConfirmationCannotAcceptAnObsoleteNetworkResult() = runTest {
        withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
            bridge.rejectedAddresses = emptySet()
            var probes = 0
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    probes++
                    if (probes == 1) return RunningRouteResult(false, "initial TLS timeout")
                    val generation = G2RayVpnService::class.java.getDeclaredField("underlyingNetworkGeneration")
                        .apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicLong
                    generation.incrementAndGet()
                    return RunningRouteResult(true)
                }
            })

            val result = invokeRoute(service, "startEngineAndVerify", profile(), tun, ActiveVpnEngine.XrayNative, 0L, null)

            assertFalse(result.success)
            assertEquals(RouteFailureScope.DialerBinding, result.failureScope)
            assertEquals(2, probes)
        }
    }

    @Test
    fun nativeStartupConfirmationCannotAcceptAStoppedTunnel() = runTest {
        withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
            bridge.rejectedAddresses = emptySet()
            var probes = 0
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    probes++
                    if (probes == 1) return RunningRouteResult(false, "initial TLS timeout")
                    setField(service, "vpnInterface", null)
                    return RunningRouteResult(true)
                }
            })

            val result = invokeRoute(service, "startEngineAndVerify", profile(), tun, ActiveVpnEngine.XrayNative, 0L, null)

            assertFalse(result.success)
            assertEquals(RouteFailureScope.DialerBinding, result.failureScope)
            assertEquals(2, probes)
        }
    }

    @Test
    fun nativeStartupConfirmationPropagatesCancellationWithoutRestarting() = runTest {
        withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
            bridge.rejectedAddresses = emptySet()
            var probes = 0
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    probes++
                    if (probes == 1) return RunningRouteResult(false, "initial TLS timeout")
                    throw CancellationException("Fixture startup cancelled")
                }
            })

            val error = runCatching {
                invokeRoute(service, "startEngineAndVerify", profile(), tun, ActiveVpnEngine.XrayNative, 0L, null)
            }.exceptionOrNull()

            assertTrue(error is CancellationException)
            assertEquals(2, probes)
            assertEquals(1, bridge.starts)
        }
    }


    @Test
    fun fullPathSuccessOnAnObsoleteStartupNetworkCannotVerifyTheTunnel() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            bridge.rejectedAddresses = emptySet()
            val generation = G2RayVpnService::class.java.getDeclaredField("underlyingNetworkGeneration")
                .apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicLong
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    generation.incrementAndGet()
                    return RunningRouteResult(true)
                }
            })
            val result = invokeRoute(service, "startEngineAndVerify", profile(), tun,
                ActiveVpnEngine.XrayNative, 0L, null)
            assertFalse("A route tested on the old network must not be accepted", result.success)
            assertEquals(RouteFailureScope.DialerBinding, result.failureScope)
            assertEquals(1, bridge.starts)
        }
    }

    @Test
    fun fullPathFailureOnAnObsoleteStartupNetworkDoesNotProbeSocks() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            bridge.rejectedAddresses = emptySet()
            val generation = G2RayVpnService::class.java.getDeclaredField("underlyingNetworkGeneration")
                .apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicLong
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    generation.incrementAndGet()
                    return RunningRouteResult(false, "Fixture old-network failure")
                }
            })
            val result = invokeRoute(service, "startEngineAndVerify", profile(), tun,
                ActiveVpnEngine.XrayNative, 0L, null)
            assertFalse(result.success)
            assertEquals(RouteFailureScope.DialerBinding, result.failureScope)
            assertEquals(1, bridge.starts)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recoveredRouteCannotPublishVerifiedAfterItsNetworkChangesInTheMainQueue() = runTest {
        checkQueuedRecovery(changedNetwork = true)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recoveredRouteOnAnUnchangedNetworkPublishesVerifiedFromTheMainQueue() = runTest {
        checkQueuedRecovery(changedNetwork = false)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.checkQueuedRecovery(changedNetwork: Boolean) {
        val main = HoldFirstDispatch(StandardTestDispatcher(testScheduler))
        Dispatchers.setMain(main)
        try {
            withRejectedConfigService { service, _, bridge ->
                bridge.rejectedAddresses = emptySet()
                setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
                setField(service, "activeProfile", profile())
                setField(service, "desiredConnected", true)
                // runInterruptible uses a real IO thread. Keep the recovery
                // deadline in real time so virtual time cannot race that thread.
                setField(service, "scope", kotlinx.coroutines.CoroutineScope(
                    kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined
                ))
                var probes = 0
                setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                    override suspend fun probe(): RunningRouteResult {
                        probes++
                        return RunningRouteResult(true)
                    }
                })
                G2RayVpnService::class.java.getDeclaredMethod("scheduleRouteRecovery",
                    String::class.java, Long::class.javaPrimitiveType, RouteFailureScope::class.java)
                    .apply { isAccessible = true }.invoke(service, "Fixture recovery", 0L, RouteFailureScope.XrayRoute)
                main.held.await()
                if (changedNetwork) {
                    (G2RayVpnService::class.java.getDeclaredField("underlyingNetworkGeneration")
                        .apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicLong)
                        .incrementAndGet()
                }
                main.release()
                runCurrent()
                assertEquals("Recovery must reach the route before its publication: " +
                    com.g2ray.client.model.VpnStateRepository.state.value.message, 1, bridge.starts)
                assertEquals(!changedNetwork, com.g2ray.client.model.VpnStateRepository.state.value.tunnelVerified)
                assertEquals(!changedNetwork, com.g2ray.client.model.VpnStateRepository.state.value.routeReady)
                if (changedNetwork) {
                    val handoff = G2RayVpnService::class.java.getDeclaredField("networkHandoffJob")
                        .apply { isAccessible = true }.get(service) as kotlinx.coroutines.Job
                    handoff.join()
                    assertTrue(com.g2ray.client.model.VpnStateRepository.state.value.tunnelVerified)
                    assertEquals("Reverify the new path without restarting its healthy core", 1, bridge.starts)
                }
                assertEquals(if (changedNetwork) 2 else 1, probes)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun routeFailureCancelsPendingStandbyWorkInsteadOfWaitingForProviderPolling() = runTest {
        withRejectedConfigService { service, _, _ ->
            val pending = kotlinx.coroutines.Job()
            setField(service, "standbyHandoffJob", pending)
            setField(service, "activeProfile", profile())
            setField(service, "desiredConnected", true)
            G2RayVpnService::class.java.getDeclaredMethod("scheduleRouteRecovery",
                String::class.java, Long::class.javaPrimitiveType, RouteFailureScope::class.java)
                .apply { isAccessible = true }.invoke(service, "Fixture", 10_000L, RouteFailureScope.XrayRoute)
            assertTrue(pending.isCancelled)
            assertFalse(com.g2ray.client.model.VpnStateRepository.state.value.tunnelVerified)
            val recovery = G2RayVpnService::class.java.getDeclaredField("routeRecoveryJob")
                .apply { isAccessible = true }.get(service) as kotlinx.coroutines.Job
            assertTrue(recovery.isActive)
            recovery.cancel()
        }
    }

    private class HoldFirstDispatch(private val delegate: TestDispatcher) : CoroutineDispatcher() {
        val held = CompletableDeferred<Unit>()
        private var task: Pair<CoroutineContext, Runnable>? = null
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (!held.isCompleted) {
                task = context to block
                held.complete(Unit)
            } else delegate.dispatch(context, block)
        }
        fun release() {
            val (context, block) = checkNotNull(task)
            task = null
            delegate.dispatch(context, block)
        }
    }

    @Test
    fun unresolvedPrimaryReturnsARetryableRouteFailureBeforeCoreStartup() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            endpointLookupAction = { throw java.net.UnknownHostException("Fixture DNS unavailable") }
            try {
                val result = invokeRoute(
                    service, "startEngineAndVerify", profile("front.example"), tun,
                    ActiveVpnEngine.XrayNative, 0L, null
                )
                assertFalse(result.success)
                assertTrue(result.retryAllowed)
                assertEquals("EndpointResolution", result.failureScope.name)
                assertTrue(result.error?.contains("Fixture DNS unavailable") == true)
                assertEquals(0, bridge.starts)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun unresolvedPrimaryDoesNotRepeatDnsWithAnotherPacketEngine() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            setField(service, "requestedEngineMode", VpnEngineMode.Auto)
            var lookups = 0
            endpointLookupAction = {
                lookups++
                throw java.net.UnknownHostException("Fixture DNS unavailable")
            }
            try {
                val result = invokeRoute(
                    service, "startBestEngineAndVerify", profile("front.example"), tun,
                    0L, ActiveVpnEngine.Hev, null
                )
                assertFalse(result.success)
                assertTrue(result.retryAllowed)
                assertEquals(1, lookups)
                assertEquals(0, bridge.starts)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun primaryDnsFailureTriesAnUnmeasuredIpBackupBeforeWake() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val repository = backupRepository(service, withWorkingBackup = false)
            bridge.rejectedAddresses = emptySet()
            setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })
            setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                workerWake = { _, _ -> error("Working IP backup must precede Worker wake") },
                githubWake = { _, _ -> error("Working IP backup must precede GitHub wake") }
            )))
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            endpointLookupAction = { throw java.net.UnknownHostException("Fixture DNS unavailable") }
            try {
                val result = invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", profile("front.example"), tun, 0L,
                    "Primary DNS unavailable", RouteFailureScope.XrayRoute,
                    WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
                )
                assertTrue(result.success)
                assertEquals(listOf("203.0.113.2"), bridge.addresses)
                assertEquals("203.0.113.2", repository.profiles.value.single {
                    it.id == repository.activeSelection.value.profileId
                }.address)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun idleWindowWakesBeforeLocalRepairAndDoesNotWakeAgainOnFailure() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val profile = timedCodespaceProfile(service, minutesSinceLastUse = 89)
            bridge.rejectionError = "Temporary tunnel failure"
            var wakeCalls = 0
            setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                workerWake = { _, _ -> error("Direct GitHub mode must not contact the Worker") },
                githubWake = { request, _ ->
                    wakeCalls++
                    assertEquals(0, bridge.starts)
                    assertTrue(request.prioritizeIdleWake)
                    assertEquals(45_000L, request.maxWaitMs)
                    GitHubCodespaceOutcome.Failed("GitHub requested a cooldown", httpCode = 429, retryAfterMs = 30_000L)
                }
            )))

            val result = invokeRoute(
                service, "recoverRouteWithWorkerAttempt", profile, tun, 0L,
                "Full route failed", RouteFailureScope.XrayRoute,
                WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
            )

            assertFalse(result.success)
            assertTrue(result.retryAllowed)
            assertTrue((result.retryAfterMs ?: 0L) > 0L)
            assertEquals(1, wakeCalls)
            assertEquals(1, bridge.starts)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun expiredIdleStatusCheckStillAllowsNormalWakeAfterLocalRepairFails() = runTest {
        withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
            val profile = timedCodespaceProfile(service, 89)
            bridge.rejectedAddresses = setOf(profile.address)
            bridge.rejectionError = "Temporary tunnel failure"
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })
            var statusCalls = 0
            var startCalls = 0
            val github = GitHubCodespaceCoordinator(object : GitHubCodespacesApiService {
                override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    if (++statusCalls == 1) {
                        assertEquals(0, bridge.starts)
                        kotlinx.coroutines.delay(4_000L)
                    }
                    return Response.success(GitHubCodespaceResponse(name = codespaceName, state = "Shutdown"))
                }

                override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    assertEquals(1, bridge.starts)
                    startCalls++
                    bridge.rejectedAddresses = emptySet()
                    return Response.success(GitHubCodespaceResponse(name = codespaceName, state = "Available"))
                }
            }, nowMs = { testScheduler.currentTime })
            setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                workerWake = { _, _ -> error("Direct mode does not call the Worker") },
                githubWake = { request, progress ->
                    github.ensureAvailable(
                        request.codespaceName, request.token, request.maxWaitMs,
                        prioritizeIdleWake = request.prioritizeIdleWake, onProgress = progress
                    )
                },
                nowMs = { testScheduler.currentTime }
            )))

            val result = invokeRoute(
                service, "recoverRouteWithWorkerAttempt", profile, tun, 0L,
                "Full route failed", RouteFailureScope.XrayRoute,
                WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
            )

            assertTrue(result.error, result.success)
            assertEquals(2, statusCalls)
            assertEquals(1, startCalls)
        }
    }

    @Test
    fun idleWindowSkipsPriorityForLocalFailureOutsideTheWindowOrWithAnotherOrigin() = runTest {
        val cases = listOf(
            Triple(89, RouteFailureScope.PacketEngine, "fixture-space-443.app.github.dev"),
            Triple(83, RouteFailureScope.XrayRoute, "fixture-space-443.app.github.dev"),
            Triple(89, RouteFailureScope.XrayRoute, "other-space-443.app.github.dev")
        )
        for ((ageMinutes, failure, origin) in cases) {
            withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
                val profile = timedCodespaceProfile(service, ageMinutes, origin)
                bridge.rejectedAddresses = emptySet()
                setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                    override suspend fun probe() = RunningRouteResult(true)
                })
                setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                    workerWake = { _, _ -> error("Successful local repair does not require a wake") },
                    githubWake = { _, _ -> error("Local repair must go first for this failure") }
                )))
                setField(service, "githubCoordinator\$delegate", lazyOf(statusOnlyGitHub("Available")))

                val result = invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", profile, tun, 0L,
                    "Initial route failed", failure,
                    WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
                )

                if (origin == "other-space-443.app.github.dev") {
                    assertFalse(result.retryAllowed)
                    assertEquals(RouteFailureScope.Configuration, result.failureScope)
                    assertEquals(0, bridge.starts)
                } else {
                    assertTrue("$failure at age $ageMinutes: ${result.error}", result.success)
                    assertEquals(1, bridge.starts)
                }
            }
        }
    }

    @Test
    fun successfulIdleWakeCanRecoverTheExistingCoreWithoutRestartingIt() = runTest {
        withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
            val profile = timedCodespaceProfile(service, 89)
            bridge.rejectedAddresses = emptySet()
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })
            assertTrue(invokeRoute(service, "startEngineAndVerify", profile, tun, ActiveVpnEngine.XrayNative, 0L, null).success)
            var wakeCalls = 0
            setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                workerWake = { _, _ -> error("Direct GitHub wake must not contact the Worker") },
                githubWake = { request, _ ->
                    wakeCalls++
                    assertTrue(request.prioritizeIdleWake)
                    GitHubCodespaceOutcome.Ready(GitHubCodespaceResponse(name = "fixture-space", state = "Available"))
                }
            )))

            val result = invokeRoute(
                service, "recoverRouteWithWorkerAttempt", profile, tun, 0L,
                "Full route failed", RouteFailureScope.XrayRoute,
                WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
            )

            assertTrue(result.success)
            assertEquals(1, wakeCalls)
            assertEquals(1, bridge.starts)
        }
    }

    @Test
    fun failedStartupWakesOnlyAConfirmedStoppedOriginBeforeLocalRepair() = runTest {
        data class Case(val name: String?, val state: String, val pending: Boolean?, val wake: Boolean)
        val cases = listOf(
            Case("fixture-space", "Shutdown", false, true),
            Case("fixture-space", "Available", false, false),
            Case("fixture-space", "Stopped", true, false),
            Case("fixture-space", "Stopped", null, false),
            Case("other-space", "Stopped", false, false),
            Case(null, "Stopped", false, false)
        )
        for (case in cases) {
            withRejectedConfigService(RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
                val profile = timedCodespaceProfile(service, 83)
                bridge.rejectedAddresses = emptySet()
                setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                    override suspend fun probe() = if (bridge.running) RunningRouteResult(true)
                    else RunningRouteResult(false, "No running core", failureScope = RouteFailureScope.XrayRoute)
                })
                var reads = 0
                var wakes = 0
                val github = GitHubCodespaceCoordinator(object : GitHubCodespacesApiService {
                    override suspend fun getCodespace(
                        codespaceName: String, authorization: String
                    ): Response<GitHubCodespaceResponse> {
                        assertEquals("fixture-space", codespaceName)
                        assertEquals(0, bridge.starts)
                        reads++
                        return Response.success(GitHubCodespaceResponse(
                            name = case.name, state = case.state, pending_operation = case.pending
                        ))
                    }

                    override suspend fun startCodespace(codespaceName: String, authorization: String):
                        Response<GitHubCodespaceResponse> = error("The status check must not start a host")
                })
                setField(service, "githubCoordinator\$delegate", lazyOf(github))
                setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                    workerWake = { _, _ -> error("Direct GitHub mode does not contact the Worker") },
                    githubWake = { request, _ ->
                        assertEquals(0, bridge.starts)
                        assertTrue(request.prioritizeIdleWake)
                        wakes++
                        GitHubCodespaceOutcome.Ready(GitHubCodespaceResponse(name = "fixture-space", state = "Available"))
                    }
                )))
                val result = invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", profile, tun, 0L,
                    "Initial route failed", RouteFailureScope.XrayRoute,
                    WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, true
                )
                assertTrue(result.error, result.success)
                assertEquals(1, reads)
                assertEquals(if (case.wake) 1 else 0, wakes)
                assertEquals(1, bridge.starts)
            }
        }
    }

    private fun statusOnlyGitHub(state: String) = GitHubCodespaceCoordinator(object : GitHubCodespacesApiService {
        override suspend fun getCodespace(codespaceName: String, authorization: String) =
            Response.success(GitHubCodespaceResponse(name = codespaceName, state = state, pending_operation = false))

        override suspend fun startCodespace(codespaceName: String, authorization: String):
            Response<GitHubCodespaceResponse> = error("A status read must not start a host")
    })

    @Test
    fun aServerThatStopsDuringUseIsWokenFirstAndTheSelectedRouteIsKept() = runTest {
        for ((state, budgetMs) in listOf("Shutdown" to 45_000L, "ShuttingDown" to 180_000L)) {
            withRejectedConfigService(RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
                val profile = timedCodespaceProfile(service, minutesSinceLastUse = 1)
                val repository = AccountRepository::class.java.cast(
                    (G2RayVpnService::class.java.getDeclaredField("accountRepository\$delegate")
                        .apply { isAccessible = true }.get(service) as Lazy<*>).value
                )!!
                val accountId = repository.accounts.value.single().id
                val backup = profile("203.0.113.3")
                val selected = repository.importProfile(accountId, "Selected", profile.rawUri, profile)
                repository.importProfile(accountId, "Backup", backup.rawUri, backup)
                repository.selectProfile(selected.id)
                // Without a server the selected route fails; only the fixture's backup would connect.
                bridge.rejectedAddresses = setOf(profile.address)
                bridge.rejectionError = "Temporary tunnel failure"
                setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                    override suspend fun probe() = if (bridge.running) RunningRouteResult(true)
                    else RunningRouteResult(false, "No running core", failureScope = RouteFailureScope.XrayRoute)
                })
                setField(service, "githubCoordinator\$delegate", lazyOf(statusOnlyGitHub(state)))
                var wakes = 0
                setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                    workerWake = { _, _ -> error("Direct GitHub mode does not contact the Worker") },
                    githubWake = { request, _ ->
                        assertEquals("no local repair can help before the wake", 0, bridge.starts)
                        assertEquals(state == "Shutdown", request.prioritizeIdleWake)
                        assertTrue("$state: ${request.maxWaitMs}", request.maxWaitMs in budgetMs - 5_000L..budgetMs)
                        wakes++
                        bridge.rejectedAddresses = emptySet()
                        GitHubCodespaceOutcome.Ready(GitHubCodespaceResponse(name = "fixture-space", state = "Available"))
                    }
                )))
                val result = invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", profile, tun, 0L,
                    "Full route failed", RouteFailureScope.XrayRoute,
                    WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
                )
                assertTrue("$state: ${result.error}", result.success)
                assertEquals(1, wakes)
                assertFalse("$state: ${bridge.addresses}", "203.0.113.3" in bridge.addresses)
                assertEquals(selected.id, repository.activeSelection.value.profileId)
            }
        }
    }

    /** A running core whose route has just failed, and what the test can see and do. */
    private class FailedRoute(
        val bridge: RejectingBridge, val asked: List<String>,
        val recover: suspend (RouteFailureScope) -> RunningRouteResult, val verify: suspend () -> RunningRouteResult
    )

    /** The route works when [routeWorks] says so, and the gateways answer when [accept] does. */
    private suspend fun TestScope.withFailedRoute(
        gateways: List<String> = listOf("198.51.100.3"),
        routeWorks: (RejectingBridge) -> Boolean,
        fullPathWorks: (RejectingBridge) -> Boolean = routeWorks,
        accept: (asked: List<String>) -> Boolean,
        onStatusRead: (RejectingBridge) -> Unit = {},
        check: suspend FailedRoute.() -> Unit
    ) {
        var works: () -> Boolean = { true }
        var pathWorks: () -> Boolean = { true }
        withRejectedConfigService(RunningRouteProbe {
            if (works()) RunningRouteResult(true) else RunningRouteResult(false, "No answer", failureScope = RouteFailureScope.XrayRoute)
        }) { service, tun, bridge ->
            val profile = timedCodespaceProfile(service, minutesSinceLastUse = 1)
            val repository = AccountRepository::class.java.cast(
                (G2RayVpnService::class.java.getDeclaredField("accountRepository\$delegate")
                    .apply { isAccessible = true }.get(service) as Lazy<*>).value
            )!!
            val accountId = repository.accounts.value.single().id
            for (address in gateways) profile(address, origin = "fixture-space-443.app.github.dev").let {
                repository.importProfile(accountId, address, it.rawUri, it)
            }
            bridge.rejectedAddresses = emptySet()
            bridge.life = 0L
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = if (pathWorks()) RunningRouteResult(true) else RunningRouteResult(false, "No answer")
            })
            setField(service, "activeProfile", profile)
            setField(service, "githubCoordinator\$delegate", lazyOf(GitHubCodespaceCoordinator(
                object : GitHubCodespacesApiService {
                    override suspend fun getCodespace(codespaceName: String, authorization: String):
                        Response<GitHubCodespaceResponse> {
                        onStatusRead(bridge)
                        return Response.success(GitHubCodespaceResponse(
                            name = codespaceName, state = "Available", pending_operation = false
                        ))
                    }

                    override suspend fun startCodespace(codespaceName: String, authorization: String):
                        Response<GitHubCodespaceResponse> = error("The server runs, nothing may start it")
                }
            )))
            assertTrue(invokeRoute(service, "startEngineAndVerify", profile, tun, ActiveVpnEngine.XrayNative, 0L, null).success)
            works = { routeWorks(bridge) }
            pathWorks = { fullPathWorks(bridge) }
            val asked = mutableListOf<String>()
            val answer: suspend (InetSocketAddress, (Closeable) -> Unit) -> Boolean = { gateway, _ ->
                asked += gateway.hostString
                accept(asked).also { if (!it) ShadowSystemClock.advanceBy(Duration.ofSeconds(1)) }
            }
            setField(service, "gatewayAccepts", answer)
            FailedRoute(
                bridge, asked,
                recover = { scope ->
                    invokeRoute(
                        service, "recoverRouteWithWorkerAttempt", profile, tun, 0L, "Full route failed", scope,
                        WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
                    )
                },
                verify = { invokeRoute(service, "verifyRouteAfterTransition") }
            ).check()
        }
    }

    @Test
    fun aSignalGapKeepsTheCoreAndItsConnections() = runTest {
        // Unknown is the scope of an automatic retry.
        for (scope in listOf(RouteFailureScope.XrayRoute, RouteFailureScope.Unknown)) {
            var signal = false
            withFailedRoute(routeWorks = { signal }, accept = { asked -> signal = asked.size > 20; signal }) {
                val result = recover(scope)
                assertTrue(result.error, result.success)
                assertEquals("a restart would break every open connection", 1, bridge.starts)
                assertEquals(setOf("203.0.113.1", "198.51.100.3"), asked.toSet())
            }
        }
    }

    @Test
    fun checksInsideASignalGapDoNotCount() = runTest {
        // After a gap the core needs some seconds: the first check on the working line fails too.
        for ((failing, success) in listOf(1 to true, 2 to false)) {
            var signal = false
            var checks = 0
            withFailedRoute(
                routeWorks = { signal && checks > failing },
                fullPathWorks = { if (signal) checks++; signal && checks > failing },
                accept = { asked -> signal = asked.size > 20; signal }
            ) {
                assertEquals("$failing failed checks after the gap", success, verify().success)
                assertEquals(2, checks)
                assertEquals(1, bridge.starts)
            }
        }
    }

    @Test
    fun aDeadServerOnAWorkingLineIsNoticedAsSoonAsBefore() = runTest {
        var checks = 0
        withFailedRoute(routeWorks = { false }, fullPathWorks = { checks++; false }, accept = { true }) {
            val startedAt = testScheduler.currentTime
            assertEquals(RouteFailureScope.XrayRoute, verify().failureScope)
            assertEquals(2, checks)
            assertEquals(1, asked.size)
            assertEquals(1_500L, testScheduler.currentTime - startedAt)
        }
    }

    @Test
    fun aLineThatReturnsBetweenTwoChecksIsNotABrokenPacketPath() = runTest {
        for ((failing, checksNeeded) in listOf(1 to 2, 99 to 4)) {
            var checks = 0
            withFailedRoute(routeWorks = { true }, fullPathWorks = { ++checks > failing }, accept = { true }) {
                val result = verify()
                assertEquals(failing == 1, result.success)
                if (!result.success) assertEquals(RouteFailureScope.PacketEngine, result.failureScope)
                assertEquals(checksNeeded, checks)
                assertEquals(1, bridge.starts)
            }
        }
    }

    @Test
    fun aDeadRouteOnAWorkingLineIsRepairedAtOnce() = runTest {
        withFailedRoute(routeWorks = { it.starts > 1 }, accept = { true }) {
            val startedAt = testScheduler.currentTime
            val result = recover(RouteFailureScope.XrayRoute)
            assertTrue(result.error, result.success)
            assertEquals(2, bridge.starts)
            assertEquals(1, asked.size)
            assertTrue(testScheduler.currentTime - startedAt < 1_500L)
        }
    }

    @Test
    fun oneSilentGatewayDoesNotCountAsASignalGap() = runTest {
        withFailedRoute(routeWorks = { it.starts > 1 }, accept = { it.last() != "203.0.113.1" }) {
            val result = recover(RouteFailureScope.XrayRoute)
            assertTrue(result.error, result.success)
            assertEquals(2, bridge.starts)
            assertEquals(listOf("203.0.113.1", "198.51.100.3"), asked)
        }
        withFailedRoute(gateways = emptyList(), routeWorks = { it.starts > 1 }, accept = { false }) {
            val result = recover(RouteFailureScope.XrayRoute)
            assertTrue(result.error, result.success)
            assertEquals(2, bridge.starts)
            assertEquals("another gateway is needed to tell them apart", emptyList<String>(), asked)
        }
    }

    @Test
    fun aLongOutageGetsOneRepairAndThenOnlyTheLineCounts() = runTest {
        var signal = false
        var statusReads = 0
        withFailedRoute(
            gateways = listOf("198.51.100.3", "192.0.2.5"), routeWorks = { signal }, accept = { signal },
            onStatusRead = { statusReads++ }
        ) {
            val startedAt = testScheduler.currentTime
            assertEquals("The internet connection is silent.", recover(RouteFailureScope.XrayRoute).error)
            val waitedMs = testScheduler.currentTime - startedAt
            assertTrue("waited $waitedMs ms", waitedMs in 20_000L..70_000L)
            assertEquals("one repair, and no other route on a dead line", 2, bridge.starts)
            repeat(3) { assertEquals("The internet connection is silent.", recover(RouteFailureScope.Unknown).error) }
            assertEquals("the running core continues by itself", 2, bridge.starts)
            assertEquals(0, statusReads)

            signal = true
            val result = recover(RouteFailureScope.Unknown)
            assertTrue(result.error, result.success)
            assertEquals(2, bridge.starts)
        }
    }

    @Test
    fun aServerThatStoppedDuringTheOutageIsLookedUpAtOnce() = runTest {
        var signal = false
        var statusReads = 0
        withFailedRoute(routeWorks = { it.starts > 2 }, accept = { signal }, onStatusRead = { statusReads++ }) {
            assertEquals("The internet connection is silent.", recover(RouteFailureScope.XrayRoute).error)
            signal = true
            val result = recover(RouteFailureScope.Unknown)
            assertTrue(result.error, result.success)
            assertEquals(1, statusReads)
            assertEquals(3, bridge.starts)
        }
    }

    @Test
    fun aRepairDuringASilentLineCanStillSucceed() = runTest {
        withFailedRoute(routeWorks = { it.starts > 1 }, accept = { false }) {
            val result = recover(RouteFailureScope.XrayRoute)
            assertTrue(result.error, result.success)
            assertEquals(2, bridge.starts)
        }
    }

    @Test
    fun transfersThatMoveAgainWhileGitHubIsAskedNeedNoRestart() = runTest {
        for ((bytes, starts) in listOf(40_000L to 1, 10_000L to 2)) {
            withFailedRoute(
                routeWorks = { it.starts > 1 || (it.life ?: 0L) >= 40_000L }, accept = { true },
                onStatusRead = { it.life = bytes }
            ) {
                val result = recover(RouteFailureScope.XrayRoute)
                assertTrue(result.error, result.success)
                assertEquals("after $bytes bytes", starts, bridge.starts)
            }
        }
    }

    @Test
    fun theLineIsCheckedThroughGatewaysOfDifferentNetworks() {
        val saved = listOf("203.0.113.9", "gateway.example", "198.51.100.3", "198.51.7.4", "192.0.2.5", "10.1.0.1", "192.0.2.5")
        val gateways = G2RayVpnService.lineCheckGateways(profile("203.0.113.1"), saved.asSequence().map { profile(it) })
        assertEquals(
            listOf("203.0.113.1", "198.51.100.3", "192.0.2.5", "10.1.0.1", "203.0.113.9", "198.51.7.4"),
            gateways.map { it.hostString }
        )
        assertEquals(12, G2RayVpnService.lineCheckGateways(
            profile("203.0.113.1"), (1..40).asSequence().map { profile("10.$it.0.1") }
        ).size)
    }

    @Test
    fun unresolvedBackupDoesNotPreventTryingTheNextIpProfile() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val repository = AccountRepository(InMemorySecureStore())
            val account = repository.addAccount("Fixture", "", "fixture-space")
            listOf(profile("unresolved.example"), profile("203.0.113.3")).forEach { backup ->
                repository.importProfile(account.id, backup.address, backup.rawUri, backup)
            }
            setField(service, "accountRepository\$delegate", lazyOf(repository))
            setField(service, "activeAccountId", account.id)
            setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
            bridge.rejectedAddresses = emptySet()
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            endpointLookupAction = { throw java.net.UnknownHostException("Fixture DNS unavailable") }
            try {
                val result = invokeOptionalRoute(service, "tryAlternativeStoredProfiles", profile(), tun, 0L, 6)
                assertTrue(result?.success == true)
                assertEquals(listOf("203.0.113.3"), bridge.addresses)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun cancelledEndpointResolutionNeverStartsOrRecoversAnotherEngine() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            val startup = async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                invokeRoute(service, "startBestEngineAndVerify", profile("front.example"), tun,
                    0L, ActiveVpnEngine.Hev, null)
            }
            endpointLookupAction = { startup.cancel(kotlinx.coroutines.CancellationException("Fixture stop")) }
            try {
                startup.start()
                val failure = runCatching { startup.await() }.exceptionOrNull()
                assertTrue(failure is kotlinx.coroutines.CancellationException)
            } finally {
                assertEquals(0, bridge.starts)
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun preWakeRouteBudgetSkipsUnresolvedBackupsAndReachesTheIpRoute() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val repository = wakeConfiguredBackupRepository(service, withIpBackup = true)
            bridge.rejectedAddresses = emptySet()
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            endpointLookupAction = { throw java.net.UnknownHostException("Fixture DNS unavailable") }
            try {
                val result = invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", profile("front.example"), tun, 0L,
                    "Primary DNS unavailable", RouteFailureScope.EndpointResolution,
                    WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
                )
                assertTrue(result.success)
                assertEquals(listOf("203.0.113.3"), bridge.addresses)
                assertEquals("203.0.113.3", repository.profiles.value.single {
                    it.id == repository.activeSelection.value.profileId
                }.address)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun networkChangeWhileResolvingABackupReturnsBeforeWake() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            wakeConfiguredBackupRepository(service, withIpBackup = false)
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            val generation = G2RayVpnService::class.java.getDeclaredField("underlyingNetworkGeneration")
                .apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicLong
            var lookups = 0
            endpointLookupAction = {
                lookups++
                if (lookups == 2) generation.incrementAndGet()
                throw java.net.UnknownHostException("Fixture DNS unavailable")
            }
            try {
                val result = invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", profile("front.example"), tun, 0L,
                    "Primary DNS unavailable", RouteFailureScope.EndpointResolution,
                    WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
                )
                assertFalse(result.success)
                assertTrue(result.retryAllowed)
                assertEquals(RouteFailureScope.DialerBinding, result.failureScope)
                assertEquals(2, lookups)
                assertEquals(0, bridge.starts)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    private fun wakeConfiguredBackupRepository(
        service: G2RayVpnService, withIpBackup: Boolean
    ): AccountRepository {
        val repository = AccountRepository(InMemorySecureStore())
        val account = repository.addAccount("Fixture", "", "fixture-space", wakeMode = CodespaceWakeMode.GITHUB_DIRECT)
        repository.addApiKey(account.id, "Fixture", "fixture-only-token", kind = ApiKeyKind.GITHUB_TOKEN)
        val backups = listOfNotNull(profile("unresolved.example"), profile("203.0.113.3").takeIf { withIpBackup })
        backups.forEach { backup -> repository.importProfile(account.id, backup.address, backup.rawUri, backup) }
        setField(service, "accountRepository\$delegate", lazyOf(repository))
        setField(service, "activeAccountId", account.id)
        setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
        setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
            workerWake = { _, _ -> error("Route/DNS recovery must precede Worker wake") },
            githubWake = { _, _ -> error("Route/DNS recovery must precede GitHub wake") }
        )))
        return repository
    }

    @Test
    fun skippedDnsBackupDoesNotIncreaseTheActualPreWakeRouteAttemptLimit() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val repository = wakeConfiguredBackupRepository(service, withIpBackup = true)
            val next = profile("203.0.113.4")
            repository.importProfile(repository.activeSelection.value.accountId!!, "Next", next.rawUri, next)
            bridge.rejectedAddresses = setOf("203.0.113.3")
            bridge.rejectionError = "Fixture temporary network failure"
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            endpointLookupAction = { throw java.net.UnknownHostException("Fixture DNS unavailable") }
            try {
                val result = invokeOptionalRoute(service, "tryAlternativeStoredProfiles", profile(), tun, 0L, 1)
                assertFalse(result?.success == true)
                assertTrue(result?.retryAllowed == true)
                assertEquals("Only one actual route may be tried before wake", listOf("203.0.113.3"), bridge.addresses)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun singlePreWakeAttemptKeepsTheHighestRankedRouteWhenAllBackupsUseWs() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val repository = AccountRepository(InMemorySecureStore())
            val account = repository.addAccount("Fixture", "", "fixture-space")
            listOf("203.0.113.3", "203.0.113.4").forEach { address ->
                val backup = VlessUriParser.parse(
                    profile(address).rawUri.replace("type=xhttp", "type=ws").replace("alpn=h2", "alpn=http%2F1.1")
                ).getOrThrow()
                repository.importProfile(account.id, address, backup.rawUri, backup)
            }
            setField(service, "accountRepository\$delegate", lazyOf(repository))
            setField(service, "activeAccountId", account.id)
            setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
            bridge.rejectedAddresses = emptySet()
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })
            val result = invokeOptionalRoute(service, "tryAlternativeStoredProfiles", profile(), tun, 0L, 1)
            assertTrue(result?.success == true)
            assertEquals(listOf("203.0.113.3"), bridge.addresses)
        }
    }

    @Test
    fun lifecycleChangedDuringEndpointDnsNeverStartsTheCore() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            endpointLookupAction = { setField(service, "vpnInterface", null) }
            try {
                val result = invokeRoute(
                    service, "startEngineAndVerify", profile("front.example"), tun,
                    ActiveVpnEngine.XrayNative, 0L, null
                )
                assertFalse(result.success)
                assertEquals("A stale DNS completion started an obsolete core", 0, bridge.starts)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun networkChangedDuringEndpointDnsNeverStartsTheOldNetworkCore() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            val generation = G2RayVpnService::class.java.getDeclaredField("underlyingNetworkGeneration")
                .apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicLong
            endpointLookupAction = { generation.incrementAndGet() }
            try {
                val result = invokeRoute(
                    service, "startEngineAndVerify", profile("front.example"), tun,
                    ActiveVpnEngine.XrayNative, 0L, null
                )
                assertFalse(result.success)
                assertEquals(RouteFailureScope.DialerBinding, result.failureScope)
                assertEquals(0, bridge.starts)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun endpointDnsNetworkChangeDoesNotTriggerAutoPacketEngineFallback() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            SocketProtector.vpnService = service
            SocketProtector.updateUnderlyingNetwork(Shadow.newInstanceOf(Network::class.java))
            setField(service, "requestedEngineMode", VpnEngineMode.Auto)
            val generation = G2RayVpnService::class.java.getDeclaredField("underlyingNetworkGeneration")
                .apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicLong
            var lookups = 0
            endpointLookupAction = {
                lookups++
                generation.incrementAndGet()
            }
            try {
                val result = invokeRoute(
                    service, "startBestEngineAndVerify", profile("front.example"), tun,
                    0L, ActiveVpnEngine.Hev, null
                )
                assertFalse(result.success)
                assertTrue("A network change must remain retryable", result.retryAllowed)
                assertEquals(RouteFailureScope.DialerBinding, result.failureScope)
                assertEquals("Physical-network changes are not packet-engine failures", 1, lookups)
                assertEquals(0, bridge.starts)
            } finally {
                endpointLookupAction = null
                SocketProtector.vpnService = null
                SocketProtector.updateUnderlyingNetwork(null)
            }
        }
    }

    @Test
    fun rejectedCoreConfigDoesNotTryTheOtherPacketEngine() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val result = invokeRoute(
                service, "startBestEngineAndVerify", profile(), tun, 0L, ActiveVpnEngine.Hev, null
            )

            assertFalse(result.retryAllowed)
            assertEquals(RouteFailureScope.Configuration, result.failureScope)
            assertEquals(1, bridge.starts)
        }
    }

    @Test
    fun configRejectionDuringRecoveryStopsBeforeWakeOrFurtherRestarts() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val repository = AccountRepository(InMemorySecureStore())
            val account = repository.addAccount(
                "Fixture", "", "fixture-space", wakeMode = CodespaceWakeMode.GITHUB_DIRECT
            )
            repository.addApiKey(
                account.id, "Fixture", secret = "fixture-only-token", kind = ApiKeyKind.GITHUB_TOKEN
            )
            setField(service, "accountRepository\$delegate", lazyOf(repository))
            setField(service, "activeAccountId", account.id)
            setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                workerWake = { _, _ -> error("Rejected config must not call Worker") },
                githubWake = { _, _ -> error("Rejected config must not call GitHub") }
            )))
            val result = invokeRoute(
                service, "recoverRouteWithWorkerAttempt", profile(), tun, 0L,
                "Initial route timed out", RouteFailureScope.XrayRoute,
                WakeRetryCooldown(SystemClock::elapsedRealtime), SystemClock.elapsedRealtime() + 180_000L, false
            )

            assertFalse(result.retryAllowed)
            assertEquals(RouteFailureScope.Configuration, result.failureScope)
            assertEquals(1, bridge.starts)
        }
    }

    @Test
    fun malformedBackupDoesNotPreventTryingTheNextProfile() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val repository = backupRepository(service, withWorkingBackup = true)
            bridge.rejectedAddresses = setOf("203.0.113.2")
            setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })

            val result = invokeOptionalRoute(service, "tryAlternativeStoredProfiles", profile(), tun, 0L, 6)

            assertTrue(result?.success == true)
            assertEquals(listOf("203.0.113.2", "203.0.113.3"), bridge.addresses)
            assertEquals("203.0.113.3", repository.profiles.value.single {
                it.id == repository.activeSelection.value.profileId
            }.address)
        }
    }

    @Test
    fun diagnosticFailoverUsesVerifiedBackupWithoutPromotingIt() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val repository = backupRepository(service, withWorkingBackup = true)
            val selection = repository.activeSelection.value
            val selected = repository.profiles.value.single { it.id == selection.profileId }
            val primary = VlessUriParser.parse(selected.rawUri).getOrThrow()
            assertEquals("203.0.113.2", primary.address)
            bridge.rejectedAddresses = setOf(primary.address)
            setField(service, "diagnosticLifecycleToken", 0L)
            setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })

            val result = invokeOptionalRoute(service, "tryAlternativeStoredProfiles", primary, tun, 0L, 6)

            assertTrue(result?.success == true)
            assertEquals(listOf("203.0.113.3"), bridge.addresses)
            assertEquals(selection, repository.activeSelection.value)
        }
    }

    @Test
    fun allMalformedBackupsDoNotOverrideTheOriginalRoutesRetryPolicy() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            backupRepository(service, withWorkingBackup = false)

            val result = invokeOptionalRoute(service, "tryAlternativeStoredProfiles", profile(), tun, 0L, 6)

            assertNull(result)
            assertEquals(1, bridge.starts)
        }
    }

    private fun backupRepository(service: G2RayVpnService, withWorkingBackup: Boolean): AccountRepository {
        val repository = AccountRepository(InMemorySecureStore())
        val account = repository.addAccount("Fixture", "https://worker.example", "fixture-space")
        val malformed = profile("203.0.113.2", extra = "{\"xmux\":{\"maxConnections\":\"invalid\"}}")
        repository.importProfile(account.id, "Bad backup", malformed.rawUri, malformed)
        if (withWorkingBackup) {
            val working = profile("203.0.113.3")
            repository.importProfile(account.id, "Good backup", working.rawUri, working)
        }
        setField(service, "accountRepository\$delegate", lazyOf(repository))
        setField(service, "activeAccountId", account.id)
        return repository
    }

    private fun timedCodespaceProfile(
        service: G2RayVpnService,
        minutesSinceLastUse: Int,
        origin: String = "fixture-space-443.app.github.dev"
    ): G2RayProfile {
        val repository = AccountRepository(InMemorySecureStore())
        val account = repository.addAccount("Fixture", "", "fixture-space", wakeMode = CodespaceWakeMode.GITHUB_DIRECT)
        repository.addApiKey(account.id, "Fixture", secret = "fixture-only-token", kind = ApiKeyKind.GITHUB_TOKEN)
        setField(service, "accountRepository\$delegate", lazyOf(repository))
        setField(service, "activeAccountId", account.id)
        setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
        val timer = CodespaceIdleWakeTimer().apply {
            observe(
                IdleWakeTarget(0, account.id, "fixture-space"),
                GitHubCodespaceResponse(
                    name = "fixture-space", state = "Available",
                    last_used_at = "2030-01-01T00:00:00Z", idle_timeout_minutes = 89
                ),
                wallMs = 1_893_456_000_000L + minutesSinceLastUse * 60_000L,
                elapsedMs = SystemClock.elapsedRealtime()
            )
        }
        setField(service, "codespaceIdleWakeTimer", timer)
        return profile(origin = origin)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun diagnosticAndStaleIdleSessionsCannotTriggerRemoteMutations() = runTest {
        val wallMs = System.currentTimeMillis()
        fun minutesAgo(minutes: Int) = java.time.Instant.ofEpochMilli(wallMs - minutes * 60_000L).toString()
        val status = GitHubCodespaceResponse(
            name = "fixture-primary", state = "Available", pending_operation = false,
            last_used_at = minutesAgo(2), idle_timeout_minutes = 89
        )
        withStandbyFixture(status) { service, _, bridge, repository, _, _ ->
            val selection = repository.activeSelection.value
            val backupId = repository.accounts.value.single { it.codespaceName == "fixture-backup" }.id
            repository.addApiKey(backupId, "Fixture", "backup-fixture", kind = ApiKeyKind.GITHUB_TOKEN)
            val timer = CodespaceIdleWakeTimer().apply {
                observe(IdleWakeTarget(0L, checkNotNull(selection.accountId), "fixture-primary"),
                    status.copy(last_used_at = minutesAgo(87)), wallMs, SystemClock.elapsedRealtime())
            }
            setField(service, "codespaceIdleWakeTimer", timer)
            setField(service, "desiredConnected", true)
            val method = G2RayVpnService::class.java.getDeclaredMethod("maybeLaunchStandbyBackupHandoff")
                .apply { isAccessible = true }
            val job = G2RayVpnService::class.java.getDeclaredField("standbyHandoffJob")
                .apply { isAccessible = true }
            setField(service, "diagnosticLifecycleToken", 0L)
            method.invoke(service)
            assertNull(job.get(service))
            setField(service, "diagnosticLifecycleToken", null)
            val unreadable = lazy<QuotaEstimateStore> { throw java.security.KeyStoreException("fixture unavailable") }
            setField(service, "quotaEstimates\$delegate", unreadable)
            method.invoke(service)
            assertNull("Unreadable storage cannot authorize a handoff", job.get(service))
            setField(service, "quotaEstimates\$delegate", lazyOf(QuotaEstimateStore(InMemorySecureStore())))
            method.invoke(service)
            assertTrue(job.get(service) is kotlinx.coroutines.Job)
            runCurrent()
            assertNull(job.get(service))
            assertEquals(0, bridge.starts)
            assertEquals(selection, repository.activeSelection.value)
        }
    }

    @Test
    fun stoppedPrimaryVerifiesStandbyWithoutChangingSavedSelectionOrStartingEitherCodespace() = runTest {
        withStandbyFixture { service, tun, bridge, repository, primary, backup ->
            bridge.rejectedAddresses = emptySet()
            val selection = repository.activeSelection.value
            val savedProfiles = repository.profiles.value
            val route = withContext(Dispatchers.Default) {
                invokeOptionalRoute(service, "tryStandbyAfterShutdown", primary, tun, 0L,
                    SystemClock.elapsedRealtime() + 30_000L)
            }
            assertTrue("Verified standby failed after starting ${bridge.addresses}", route?.success == true)
            assertEquals(listOf(backup.address), bridge.addresses)
            assertEquals(selection, repository.activeSelection.value)
            assertEquals(savedProfiles, repository.profiles.value)
            val activeAccount = G2RayVpnService::class.java.getDeclaredField("activeAccountId").apply { isAccessible = true }
            assertEquals(savedProfiles.single { it.rawUri == backup.rawUri }.accountId, activeAccount.get(service))
        }
    }

    @Test
    fun deletedStandbyCannotBeCommittedByALateVerification() = runTest {
        withStandbyFixture { service, tun, bridge, repository, primary, backup ->
            bridge.rejectedAddresses = emptySet()
            val selection = repository.activeSelection.value
            val removed = repository.profiles.value.single { it.rawUri == backup.rawUri }
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    repository.deleteProfile(removed.id)
                    return RunningRouteResult(true)
                }
            })
            val result = withContext(Dispatchers.Default) {
                invokeOptionalRoute(service, "tryStandbyAfterShutdown", primary, tun, 0L,
                    SystemClock.elapsedRealtime() + 30_000L)
            }
            assertEquals(listOf(backup.address), bridge.addresses)
            assertFalse(repository.profiles.value.any { it.id == removed.id })
            assertNull("A removed backup must not become the active tunnel", result)
            assertFalse("Discarded standby core must be stopped", bridge.running)
            assertEquals(selection, repository.activeSelection.value)
        }
    }

    @Test
    fun confirmedShuttingDownUsesRunningStandbyBeforePrimaryRetriesWithoutAuthorizingStart() = runTest {
        val status = GitHubCodespaceResponse(name = "fixture-primary", state = "ShuttingDown", pending_operation = false)
        assertFalse(status.confirmsStoppedCodespace("fixture-primary"))
        withStandbyFixture(status) { service, tun, bridge, repository, primary, backup ->
            val selection = repository.activeSelection.value
            bridge.rejectedAddresses = emptySet()
            val result = withContext(Dispatchers.Default) {
                invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", primary, tun, 0L,
                    "Full route failed", RouteFailureScope.XrayRoute, WakeRetryCooldown(SystemClock::elapsedRealtime),
                    SystemClock.elapsedRealtime() + 60_000L, false
                )
            }
            assertTrue(result.success)
            assertEquals(listOf(backup.address), bridge.addresses)
            assertEquals(selection, repository.activeSelection.value)
        }
    }

    @Test
    fun standbyNeverStartsWhenStopIsUnconfirmedOrIdentityIsWrong() = runTest {
        for (status in listOf(
            GitHubCodespaceResponse(name = "fixture-primary", state = "Available", pending_operation = false),
            GitHubCodespaceResponse(name = "fixture-primary", state = "Starting", pending_operation = false),
            GitHubCodespaceResponse(name = "fixture-primary", state = "ShuttingDown", pending_operation = true),
            GitHubCodespaceResponse(name = "fixture-primary", state = "ShuttingDown"),
            GitHubCodespaceResponse(name = "different", state = "ShuttingDown", pending_operation = false),
            GitHubCodespaceResponse(name = "fixture-primary", state = "Shutdown", pending_operation = true),
            GitHubCodespaceResponse(name = "fixture-primary", state = "Shutdown"),
            GitHubCodespaceResponse(name = "another-workspace", state = "Shutdown", pending_operation = false)
        )) {
            withStandbyFixture(status) { service, tun, bridge, _, primary, _ ->
                assertNull(invokeOptionalRoute(service, "tryStandbyAfterShutdown", primary, tun, 0L,
                    SystemClock.elapsedRealtime() + 30_000L))
                assertEquals(0, bridge.starts)
            }
        }
    }

    @Test
    fun timedOutStandbyReturnsToNormalPrimaryRecovery() = runTest {
        withStandbyFixture { service, tun, bridge, repository, primary, backup ->
            bridge.rejectedAddresses = emptySet()
            var probes = 0
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe(): RunningRouteResult {
                    if (++probes == 1) kotlinx.coroutines.delay(13_000L)
                    return if (bridge.running) RunningRouteResult(true)
                    else RunningRouteResult(false, "No running core", failureScope = RouteFailureScope.XrayRoute)
                }
            })
            // GitHub confirms the primary as stopped, so it is woken before its route is tried.
            var wakes = 0
            setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                workerWake = { _, _ -> error("Unexpected Worker wake") },
                githubWake = { request, _ ->
                    assertEquals("fixture-primary", request.codespaceName)
                    assertEquals(listOf(backup.address), bridge.addresses)
                    wakes++
                    GitHubCodespaceOutcome.Ready(GitHubCodespaceResponse(name = "fixture-primary", state = "Available"))
                }
            )))
            val selection = repository.activeSelection.value

            // The real startup resolver dispatches IO, so its deadline must
            // not advance independently of the fixture's core startup.
            val result = withContext(Dispatchers.Default) {
                invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", primary, tun, 0L,
                    "Full route failed", RouteFailureScope.XrayRoute, WakeRetryCooldown(SystemClock::elapsedRealtime),
                    SystemClock.elapsedRealtime() + 60_000L, false
                )
            }
            assertTrue(result.success)
            assertEquals(1, wakes)
            assertEquals(listOf(backup.address, primary.address), bridge.addresses)
            assertEquals(selection, repository.activeSelection.value)
            val activeAccount = G2RayVpnService::class.java.getDeclaredField("activeAccountId").apply { isAccessible = true }
            assertEquals(selection.accountId, activeAccount.get(service))
        }
    }

    @Test
    fun unavailableStandbyPreservesOnePriorityWakeAndItsCooldown() = runTest {
        withStandbyFixture { service, tun, bridge, repository, primary, backup ->
            val account = requireNotNull(repository.activeSelection.value.accountId)
            val timer = CodespaceIdleWakeTimer().apply {
                observe(IdleWakeTarget(0, account, "fixture-primary"),
                    GitHubCodespaceResponse(
                        name = "fixture-primary", state = "Available",
                        last_used_at = "2030-01-01T00:00:00Z", idle_timeout_minutes = 89
                    ), 1_893_456_000_000L + 89 * 60_000L, SystemClock.elapsedRealtime())
            }
            setField(service, "codespaceIdleWakeTimer", timer)
            bridge.rejectionError = "Temporary route failure"
            var wakeCalls = 0
            setField(service, "codespaceWakeCoordinator\$delegate", lazyOf(CodespaceWakeCoordinator(
                workerWake = { _, _ -> error("Unexpected Worker fallback") },
                githubWake = { request, _ ->
                    wakeCalls++
                    assertEquals("fixture-primary", request.codespaceName)
                    assertTrue(request.prioritizeIdleWake)
                    assertEquals(listOf(backup.address), bridge.addresses)
                    GitHubCodespaceOutcome.Failed("Retry after cooldown", httpCode = 429, retryAfterMs = 30_000L)
                }
            )))

            val result = withContext(Dispatchers.Default) {
                invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", primary, tun, 0L,
                    "Full route failed", RouteFailureScope.XrayRoute, WakeRetryCooldown(SystemClock::elapsedRealtime),
                    SystemClock.elapsedRealtime() + 60_000L, false
                )
            }
            assertFalse(result.success)
            assertTrue(result.retryAllowed)
            assertTrue((result.retryAfterMs ?: 0L) > 0L)
            assertEquals(1, wakeCalls)
            assertEquals(listOf(backup.address, primary.address), bridge.addresses)
        }
    }

    /** Runs both halves of a start with a stopped primary: the early request and the recovery after the first route test. */
    private suspend fun TestScope.startWithStandby(
        standbyState: String, token: Boolean = true, staleReads: Int = 0
    ): Triple<List<String>, List<String>, RunningRouteResult> {
        var stale = staleReads
        val started = mutableListOf<String>()
        val read = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        var used = emptyList<String>()
        lateinit var result: RunningRouteResult
        withStandbyFixture(github = { bridge ->
            object : GitHubCodespacesApiService {
                override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    read += codespaceName
                    // Neither read is answered before the other one was sent.
                    if (token) withContext(Dispatchers.Default) {
                        kotlinx.coroutines.withTimeout(5_000L) { while (read.size < 2) kotlinx.coroutines.delay(5) }
                    }
                    return Response.success(GitHubCodespaceResponse(name = codespaceName, pending_operation = false, state = when {
                        codespaceName == "fixture-backup" -> standbyState
                        started.isEmpty() || stale-- > 0 -> "Shutdown"
                        else -> "Available".also { bridge.rejectedAddresses = emptySet() }
                    }))
                }

                override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    started += codespaceName
                    // GitHub really still calls it stopped here.
                    return Response.success(200, GitHubCodespaceResponse(name = codespaceName, state = "Shutdown", pending_operation = false))
                }
            }
        }) { service, tun, bridge, repository, primary, backup ->
            if (token) repository.addApiKey(repository.accounts.value.single { it.codespaceName == "fixture-backup" }.id,
                "Peer", "peer-token", kind = ApiKeyKind.GITHUB_TOKEN)
            bridge.rejectedAddresses = if (standbyState == "Available") setOf(primary.address) else setOf(primary.address, backup.address)
            bridge.rejectionError = "Temporary route failure"
            val early = G2RayVpnService::class.java.getDeclaredMethod(
                "startStoppedCodespaceEarly", G2RayProfile::class.java, Long::class.javaPrimitiveType
            ).apply { isAccessible = true }.invoke(service, primary, 0L) as kotlinx.coroutines.Deferred<*>
            setField(service, "startupWake", early)
            result = withContext(Dispatchers.Default) {
                invokeRoute(
                    service, "recoverRouteWithWorkerAttempt", primary, tun, 0L,
                    "Full route failed", RouteFailureScope.XrayRoute, WakeRetryCooldown(SystemClock::elapsedRealtime),
                    SystemClock.elapsedRealtime() + 60_000L, true
                )
            }
            used = bridge.addresses.toList()
            setField(service, "startupWake", null)
        }
        return Triple(started, used, result)
    }

    @Test
    fun theRecoveryDoesNotSendTheEarlyStartAgain() = runTest {
        val (started, _, result) = startWithStandby("Shutdown", staleReads = 1)
        assertTrue(result.error, result.success)
        assertEquals(listOf("fixture-primary"), started)
    }

    @Test
    fun aConfiguredStandbyThatIsStoppedDoesNotDelayTheStart() = runTest {
        for ((state, token) in listOf("Shutdown" to true, "Shutdown" to false)) {
            val (started, used, result) = startWithStandby(state, token)
            assertTrue(result.error, result.success)
            assertEquals("one request, and only for the primary", listOf("fixture-primary"), started)
            assertFalse("the stopped standby must not be tried: $used", "203.0.113.3" in used)
        }
    }

    @Test
    fun aRunningStandbyIsUsedWithoutStartingThePrimary() = runTest {
        val (started, used, result) = startWithStandby("Available")
        assertTrue(result.error, result.success)
        assertEquals(emptyList<String>(), started)
        assertEquals(listOf("203.0.113.3"), used)
    }

    @Test
    fun recoveryOfActivatedStandbyDoesNotReuseObsoletePrimaryProfile() = runTest {
        withStandbyFixture { service, tun, bridge, _, primary, backup ->
            bridge.rejectedAddresses = emptySet()
            val result = withContext(Dispatchers.Default) {
                assertTrue(invokeOptionalRoute(service, "tryStandbyAfterShutdown", primary, tun, 0L,
                    SystemClock.elapsedRealtime() + 30_000L)?.success == true)
                invokeRoute(
                    service, "recoverRouteWithinDeadline", primary, tun, 0L, "Link changed",
                    RouteFailureScope.DialerBinding, WakeRetryCooldown(SystemClock::elapsedRealtime),
                    SystemClock.elapsedRealtime() + 30_000L, false
                )
            }
            assertTrue("Recovery tried the stale primary with the standby account", result.success)
            assertEquals(listOf(backup.address, backup.address), bridge.addresses)
        }
    }

    @Test
    fun optionalStandbyNeedsCredentialsAndInvalidPeerCannotBreakPrimaryStartup() = runTest {
        withRejectedConfigService { service, tun, bridge ->
            val store = InMemorySecureStore()
            val repo = AccountRepository(store)
            val primary = repo.addAccount("Primary", "", "fixture-primary", wakeMode = CodespaceWakeMode.GITHUB_DIRECT)
            val peer = repo.addAccount("Standby", "", "fixture-backup")
            repo.addApiKey(primary.id, "Primary", "fixture-key", kind = ApiKeyKind.GITHUB_TOKEN)
            val selected = profile(origin = "fixture-primary-443.app.github.dev")
            val backup = profile("203.0.113.3", origin = "fixture-backup-443.app.github.dev")
            val saved = repo.importProfile(primary.id, "Primary", selected.rawUri, selected)
            repo.importProfile(peer.id, "Peer", backup.rawUri, backup)
            repo.selectProfile(saved.id)
            val preferences = VpnEnginePreferences(store).apply { setStandbyAccountId(peer.id) }
            setField(service, "vpnPreferences\$delegate", lazyOf(preferences))
            setField(service, "accountRepository\$delegate", lazyOf(repo))
            setField(service, "activeAccountId", primary.id)
            setField(service, "activeProfile", selected)
            setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
                override suspend fun probe() = RunningRouteResult(true)
            })
            val preload = G2RayVpnService::class.java.getDeclaredMethod(
                "standbyForCore", G2RayProfile::class.java, Long::class.javaPrimitiveType
            ).apply { isAccessible = true }
            assertNull(preload.invoke(service, selected, 0L))
            repo.addApiKey(peer.id, "Peer", "fixture-key-2", kind = ApiKeyKind.GITHUB_TOKEN)
            assertEquals(backup, (preload.invoke(service, selected, 0L) as CodespaceStandby).profile)
            setField(service, "diagnosticLifecycleToken", 0L)
            assertNull(preload.invoke(service, selected, 0L))
            setField(service, "diagnosticLifecycleToken", null)
            bridge.rejectedAddresses = emptySet()
            bridge.rejectStandby = true
            val result = withContext(Dispatchers.Default) {
                invokeRoute(service, "startEngineAndVerify", selected, tun, ActiveVpnEngine.XrayNative, 0L, null)
            }
            assertTrue(result.success)
            assertEquals(listOf(selected.address, selected.address), bridge.addresses)
            assertNull(G2RayVpnService::class.java.getDeclaredField("loadedStandbyPair")
                .apply { isAccessible = true }.get(service))
        }
    }

    @Test
    fun sameCodespaceAliasesAndDisagreeingHttpHostsCannotBeStandby() = runTest {
        val repository = AccountRepository(InMemorySecureStore())
        val primary = repository.addAccount("Primary", "", "fixture-primary")
        val same = repository.addAccount("Alias", "", "FIXTURE-PRIMARY")
        val standby = repository.addAccount("Standby", "", "fixture-backup")
        val selected = profile(origin = "fixture-primary-443.app.github.dev")
        val alias = repository.importProfile(same.id, "Alias", selected.rawUri, selected)
        val valid = profile("203.0.113.3", origin = "fixture-backup-443.app.github.dev")
        val saved = repository.importProfile(standby.id, "Valid", valid.rawUri, valid)
        val inconsistent = saved.copy(rawUri = valid.rawUri.replace(
            "&host=fixture-backup-443.app.github.dev", "&host=fixture-primary-443.app.github.dev"
        ))
        val wrongAddress = saved.copy(rawUri = valid.rawUri.replace(
            "@203.0.113.3:", "@fixture-primary-443.app.github.dev:"
        ))
        val accounts = repository.accounts.value

        assertNull(selectCodespaceStandby(primary.id, "fixture-primary", selected, null, accounts, listOf(saved)))
        assertNull(selectCodespaceStandby(primary.id, "fixture-primary", selected, same.id, accounts, listOf(alias)))
        assertNull(selectCodespaceStandby(primary.id, "fixture-primary", selected, standby.id, accounts, listOf(inconsistent)))
        assertNull(selectCodespaceStandby(primary.id, "fixture-primary", selected, standby.id, accounts, listOf(wrongAddress)))
        assertEquals(valid, selectCodespaceStandby(primary.id, "fixture-primary", selected, standby.id, accounts,
            listOf(saved))?.profile)
    }

    @Test
    fun deniedPrewarmOnlyBlocksTheBilledPeerAndSkipsSubsequentAutomaticAttempts() = checkDeniedPrewarm(402)

    @Test
    fun permissionFailureDoesNotMarkThePeerAsOutOfQuota() = checkDeniedPrewarm(403)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkDeniedPrewarm(code: Int) = runTest {
        val wallMs = System.currentTimeMillis()
        val status = GitHubCodespaceResponse(
            name = "fixture-primary", state = "Available", pending_operation = false,
            last_used_at = java.time.Instant.ofEpochMilli(wallMs - 87 * 60_000L).toString(),
            idle_timeout_minutes = 89
        )
        withStandbyFixture(status, backupStartError = code) { service, _, bridge, repository, _, _ ->
            val selection = repository.activeSelection.value
            val primaryId = checkNotNull(selection.accountId)
            val backupId = repository.accounts.value.single { it.codespaceName == "fixture-backup" }.id
            repository.addApiKey(backupId, "Fixture", "backup-fixture", kind = ApiKeyKind.GITHUB_TOKEN)
            val quota = QuotaEstimateStore(InMemorySecureStore())
            setField(service, "quotaEstimates\$delegate", lazyOf(quota))
            val timer = CodespaceIdleWakeTimer().apply {
                observe(IdleWakeTarget(0L, primaryId, "fixture-primary"), status, wallMs, SystemClock.elapsedRealtime())
            }
            setField(service, "codespaceIdleWakeTimer", timer)
            setField(service, "desiredConnected", true)
            val attempt = G2RayVpnService::class.java.getDeclaredMethod("maybeLaunchStandbyBackupHandoff")
                .apply { isAccessible = true }
            attempt.invoke(service)
            runCurrent()
            assertEquals(code == 402, quota.isConfirmedBlocked(backupId))
            assertFalse(quota.isConfirmedBlocked(primaryId))
            if (code == 402) {
                setField(service, "standbyLastFailedAttemptMs", 0L)
                attempt.invoke(service)
                runCurrent()
            }
            assertEquals(0, bridge.starts)
            assertEquals(selection, repository.activeSelection.value)
        }
    }

    private suspend fun TestScope.withStandbyFixture(
        status: GitHubCodespaceResponse = GitHubCodespaceResponse(
            name = "fixture-primary", state = "Shutdown", pending_operation = false
        ),
        backupStartError: Int? = null,
        github: ((RejectingBridge) -> GitHubCodespacesApiService)? = null,
        block: suspend (G2RayVpnService, ParcelFileDescriptor, RejectingBridge, AccountRepository,
            G2RayProfile, G2RayProfile) -> Unit
    ) = withRejectedConfigService(runningRouteProbe = RunningRouteProbe { RunningRouteResult(true) }) { service, tun, bridge ->
        val store = InMemorySecureStore()
        val repository = AccountRepository(store)
        val primary = repository.addAccount("Primary", "", "fixture-primary", wakeMode = CodespaceWakeMode.GITHUB_DIRECT)
        repository.addApiKey(primary.id, "Fixture", "fixture-token", kind = ApiKeyKind.GITHUB_TOKEN)
        val backup = repository.addAccount("Standby", "", "fixture-backup")
        val selected = profile(origin = "fixture-primary-443.app.github.dev")
        val fallback = profile("203.0.113.3", origin = "fixture-backup-443.app.github.dev")
        val saved = repository.importProfile(primary.id, "Primary", selected.rawUri, selected)
        repository.importProfile(backup.id, "Standby", fallback.rawUri, fallback)
        repository.selectProfile(saved.id)
        val preferences = VpnEnginePreferences(store)
        assertNull(preferences.readSettings().standbyAccountId)
        preferences.setStandbyAccountId(backup.id)
        assertEquals(backup.id, preferences.readSettings().standbyAccountId)
        setField(service, "vpnPreferences\$delegate", lazyOf(preferences))
        setField(service, "accountRepository\$delegate", lazyOf(repository))
        setField(service, "activeAccountId", primary.id)
        setField(service, "activeProfile", selected)
        setField(service, "requestedEngineMode", VpnEngineMode.XrayNative)
        setField(service, "fullVpnDataPathProbe", object : VpnDataPathProbe {
            override suspend fun probe() = RunningRouteResult(true)
        })
        var statusReads = 0
        var peerStarts = 0
        setField(service, "githubCoordinator\$delegate", lazyOf(GitHubCodespaceCoordinator(
            object : GitHubCodespacesApiService {
                override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    if (backupStartError != null && codespaceName == "fixture-backup") {
                        return Response.success(GitHubCodespaceResponse(
                            name = codespaceName, state = "Shutdown", pending_operation = false
                        ))
                    }
                    assertEquals("fixture-primary", codespaceName)
                    statusReads++
                    return Response.success(status)
                }

                override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    checkNotNull(backupStartError) { "Unexpected standby start" }
                    assertEquals("fixture-backup", codespaceName)
                    peerStarts++
                    return Response.error(backupStartError, "{}".toResponseBody())
                }
            }
        )))
        github?.let { setField(service, "githubCoordinator\$delegate", lazyOf(GitHubCodespaceCoordinator(it(bridge), sleep = {}))) }
        block(service, tun, bridge, repository, selected, fallback)
        if (github == null)
            assertTrue("The standby case must exercise the primary confirmation: $statusReads", statusReads in 1..2)
        assertEquals(if (backupStartError == null) 0 else 1, peerStarts)
        preferences.setStandbyAccountId(null)
        assertNull(preferences.readSettings().standbyAccountId)
    }

    private suspend fun TestScope.withRejectedConfigService(
        runningRouteProbe: RunningRouteProbe = RunningRouteProbe { error("A rejected config must not probe the network") },
        block: suspend (G2RayVpnService, ParcelFileDescriptor, RejectingBridge) -> Unit
    ) {
        val previousVpnState = com.g2ray.client.model.VpnStateRepository.state.value
        val service = Robolectric.buildService(G2RayVpnService::class.java).create().get()
        val pipe = ParcelFileDescriptor.createPipe()
        val bridge = RejectingBridge()
        val core = XrayCoreManager(
            bridge, runningRouteProbe,
            portAllocator = { 19090 },
            localSocksListenerProbe = LocalSocksListenerProbe { true }
        )
        setField(service, "scope", backgroundScope)
        setField(service, "core", core)
        setField(service, "vpnInterface", pipe[0])
        setField(service, "seamlessFailoverEnabled", false)
        try {
            block(service, pipe[0], bridge)
        } finally {
            setField(service, "vpnInterface", null)
            core.stop()
            service.onDestroy()
            pipe.forEach { it.close() }
            com.g2ray.client.model.VpnStateRepository.state.value = previousVpnState
        }
    }

    private suspend fun invokeRoute(
        service: G2RayVpnService, name: String, vararg arguments: Any?
    ): RunningRouteResult = invokeOptionalRoute(service, name, *arguments)!!

    private suspend fun invokeOptionalRoute(
        service: G2RayVpnService, name: String, vararg arguments: Any?
    ): RunningRouteResult? = suspendCoroutine { continuation ->
        val method = G2RayVpnService::class.java.declaredMethods.single {
            it.name == name && it.parameterCount == arguments.size + 1 &&
                it.parameterTypes.last() == Continuation::class.java
        }.apply { isAccessible = true }
        try {
            val result = method.invoke(service, *arguments, continuation)
            if (result !== COROUTINE_SUSPENDED) continuation.resume(result as RunningRouteResult?)
        } catch (error: InvocationTargetException) {
            continuation.resumeWithException(error.targetException)
        }
    }

    private fun setField(service: G2RayVpnService, name: String, value: Any?) {
        G2RayVpnService::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.set(service, value)
    }

    private fun profile(
        address: String = "203.0.113.1", extra: String? = null, origin: String = "validation.example"
    ): G2RayProfile = VlessUriParser.parse(
        "vless://00000000-0000-4000-8000-000000000001@$address:443" +
            "?encryption=none&security=tls&sni=$origin&host=$origin" +
            "&alpn=h2&type=xhttp&path=%2F&mode=packet-up" +
            (extra?.let { "&extra=${android.net.Uri.encode(it)}" } ?: "")
    ).getOrThrow()

    private class RejectingBridge : XrayBridge {
        var starts = 0
        val addresses = mutableListOf<String>()
        var rejectedAddresses: Set<String>? = null
        var rejectStandby = false
        var rejectionError = "infra/conf: Failed to build transport config"
        var running = false
        var life: Long? = null
        override fun signsOfLife() = life
        override fun isAvailable() = true
        override fun capabilities(): XrayRuntimeCapabilities = error("Unexpected capability check")
        override fun registerDialerController(protectFd: (Int) -> Boolean) = Unit
        override fun registerListenerController(protectFd: (Int) -> Boolean) = Unit
        override fun setTunFd(fd: Int) = Unit
        override fun newRunFromJsonRequest(datDir: String, configJson: String) = configJson
        override fun runFromJson(base64Request: String): XrayCallResult {
            starts++
            val address = JSONObject(base64Request).getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address")
            addresses += address
            running = rejectedAddresses?.contains(address) == false &&
                !(rejectStandby && base64Request.contains("g2ray-standby"))
            return XrayCallResult(running, if (running) null else rejectionError)
        }
        override fun ping(base64Request: String): XrayPingResult = error("Unexpected ping")
        override fun stop(): XrayCallResult {
            running = false
            return XrayCallResult(true, null)
        }
        override fun getState() = running
    }

    @Implements(Network::class)
    class EndpointNetworkShadow {
        @Implementation
        fun getAllByName(host: String): Array<InetAddress> {
            endpointLookupAction?.invoke()
            return arrayOf(InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 1)))
        }
    }

    @Implements(DnsResolver::class, minSdk = 29)
    class EndpointResolverShadow {
        companion object {
            @JvmStatic
            @Implementation
            fun getInstance(): DnsResolver = Shadow.newInstanceOf(DnsResolver::class.java)
        }

        @Implementation
        fun query(network: Network?, host: String, flags: Int, executor: Executor,
                  cancellation: CancellationSignal?, callback: DnsResolver.Callback<List<InetAddress>>) {
            endpointLookupAction?.invoke()
            executor.execute {
                callback.onAnswer(listOf(InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 1))), 0)
            }
        }
    }

    private companion object {
        var endpointLookupAction: (() -> Unit)? = null
    }
}
