package com.g2ray.client.vpn

import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 31])
class TunKeeperServiceTest {
    private val keeper = Robolectric.buildService(TunKeeperService::class.java).create().get()
    private val pipes = mutableListOf<ParcelFileDescriptor>()

    @After fun letGo() {
        keeper.hold(Process(), "shape", null)
        pipes.forEach { runCatching { it.close() } }
    }

    @Test fun aNewInterfaceReplacesTheOldOneAndARealStopLetsGo() {
        val vpn = Process()
        val first = handle()
        val second = handle()
        keeper.hold(vpn, "shape", first)
        keeper.hold(vpn, "shape", second)
        assertFalse("The replaced interface would live on", open(first))
        assertTrue(open(second))
        keeper.hold(vpn, "shape", null)
        assertFalse("After a stop the phone would have no Internet", open(second))
    }

    @Test fun theLateGoodbyeOfAnOldServiceKeepsTheRunningInterface() {
        val old = Process()
        val running = Process()
        keeper.hold(old, "shape", handle())
        val current = handle()
        keeper.hold(running, "shape", current)
        keeper.hold(old, "shape", null)
        assertTrue(open(current))
        keeper.hold(running, "shape", null)
    }

    @Test fun aDeadVpnProcessIsStartedAgainWhileItsInterfaceStays() {
        val vpn = Process()
        keeper.hold(vpn, "shape", handle())
        val tun = handle()
        keeper.hold(vpn, "shape", tun)
        assertEquals("One death must cause one start", 1, vpn.watchers.size)
        vpn.die()
        shadowOf(Looper.getMainLooper()).idle()
        val application = shadowOf(RuntimeEnvironment.getApplication())
        val start = application.nextStartedService
        assertNotNull("Nobody starts the VPN again", start)
        assertEquals(G2RayVpnService.ACTION_RESTORE, start.action)
        assertNull(application.nextStartedService)
        assertTrue("Traffic would leave with the real address", open(tun))
        // The service that comes back may end the VPN although it never held this interface.
        keeper.hold(Process(), "shape", null)
        assertFalse(open(tun))
    }

    @Test fun onlyTheSuccessorOfADeadProcessGetsTheOldInterfaceBack() {
        val vpn = Process()
        val tun = handle()
        keeper.hold(vpn, "shape", tun)
        assertNull("The VPN still runs", keeper.take(Process()))
        vpn.die()
        shadowOf(Looper.getMainLooper()).idle()
        val application = shadowOf(RuntimeEnvironment.getApplication())
        assertNotNull(application.nextStartedService)
        val next = Process()
        assertTrue(keeper.take(next) === tun)
        assertNull("Two owners", keeper.take(Process()))
        // It dies again before it could report its own handle.
        next.die()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(application.nextStartedService)
        assertTrue(open(tun))
        keeper.hold(Process(), "shape", null)
    }

    @Test fun theInterfaceNameComesFromTheKernelsNote() {
        assertEquals("tun0", TunKeeper.parseInterfaceName("pos:\t0\nflags:\t02004002\nmnt_id:\t14\niff:\ttun0\n"))
        assertNull(TunKeeper.parseInterfaceName("pos:\t0\nflags:\t02\n"))
    }

    @Test fun aStoppedVpnIsNotStartedAgain() {
        val vpn = Process()
        keeper.hold(vpn, "shape", handle())
        keeper.hold(vpn, "shape", null)
        vpn.die()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
    }

    @Test fun aVpnThatDiesAgainAndAgainIsNotStartedForever() {
        val earlier = ArrayDeque<Long>()
        repeat(5) { assertTrue(TunKeeperService.nextRestart(it * 1_000L, earlier)) }
        assertFalse(TunKeeperService.nextRestart(6_000L, earlier))
        assertTrue("A later crash deserves a new try", TunKeeperService.nextRestart(20 * 60_000L, earlier))
    }

    private fun handle(): ParcelFileDescriptor = ParcelFileDescriptor.createPipe().also { pipes += it }[0]
    private fun open(handle: ParcelFileDescriptor) = handle.fileDescriptor.valid()

    private class Process : Binder() {
        val watchers = mutableListOf<IBinder.DeathRecipient>()
        private var alive = true
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { watchers += recipient }
        fun die() { alive = false; watchers.forEach { it.binderDied() } }
    }
}
