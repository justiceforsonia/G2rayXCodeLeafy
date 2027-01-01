package com.g2ray.client.update

import com.g2ray.client.data.AccountRepositoryTest.InMemorySecureStore
import com.g2ray.client.model.TunnelState
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.network.GitHubCodespacesApiService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Response

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CodespaceUpdaterTest {
    @Test
    fun aRestartLeavesAServerAloneOnceTheVpnUsesIt() = runTest {
        val world = World(this, running = true, RemoteResult(10, mapOf("repository" to "updated")), verified)
        world.stopWorks = false
        world.updater.start(listOf(world.target), recheck = true)
        testScheduler.runCurrent()
        assertEquals(listOf("update", "stop"), world.calls)
        world.inUse += "space"
        world.stopWorks = true
        advanceUntilIdle()
        assertEquals(listOf("update", "stop"), world.calls)
        assertEquals(UpdateStep.Failed, world.status.step)
        assertTrue(world.running)
    }

    @Test
    fun theCleanupLeavesAServerAloneOnceTheVpnUsesIt() = runTest {
        val world = World(this, running = false, RemoteResult(0, mapOf("repository" to "updated")), verified)
        world.stopWorks = false
        world.updater.start(listOf(world.target), recheck = true)
        testScheduler.advanceTimeBy(1_500L)
        testScheduler.runCurrent()
        assertEquals(listOf("start", "update", "verify", "stop"), world.calls)
        world.inUse += "space"
        world.stopWorks = true
        advanceUntilIdle()
        assertEquals(listOf("start", "update", "verify", "stop"), world.calls)
        assertTrue(world.running)
    }

    @Test
    fun aRejectedStartIsNotFollowedByAStop() = runTest {
        val world = World(this, running = false)
        world.startCode = 402
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        assertEquals(listOf("start"), world.calls)
        assertEquals(UpdateStep.Failed, world.status.step)
    }

    @Test
    fun aServerThatSomebodyElseStartedKeepsRunning() = runTest {
        val world = World(this, running = false, RemoteResult(0, mapOf("repository" to "updated")), verified)
        world.startState = "Available"
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        assertEquals(listOf("start", "update", "verify"), world.calls)
        assertTrue(world.running)
        assertTrue(world.status.message, world.status.message.contains("left running"))
    }

    /** A friend, or the other profile of this phone. */
    @Test
    fun whoeverIsConnectedToAServerIsNotCutOff() = runTest {
        val due = mapOf("before" to old, "repository" to "updated", "pending" to "restart")
        for (running in listOf(true, false)) {
            val world = World(this, running = running, RemoteResult(12, due))
            world.updater.start(listOf(world.target), recheck = true)
            advanceUntilIdle()
            assertEquals(listOf("start", "update").drop(if (running) 1 else 0), world.calls)
            assertTrue(world.running)
            assertEquals(UpdateStep.Done, world.status.step)
            assertEquals("Version ${newest.take(7)} is installed, but somebody is using this server right now. " +
                "It runs the new version after its next start.", world.status.message)
            assertNull("only a check proves what it runs", world.updater.verifiedVersion("space"))
        }
        val world = World(this, running = true, RemoteResult(12, due + ("pending" to "rebuild")))
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        assertEquals(listOf("update"), world.calls)
        assertEquals(UpdateStep.Failed, world.status.step)
        assertTrue(world.status.message, world.status.message.endsWith("It must be rebuilt. Update it again later."))
    }

    @Test
    fun aServerThatSomebodyJoinedDuringTheUpdateIsNotStopped() = runTest {
        val joined = verified.copy(values = verified.values + ("connected" to "yes"))
        val world = World(this, running = false, RemoteResult(0, mapOf("repository" to "updated")), joined)
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        assertEquals(listOf("start", "update", "verify"), world.calls)
        assertTrue(world.running)
        assertEquals(newest, world.updater.verifiedVersion("space"))
        assertTrue(world.status.message, world.status.message.endsWith("It was left running, because somebody is using it."))
    }

    /** GitHub mostly answers so. The button once left a server on for it, until the idle limit. */
    @Test
    fun aServerIsStoppedAlsoWhenTheAnswerToItsStartShowsTheOldState() = runTest {
        for (state in listOf("Shutdown", "Queued", "Provisioning")) {
            val world = World(this, running = false, RemoteResult(10, mapOf("repository" to "updated")), verified)
            world.startState = state
            world.versions.codespaces["space"] = ArrayDeque(listOf("Shutdown", "ShuttingDown"))
            world.updater.start(listOf(world.target), recheck = true)
            advanceUntilIdle()
            assertEquals(state, listOf("start", "update", "stop", "start", "verify", "stop"), world.calls)
            assertFalse(state, world.running)
            assertFalse(world.status.message, world.status.message.contains("running"))
        }
    }

    @Test
    fun aServerIsStoppedAlsoWhenTheAnswerToItsStartWasLost() = runTest {
        // The second one arrived as well. OkHttp then asked once more by itself and got no connection.
        val again = java.net.ConnectException("refused").apply { addSuppressed(java.io.IOException("unexpected end of stream")) }
        for (error in listOf(java.io.IOException("lost"), again)) {
            val world = World(this, running = false, RemoteResult(0, mapOf("repository" to "updated")), verified)
            world.startError = error
            world.updater.start(listOf(world.target), recheck = true)
            advanceUntilIdle()
            assertEquals(listOf("start", "update", "verify", "stop"), world.calls)
            assertFalse(world.running)
        }
    }

    /** Nothing reached GitHub, or the answer is about another one: then it is somebody else's server that runs. */
    @Test
    fun aStartThatWasNeverSentGivesNoRightToStop() = runTest {
        for (error in listOf(java.net.UnknownHostException("api.github.com"), java.net.ConnectException("refused"), null)) {
            val world = World(this, running = false, RemoteResult(0, mapOf("repository" to "updated")), verified)
            world.startError = error
            if (error == null) world.startName = "another"
            world.updater.start(listOf(world.target), recheck = true)
            advanceUntilIdle()
            assertEquals(listOf("start", "update", "verify"), world.calls)
            assertTrue(world.running)
            assertTrue(world.status.message, world.status.message.contains("left running"))
        }
    }

    /** GitHub must not see all accounts at the phone's own address, not even for the cleanup. */
    @Test
    fun anUpdateThatBeganInsideTheVpnEndsWithIt() = runTest {
        for (end in listOf(TunnelState.Stopping, TunnelState.Error)) {
            val world = World(this, running = false)
            world.hang = true
            world.updater.start(listOf(world.target, UpdateTarget("2", "Second", "space2", "token2")), recheck = true)
            testScheduler.advanceTimeBy(60_000)
            runCurrent()
            // A reconnect keeps the interface, so nothing gets past it.
            world.tunnel.value = TunnelState.Starting
            runCurrent()
            assertTrue(world.updater.state.value.running)
            val before = world.calls.toList() to world.versions.reads.toList()
            world.tunnel.value = end
            advanceUntilIdle()
            assertEquals("nothing may be asked any more", before, world.calls to world.versions.reads)
            val run = world.updater.state.value
            assertFalse(run.running)
            val message = "Stopped, because the VPN ended. Connect it and update again."
            assertEquals(List(2) { UpdateStep.Failed }, run.accounts.values.map { it.step })
            // Only the first one was started by the update.
            assertEquals(listOf("$message It may still be running until its idle limit.", message),
                run.accounts.values.map { it.message })
        }
    }

    @Test
    fun anUpdateWithoutTheVpnIsTheUsersOwnChoice() = runTest {
        val world = World(this, running = false, RemoteResult(0, mapOf("repository" to "updated")), verified)
        world.tunnel.value = TunnelState.Disconnected
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        assertEquals(listOf("start", "update", "verify", "stop"), world.calls)
        assertEquals(UpdateStep.Done, world.status.step)
    }

    @Test
    fun aCancelDoesNotHideThatTheServerMayStillRun() = runTest {
        val world = World(this, running = false)
        world.hang = true
        world.stopWorks = false
        world.updater.start(listOf(world.target), recheck = true)
        testScheduler.advanceTimeBy(60_000)
        runCurrent()
        world.updater.cancel()
        advanceUntilIdle()
        assertEquals("Cancelled. Update it again to finish. It may still be running, because GitHub did not confirm the stop.",
            world.status.message)
    }

    @Test
    fun aCancelBeforeTheFirstStepEndsTheUpdate() = runTest {
        val world = World(this, running = true)
        world.updater.start(listOf(world.target), recheck = true)
        world.updater.cancel()
        advanceUntilIdle()
        assertFalse(world.updater.state.value.running)
        assertEquals(UpdateStep.Failed, world.status.step)
        assertEquals(emptyList<String>(), world.calls)
    }

    /** A check that failed says more than one that passed earlier. */
    @Test
    fun aFailedCheckOfTheVpnsCodespaceWithdrawsTheEarlierOne() = runTest {
        val due = RemoteResult(10, mapOf("before" to newest, "image" to "matches", "engine" to "running", "pending" to "restart"))
        val lost = RemoteResult(null, error = "lost")
        val world = World(this, running = true, verified, lost, lost, due, due)
        world.inUse += "space"
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        assertEquals("no answer changes nothing", newest, world.updater.verifiedVersion("space"))
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        assertNull(world.updater.verifiedVersion("space"))
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(UpdateStep.Failed, world.status.step)
    }

    @Test
    fun aServerThatStillHasToRestartIsNotCalledUpdated() = runTest {
        val due = RemoteResult(10, mapOf("before" to newest, "image" to "matches", "engine" to "running", "pending" to "restart"))
        val world = World(this, running = true, RemoteResult(0, mapOf("before" to old)), *Array(12) { due })
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(UpdateStep.Failed, world.status.step)
        assertTrue(world.status.message, world.status.message.contains("still has to be restarted"))
        assertNull(world.updater.verifiedVersion("space"))
    }

    @Test
    fun oneCodespaceWrittenInTwoWaysIsUpdatedOnce() = runTest {
        val world = World(this, running = true, RemoteResult(0, mapOf("repository" to "current")), verified)
        world.updater.start(listOf(world.target, world.target.copy(accountId = "2", codespace = "SPACE")), recheck = true)
        advanceUntilIdle()
        assertEquals(listOf("update", "verify"), world.calls)
    }

    @Test
    fun aServerIsStoppedAlsoWhenTheUserCancelsDuringItsStart() = runTest {
        val world = World(this, running = false)
        world.startHangs = true
        world.updater.start(listOf(world.target), recheck = true)
        testScheduler.runCurrent()
        assertEquals(listOf("start"), world.calls)
        world.updater.cancel()
        advanceUntilIdle()
        assertEquals(listOf("start", "stop"), world.calls)
    }

    @Test
    fun aServerStartedHereIsStoppedEvenAfterAFailedRestart() = runTest {
        val world = World(this, running = false, RemoteResult(10, mapOf("repository" to "updated")))
        world.stopWorks = false
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        // Three tries for the restart. It runs only because of us, so the cleanup tries again.
        assertEquals(listOf("start", "update") + List(6) { "stop" }, world.calls)
        assertEquals(UpdateStep.Failed, world.status.step)
    }

    private val newest = "b".repeat(40)
    private val old = "0123456" + "c".repeat(33)
    private val verified = RemoteResult(0, mapOf("before" to newest, "image" to "matches", "engine" to "running"))

    /** GitHub and the inside of one Codespace, as far as the updater can see them. */
    private inner class World(scope: TestScope, var running: Boolean, vararg answers: RemoteResult) {
        val calls = mutableListOf<String>()
        val answers = ArrayDeque(answers.toList())
        var startCode = 200
        var startState = "Starting"
        var startHangs = false
        /** The server runs all the same, started by us or by somebody else. */
        var startError: java.io.IOException? = null
        var startName: String? = null
        val tunnel = MutableStateFlow(TunnelState.Connected)
        var hang = false
        var vpnStartsDuringUpdate = false
        var stopWorks = true
        /** Answers during which GitHub still says that the stop is not finished. */
        var stillStopping = 0
        val inUse = mutableSetOf<String>()
        val store = InMemorySecureStore()
        val versions = FakeVersions(heads = mapOf("pub/G2" to newest))
        private val service = object : GitHubCodespacesApiService {
            override suspend fun getCodespace(codespaceName: String, authorization: String) =
                Response.success(GitHubCodespaceResponse(codespaceName, if (running) "Available" else "Shutdown",
                    pending_operation = !running && stillStopping-- > 0))

            override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                calls += "start"
                if (startCode != 200) return Response.error(startCode, "{\"message\":\"no\"}".toResponseBody())
                running = true
                if (startHangs) awaitCancellation()
                startError?.let { throw it }
                return Response.success(GitHubCodespaceResponse(startName ?: codespaceName, startState, pending_operation = false))
            }
        }
        val updater = CodespaceUpdater(
            versions, NewestVersion(versions, "pub/G2", newest),
            GitHubCodespaceCoordinator(service, nowMs = { scope.testScheduler.currentTime }),
            remote = { _, _, script, _, onPhase ->
                val mode = script.lineSequence().first().substringAfter("MODE=")
                assertTrue(script.startsWith("SOURCE=pub/G2 TARGET=$newest MODE="))
                calls += mode
                onPhase("run")
                if (vpnStartsDuringUpdate) inUse += "space"
                if (hang) awaitCancellation()
                this.answers.removeFirst()
            },
            stop = { _, _ ->
                calls += "stop"
                if (stopWorks) running = false
                stopWorks
            },
            script = { "true\n" }, inUse = { inUse }, tunnel = tunnel, store = store, scope = CoroutineScope(scope.coroutineContext)
        )
        val target = UpdateTarget("id", "Old account", "space", "token")
        val status get() = updater.state.value.accounts.getValue("id")
    }

    @Test
    fun anOldServerIsStartedReplacedRebuiltCheckedAndStoppedAgain() = runTest {
        val world = World(this, running = false,
            RemoteResult(42, mapOf("before" to old, "repository" to "updated", "backup" to "g2ray-backup-1"), rebuilding = true),
            RemoteResult(null, error = "lost"), verified)
        world.versions.codespaces["space"] = ArrayDeque(listOf("Shutdown", "Available", "Rebuilding", "Rebuilding", "Available"))
        assertTrue(world.updater.start(listOf(world.target), recheck = false))
        advanceUntilIdle()
        assertEquals(listOf("start", "update", "verify", "verify", "stop"), world.calls)
        assertEquals(UpdateStep.Done, world.status.step)
        assertTrue(world.status.message, world.status.message.startsWith("Updated from 0123456 to bbbbbbb"))
        assertTrue(world.status.message.contains("g2ray-backup-1"))
        assertEquals(newest, world.updater.verifiedVersion("space"))
        assertFalse(world.updater.state.value.running)

        world.calls.clear()
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertTrue("a checked Codespace is not started again", world.calls.isEmpty())
        assertEquals(UpdateStep.Done, world.status.step)
    }

    @Test
    fun aRunningCodespaceIsOnlyRestartedAndStaysOn() = runTest {
        val world = World(this, running = true, RemoteResult(10, mapOf("before" to old, "repository" to "updated")), verified)
        world.versions.codespaces["space"] = ArrayDeque(listOf("Available", "Available", "ShuttingDown"))
        world.stillStopping = 10
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(listOf("update", "stop", "start", "verify"), world.calls)
        assertEquals(UpdateStep.Done, world.status.step)
        assertTrue(world.running)
    }

    @Test
    fun theCodespaceOfTheVpnIsLeftAlone() = runTest {
        val older = RemoteResult(1, mapOf("before" to old, "image" to "matches", "engine" to "running", "error" to "The Codespace is at 0123456."))
        // The helper's own words for a standby that is not needed right now.
        val stopped = RemoteResult(null, error = "the Codespace is not running (Shutdown)")
        for (answers in listOf(listOf(older), listOf(stopped, stopped))) {
            val world = World(this, running = true, *answers.toTypedArray())
            world.inUse += "space"
            world.updater.start(listOf(world.target), recheck = true)
            advanceUntilIdle()
            assertEquals("it may only be looked at", answers.map { "verify" }, world.calls)
            assertEquals(UpdateStep.Failed, world.status.step)
            assertTrue(world.status.message.contains("In use by the VPN"))
            assertNull(world.updater.verifiedVersion("space"))
        }
    }

    @Test
    fun theCodespaceOfTheVpnCountsAsUpdatedIfItWasUpdatedFromElsewhere() = runTest {
        val world = World(this, running = true, verified)
        world.inUse += "space"
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(listOf("verify"), world.calls)
        assertEquals(UpdateStep.Done, world.status.step)
        assertEquals(newest, world.updater.verifiedVersion("space"))
        assertTrue(world.running)
    }

    @Test
    fun anAccountWithoutFreeHoursSaysSoAndDoesNotStopTheOthers() = runTest {
        val world = World(this, running = false)
        world.startCode = 402
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(UpdateStep.Failed, world.status.step)
        assertTrue(world.status.message, world.status.message.contains("free hours are used up"))
        assertNull(world.updater.verifiedVersion("space"))
        assertFalse(world.updater.state.value.running)
    }

    @Test
    fun aCodespaceThatTheVpnBeganToUseIsNotRestarted() = runTest {
        val world = World(this, running = true, RemoteResult(10, mapOf("before" to old)))
        world.vpnStartsDuringUpdate = true
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(listOf("update"), world.calls)
        assertEquals(UpdateStep.Failed, world.status.step)
        assertTrue(world.status.message, world.status.message.contains("In use by the VPN"))
    }

    @Test
    fun aRepositoryThatCouldNotBeUpdatedIsTriedAgainNextTime() = runTest {
        val refused = RemoteResult(0, mapOf("before" to old, "repository" to "failed: denied"))
        val world = World(this, running = true, refused, verified, RemoteResult(0, mapOf("before" to newest, "repository" to "updated")), verified)
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(UpdateStep.Failed, world.status.step)
        assertTrue(world.status.message, world.status.message.contains("server checked") && world.status.message.contains("denied"))
        assertNull(world.updater.verifiedVersion("space"))
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(UpdateStep.Done, world.status.step)
        assertEquals(newest, world.updater.verifiedVersion("space"))
    }

    @Test
    fun somebodyElsesRepositoryIsLeftAloneAndNotTriedAgain() = runTest {
        val foreign = RemoteResult(0, mapOf("before" to old, "repository" to "foreign: other-owner"))
        val world = World(this, running = true, foreign, verified)
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(UpdateStep.Done, world.status.step)
        assertTrue(world.status.message, world.status.message.contains("belongs to other-owner"))
        assertEquals(newest, world.updater.verifiedVersion("space"))
    }

    @Test
    fun aCodespaceFoundBrokenLosesItsCheckedMark() = runTest {
        val broken = RemoteResult(0, mapOf("image" to "matches", "engine" to "stopped"))
        val world = World(this, running = true, RemoteResult(0, mapOf("before" to newest)), verified,
            RemoteResult(0, mapOf("before" to newest)), *Array(12) { broken })
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(newest, world.updater.verifiedVersion("space"))
        world.updater.start(listOf(world.target), recheck = true)
        advanceUntilIdle()
        assertNull(world.updater.verifiedVersion("space"))
    }

    @Test
    fun aCodespaceThatCouldNotBeStoppedAgainIsReported() = runTest {
        val world = World(this, running = false, RemoteResult(0, mapOf("before" to old)), verified)
        world.stopWorks = false
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(listOf("start", "update", "verify", "stop", "stop", "stop"), world.calls)
        assertTrue(world.status.message, world.status.message.contains("still be running"))
        assertEquals("the update itself worked", newest, world.updater.verifiedVersion("space"))
    }

    @Test
    fun aRefusedTokenIsExplainedAndNotRepeated() = runTest {
        val world = World(this, running = true, RemoteResult(null, error = "Resource not accessible", httpCode = 403))
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(listOf("update"), world.calls)
        assertTrue(world.status.message, world.status.message.contains("classic token"))
    }

    @Test
    fun aCodespaceWithoutRemoteAccessIsExplainedAfterASecondLook() = runTest {
        val closed = RemoteResult(null, error = "failed to start SSH server:\nPlease check if an SSH server is installed")
        val world = World(this, running = false, closed, closed)
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(listOf("start", "update", "update", "stop"), world.calls)
        assertTrue(world.status.message, world.status.message.startsWith("This Codespace cannot be updated from outside"))
    }

    @Test
    fun aServerThatDoesNotComeBackIsNotCalledUpdated() = runTest {
        val broken = RemoteResult(0, mapOf("image" to "matches", "engine" to "stopped"))
        val world = World(this, running = true, RemoteResult(0, mapOf("before" to old)), *Array(12) { broken })
        world.updater.start(listOf(world.target), recheck = false)
        advanceUntilIdle()
        assertEquals(UpdateStep.Failed, world.status.step)
        assertTrue(world.status.message.contains("does not run"))
        assertNull(world.updater.verifiedVersion("space"))
    }

    @Test
    fun cancellingStopsACodespaceThatWasStartedForTheUpdate() = runTest {
        val world = World(this, running = false)
        world.hang = true
        world.updater.start(listOf(world.target), recheck = false)
        // The start waits between its checks; the hanging script is reached after them.
        testScheduler.advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf("start", "update"), world.calls)
        world.updater.cancel()
        assertFalse("the Codespace still has to be stopped", world.updater.start(listOf(world.target), recheck = false))
        advanceUntilIdle()
        assertEquals(listOf("start", "update", "stop"), world.calls)
        assertEquals(UpdateStep.Failed, world.status.step)
        assertTrue(world.status.message.startsWith("Cancelled"))
        assertFalse(world.updater.state.value.running)
    }

    /** They are about every account at once, so GitHub must not get them from the phone's own address. */
    @Test
    fun noRequestOfAnUpdateGoesPastTheVpn() {
        val wiring = java.io.File("src/main/java/com/g2ray/client/G2RayApplication.kt").readText()
            .substringAfter("val codespaceUpdater").substringBefore("private fun codespacesInUse")
        assertTrue("CodespaceUpdater(" in wiring && "createProjectVersionsApi()" in wiring)
        assertFalse("SocketProtector goes past the VPN", "SocketProtector" in wiring)
    }

    @Test
    fun theHelpersAnswerIsReadLineByLine() {
        val phases = mutableListOf<String>()
        val result = CodespaceRemoteProcess.readEvents(sequenceOf(
            "WARNING: linker: something", """{"event":"phase","text":"connect"}""", """{"event":"phase","text":"run"}""",
            """{"event":"line","text":"before=$old"}""", """{"event":"line","text":"Not A=value"}""",
            """{"event":"line","text":"repository=failed: no = access"}""", """{"event":"exit","code":42}""",
            """{"event":"rebuild"}"""
        ), phases::add)
        assertEquals(listOf("connect", "run"), phases)
        assertEquals(RemoteResult(42, mapOf("before" to old, "repository" to "failed: no = access"), rebuilding = true), result)
        assertEquals(RemoteResult(null, error = "Not Found", httpCode = 404), CodespaceRemoteProcess.readEvents(
            sequenceOf("""{"event":"error","text":"Not Found","code":404}"""), phases::add))
    }
}
