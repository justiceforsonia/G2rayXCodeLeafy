package com.g2ray.client.vpn

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AskUntilYesTest {
    @Test
    fun aQuestionThatHangsDoesNotDelayTheNextOne() = runTest {
        var asked = 0
        assertTrue(askUntilYes(15_000L, 300L) { if (asked++ == 0) awaitCancellation() else true })
        assertEquals(2, asked)
        assertEquals(1_000L, currentTime)
    }

    @Test
    fun quickRefusalsAreFollowedAfterThePauseOneAtATime() = runTest {
        val times = mutableListOf<Long>()
        assertTrue(askUntilYes(15_000L, 300L) { times += currentTime; delay(100); times.size == 4 })
        assertEquals(listOf(0L, 400L, 800L, 1_200L), times)
    }

    @Test
    fun aSlowYesCountsAlthoughLaterQuestionsFail() = runTest {
        var asked = 0
        assertTrue(askUntilYes(15_000L, 300L) {
            if (asked++ == 0) { delay(2_500); true } else throw java.io.IOException("reset")
        })
        assertEquals(2_500L, currentTime)
    }

    @Test
    fun onlyThreeQuestionsWaitAtOnceAndTheBudgetEndsThemAll() = runTest {
        var asked = 0
        var opened = 0
        assertFalse(askUntilYes(5_000L, 300L) { register ->
            asked++; opened++
            register(Closeable { opened-- })
            awaitCancellation()
        })
        assertEquals(3, asked)
        assertEquals("everything is closed", 0, opened)
        assertEquals(5_000L, currentTime)
        assertFalse(askUntilYes(0L, 300L) { true })
        assertFalse(askUntilYes(5_000L, 300L, keepAsking = { false }) { true })
    }

    @Test
    fun blockedReadsEndWithTheAnswerAndWithTheCaller() = runBlocking {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { silent ->
            val asked = AtomicInteger()
            val blocked = CompletableDeferred<Unit>()
            suspend fun read(register: (Closeable) -> Unit): Boolean = Socket().use {
                register(it)
                it.connect(silent.localSocketAddress)
                blocked.complete(Unit)
                it.getInputStream().read() >= 0 // nothing ever comes
            }
            withTimeout(10_000L) {
                withContext(Dispatchers.IO) {
                    assertTrue(askUntilYes(60_000L, 10L, overlapMs = 50L) {
                        if (asked.getAndIncrement() == 0) read(it) else true
                    })
                }
                val caller = launch(Dispatchers.IO) { askUntilYes(60_000L, 10L, atOnce = 1) { read(it) } }
                blocked.await()
                caller.cancelAndJoin()
            }
        }
    }
}
