package com.g2ray.client.vpn

import java.io.Closeable
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Asks again and again until one answer is yes. On a carrier's bad path one question can hang for
 * seconds, so the next one starts [overlapMs] later without waiting for it, on another connection.
 * After a no it pauses for [pauseMs]. [ask] hands over what it opens: closing that ends a blocking
 * call, so nobody waits for the questions that are left.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun askUntilYes(
    budgetMs: Long,
    pauseMs: Long,
    overlapMs: Long = 1_000L,
    atOnce: Int = 3,
    keepAsking: () -> Boolean = { true },
    ask: suspend (opened: (Closeable) -> Unit) -> Boolean
): Boolean = withTimeoutOrNull(budgetMs) {
    coroutineScope {
        val answers = Channel<Boolean>(Channel.UNLIMITED)
        val open = Collections.synchronizedList(mutableListOf<Closeable>())
        var running = 0
        try {
            while (keepAsking()) {
                if (running < atOnce) {
                    running++
                    launch {
                        val question = coroutineContext.job
                        answers.send(
                            try {
                                ask { open += it; question.ensureActive() }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                false
                            }
                        )
                    }
                }
                var waitMs = overlapMs
                while (true) {
                    val answer = select<Boolean?> {
                        answers.onReceive { it }
                        onTimeout(waitMs) { null }
                    } ?: break
                    if (answer) return@coroutineScope true
                    running--
                    waitMs = if (running == 0) pauseMs else minOf(waitMs, pauseMs)
                }
            }
            false
        } finally {
            coroutineContext.cancelChildren()
            synchronized(open) { open.forEach { runCatching { it.close() } } }
        }
    }
} ?: false
