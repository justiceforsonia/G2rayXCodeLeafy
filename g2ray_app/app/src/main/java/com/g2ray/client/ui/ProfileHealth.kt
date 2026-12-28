package com.g2ray.client.ui

import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.network.RouteMeasurementContext
import com.g2ray.client.vpn.RoutePerformanceSummary
import com.g2ray.client.vpn.SpeedFormatter
import com.g2ray.client.vpn.hasRecentFailedDownload

object ProfileHealth {
    const val DELAY_FRESHNESS_MS = 15 * 60 * 1000L
    const val THROUGHPUT_FRESHNESS_MS = 6 * 60 * 60 * 1000L
    const val UNAVAILABLE_DELETE_FAILURES = 2
    internal const val UNKNOWN_TRANSFER_PENALTY_MS = 750L
    private const val MISSING_UPLOAD_SAMPLE_PENALTY_MS = 250L
    private const val UNTRIED_TRANSFER_MS = 25L // of two equal routes the proven one comes first

    fun displayDelay(
        profile: StoredG2RayProfile,
        current: ProfileDelayState?,
        now: Long = System.currentTimeMillis(),
        networkKey: String? = null
    ): ProfileDelayState {
        val useCurrent = current != null && (current.testing ||
            (current.testedAt == null && current.error != null) ||
            (current.testedAt != null && RouteMeasurementContext.matches(current.networkKey, networkKey) &&
                (!RouteMeasurementContext.matches(profile.lastDelayNetworkKey, networkKey) ||
                    current.testedAt >= (profile.lastDelayTestedAt ?: Long.MIN_VALUE))))
        val result = if (useCurrent) current!! else ProfileDelayState(
            delayMs = profile.lastDelayMs,
            p95Ms = profile.lastDelayP95Ms,
            jitterMs = profile.lastDelayJitterMs,
            successfulSamples = profile.lastDelaySuccessfulSamples,
            sampleCount = profile.lastDelaySampleCount,
            error = profile.lastDelayError,
            testedAt = profile.lastDelayTestedAt,
            networkKey = profile.lastDelayNetworkKey
        )
        if (result.testing || result.testedAt == null ||
            (RouteMeasurementContext.matches(result.networkKey, networkKey) && isDelayFresh(result.testedAt, now))
        ) return result
        return result.copy(
            delayMs = null, p95Ms = null, jitterMs = null,
            successfulSamples = 0, sampleCount = 0, error = "Stale; refresh"
        )
    }

    fun delayLabel(result: ProfileDelayState): String = when {
        result.testing -> "Testing..."
        result.delayMs != null -> buildString {
            append("${result.delayMs} ms")
            if (result.sampleCount == 1) append(" (quick)")
            else tailLabel(result)?.let { append(" ($it)") }
        }
        result.error == "Stale; refresh" -> "Stale; refresh"
        result.error != null -> "Unavailable"
        else -> "Not tested"
    }

    /** The list keeps its order from older results, so it also shows them, with their age. */
    fun lastResultLabel(
        profile: StoredG2RayProfile, networkKey: String?, now: Long = System.currentTimeMillis()
    ): String? {
        val testedAt = profile.lastDelayTestedAt ?: return null
        val delay = profile.lastDelayMs?.takeIf { it in 1L..9_999L } ?: return null
        val minutes = (now - testedAt).takeIf { it >= 0 }?.div(60_000L) ?: return null
        val age = when {
            minutes < 60 -> "$minutes min"
            minutes < 48 * 60 -> "${minutes / 60} h"
            else -> "${minutes / (24 * 60)} days"
        }
        val network = if (RouteMeasurementContext.matches(profile.lastDelayNetworkKey, networkKey)) "" else ", other connection"
        return "last result $delay ms, $age ago$network"
    }

    fun tailLabel(result: ProfileDelayState): String? {
        val tail = result.p95Ms ?: return null
        val successes = result.successfulSamples
        if (successes <= 0 || successes > result.sampleCount) return null
        // Nearest-rank p95 is the maximum when there are fewer than 20 successes.
        return if (successes < 20) "worst of $successes: $tail ms" else "p95 $tail ms"
    }

    fun isDelayFresh(testedAt: Long?, now: Long = System.currentTimeMillis()): Boolean {
        if (testedAt == null) return false
        val age = now - testedAt
        return age in 0..DELAY_FRESHNESS_MS
    }

    fun isDelayFresh(profile: StoredG2RayProfile, now: Long = System.currentTimeMillis(), networkKey: String? = null): Boolean {
        return RouteMeasurementContext.matches(profile.lastDelayNetworkKey, networkKey) &&
            isDelayFresh(profile.lastDelayTestedAt, now)
    }

    fun isThroughputFresh(profile: StoredG2RayProfile, now: Long = System.currentTimeMillis(), networkKey: String? = null): Boolean {
        val testedAt = profile.lastThroughputTestedAt ?: return false
        val age = now - testedAt
        return RouteMeasurementContext.matches(profile.lastThroughputNetworkKey, networkKey) &&
            age in 0..THROUGHPUT_FRESHNESS_MS &&
            profile.lastDownloadBps?.let { it > 0L } == true
    }

    fun rank(profile: StoredG2RayProfile, now: Long = System.currentTimeMillis(), networkKey: String? = null): Int {
        return when {
            profile.lastDelayTestedAt == null -> 3
            // An older result of this network still tells more than none.
            !isDelayFresh(profile, now, networkKey) -> when {
                !RouteMeasurementContext.matches(profile.lastDelayNetworkKey, networkKey) -> 3
                profile.lastDelayMs?.let { it in 1L..9_999L } == true -> 2
                else -> 4
            }
            profile.lastDelayMs?.let { it in 1L..9_999L } != true -> 4
            profile.lastDelaySampleCount < 3 ||
                profile.lastDelaySuccessfulSamples !in
                    (profile.lastDelaySampleCount / 2 + 1)..profile.lastDelaySampleCount -> 1
            else -> 0
        }
    }

    fun isUnavailableForCleanup(profile: StoredG2RayProfile, now: Long = System.currentTimeMillis(), networkKey: String? = null): Boolean {
        return isDelayFresh(profile, now, networkKey) && profile.lastDelayMs == null &&
            profile.lastDelayError != null &&
            profile.delayFailureCount >= UNAVAILABLE_DELETE_FAILURES
    }

    fun delaySortValue(profile: StoredG2RayProfile, now: Long = System.currentTimeMillis(), networkKey: String? = null): Long {
        if (!isDelayFresh(profile, now, networkKey)) return Long.MAX_VALUE
        val median = profile.lastDelayMs?.takeIf { it in 1..9_999 } ?: return Long.MAX_VALUE
        return responseCost(median, profile.lastDelayP95Ms, profile.lastDelayJitterMs,
            profile.lastDelaySuccessfulSamples, profile.lastDelaySampleCount, profile.lastEdgeMs, profile.lastWarmMs)
    }

    /**
     * A delay test opens a new connection to the gateway, which takes one round trip for TCP and
     * one for TLS. The running VPN keeps connections open, so its requests do not pay for that.
     * Without this correction a near gateway wins although every request over it is slower.
     * It is only an estimate, because TLS takes longer at some gateways. The request itself still
     * needs at least the round trip that the connect took, so a slow connect is never an advantage.
     */
    internal fun warmDelay(median: Long, edgeMs: Long?): Long {
        val roundTrip = edgeMs?.coerceAtLeast(0L) ?: 0L
        return (median - 2L * roundTrip).coerceAtLeast(roundTrip).coerceAtMost(median)
    }

    internal fun responseCost(
        median: Long, tail: Long?, jitter: Long?, successes: Int, samples: Int, edgeMs: Long? = null,
        warmMs: Long? = null
    ): Long {
        val p95 = tail?.takeIf { it in median..60_000L } ?: median
        val jitterPenalty = jitter?.takeIf { it in 0..60_000L } ?: 0L
        val retries = (samples.coerceAtLeast(0) - successes.coerceAtLeast(0)).coerceAtLeast(0)
        // The core races for its connections and keeps them. How much the setup of single ones varies
        // says little about a page once the time over an open connection is known.
        if (warmMs != null && warmMs in 1L..60_000L) return warmMs + retries * 50L
        return warmDelay(median, edgeMs) + (p95 - median) / 2L + jitterPenalty + retries * 300L
    }

    internal fun transferCost(performance: RoutePerformanceSummary?): Long {
        if (performance?.success != true) return 0L
        // A small page/feed payload matters more here than bulk throughput.
        fun transferMs(bytes: Long, rate: Long) = (bytes * 1_000L / rate).coerceAtMost(5_000L)
        val download = performance.downloadBps?.takeIf { it > 0L }
            ?.let { transferMs(256L * 1024, it) } ?: UNKNOWN_TRANSFER_PENALTY_MS
        val upload = performance.uploadBps?.takeIf { it > 0L }
            ?.let { transferMs(32L * 1024, it) / 2L } ?: MISSING_UPLOAD_SAMPLE_PENALTY_MS
        return download + upload
    }

    /**
     * What a transfer adds to the time over an open connection. A single download mostly shows which
     * path the carrier gave to its connection, and the core leaves bad ones. Samples of equally fast
     * gateways differ by half, so only a transfer that took over twice as long as the best one counts.
     */
    internal fun transferExcess(performance: RoutePerformanceSummary?, bestCost: Long): Long =
        (transferCost(performance) - 2L * bestCost).coerceAtLeast(0L)

    internal fun freshPerformance(
        profile: StoredG2RayProfile, now: Long, networkKey: String?
    ): RoutePerformanceSummary? {
        if (!isThroughputFresh(profile, now, networkKey)) return null
        return RoutePerformanceSummary(true, profile.lastDownloadBps, profile.lastUploadBps, profile.lastThroughputError)
    }

    private fun hasFreshTransferFailure(profile: StoredG2RayProfile, now: Long, networkKey: String?): Boolean =
        profile.hasRecentFailedDownload(now, networkKey, THROUGHPUT_FRESHNESS_MS)

    internal fun transferLabel(
        profile: StoredG2RayProfile, networkKey: String?, now: Long = System.currentTimeMillis()
    ): String? {
        val sample = freshPerformance(profile, now, networkKey)
        return when {
            sample != null -> {
                val upload = sample.uploadBps?.takeIf { it > 0L }
                    ?.let { "  UL ${SpeedFormatter.formatBps(it)}" }.orEmpty()
                "Route sample: DL ${SpeedFormatter.formatBps(requireNotNull(sample.downloadBps))}$upload"
            }
            hasFreshTransferFailure(profile, now, networkKey) -> "Route sample: transfer failed"
            profile.lastThroughputTestedAt != null -> "Route sample: stale; run Optimize"
            else -> null
        }
    }

    private fun lastDelayCost(profile: StoredG2RayProfile): Long {
        val median = profile.lastDelayMs?.takeIf { it in 1..9_999 } ?: return Long.MAX_VALUE
        return responseCost(median, profile.lastDelayP95Ms, profile.lastDelayJitterMs,
            profile.lastDelaySuccessfulSamples, profile.lastDelaySampleCount, profile.lastEdgeMs, profile.lastWarmMs)
    }

    private fun lastPerformance(profile: StoredG2RayProfile): RoutePerformanceSummary? =
        profile.lastDownloadBps?.takeIf { it > 0L }?.let {
            RoutePerformanceSummary(true, it, profile.lastUploadBps, profile.lastThroughputError)
        }

    internal fun sortForBrowsing(
        profiles: List<StoredG2RayProfile>, now: Long = System.currentTimeMillis(), networkKey: String?
    ): List<StoredG2RayProfile> {
        // The rank already separates fresh results from older ones, so within a rank
        // the last known values decide and the list never loses its best-to-worst order.
        val delays = profiles.associate { it.id to lastDelayCost(it) }
        val performance = profiles.filter { delays[it.id] != Long.MAX_VALUE }
            .mapNotNull { profile ->
                (freshPerformance(profile, now, networkKey) ?: lastPerformance(profile).takeUnless {
                    isDelayFresh(profile, now, networkKey)
                })?.let { profile.id to it }
            }.toMap()
        // On a slow network every measured download is slow. A route without a sample is then
        // assumed to be like the others, not better than all routes that were really tried.
        // Only results of the same network and age tell what is slow: a download over Wi-Fi says nothing
        // about the mobile routes.
        val groups = profiles.associate { it.id to (rank(it, now, networkKey).coerceAtLeast(1) to it.lastDelayNetworkKey) }
        val measured = performance.entries.groupBy({ groups[it.key] }, { transferCost(it.value) }).mapValues { it.value.sorted() }
        fun unknown(costs: List<Long>?) = if (costs == null) 0L
            else maxOf(UNKNOWN_TRANSFER_PENALTY_MS, costs[(costs.size - 1) / 2])
        return profiles.sortedWith(compareBy<StoredG2RayProfile> { rank(it, now, networkKey) }
            .thenBy { hasFreshTransferFailure(it, now, networkKey) }
            .thenBy { profile ->
                val delay = delays.getValue(profile.id)
                val costs = measured[groups[profile.id]]
                if (delay == Long.MAX_VALUE) delay
                else delay + when (val sample = performance[profile.id]) {
                    null -> if (profile.lastWarmMs != null) UNTRIED_TRANSFER_MS else unknown(costs)
                    else -> if (profile.lastWarmMs != null) transferExcess(sample, costs!!.first())
                        else transferCost(sample)
                }
            }
            .thenByDescending { it.lastDelayTestedAt ?: 0L }
            .thenBy { it.createdAt })
    }
}
