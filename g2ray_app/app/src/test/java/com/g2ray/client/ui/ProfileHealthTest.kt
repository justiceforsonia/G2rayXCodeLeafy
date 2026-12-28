package com.g2ray.client.ui

import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.model.Transport
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileHealthTest {
    private val networkKey = "network-a"
    @Test
    fun resultsOfAnotherNetworkDoNotChangeTheOrderOfTheseRoutes() {
        val now = 100_000_000L
        fun route(id: String, network: String, warm: Long, download: Long?) = profile(now, 3, 3).copy(
            id = id, lastDelayMs = 900L, lastDelayP95Ms = 900L, lastDelayNetworkKey = network, lastWarmMs = warm,
            lastDownloadBps = download, lastUploadBps = download, lastThroughputTestedAt = now, lastThroughputNetworkKey = network
        )
        val proven = route("proven", networkKey, 250L, 1_500_000L)
        val untried = route("untried", networkKey, 300L, null)
        val wifi = route("wifi", "wifi", 40L, 200_000_000L)
        for (others in listOf(emptyList(), listOf(wifi))) assertEquals(listOf("proven", "untried"),
            ProfileHealth.sortForBrowsing(listOf(untried, proven) + others, now, networkKey).map { it.id }.take(2))
    }

    @Test
    fun aSlowConnectIsNoAdvantage() {
        // A request over an open connection takes at least one round trip, just like a connect.
        assertEquals(790L, ProfileHealth.warmDelay(800L, 790L))
        assertEquals(800L, ProfileHealth.warmDelay(800L, 5_000L))
        assertEquals("no jump where the estimate meets its limit", 1L,
            ProfileHealth.warmDelay(900L, 301L) - ProfileHealth.warmDelay(900L, 300L))
        assertEquals(1L, ProfileHealth.warmDelay(1L, 1L))
    }

    @Test
    fun legacyTimestampWithoutNetworkProvenanceIsNotCurrentPathEvidence() {
        val now = 1_000_000L
        assertFalse(ProfileHealth.isDelayFresh(profile(now, 3, 3).copy(lastDelayNetworkKey = null), now, networkKey))
    }

    @Test
    fun freshFailureDoesNotResurrectStoredSuccessOrAppearStale() {
        val now = 1_000_000L
        val stored = profile(now - 1000, 3, 3)
        val result = ProfileHealth.displayDelay(stored, ProfileDelayState(error = "timeout", testedAt = now, networkKey = networkKey), now, networkKey)
        assertEquals(null, result.delayMs)
        assertEquals(0, result.sampleCount)
        assertEquals("Unavailable", ProfileHealth.delayLabel(result))
    }

    @Test
    fun freshPersistedFailureAppearsUnavailableUntilItActuallyExpires() {
        val now = 1_000_000L
        val stored = profile(now, 0, 1).copy(lastDelayMs = null, lastDelayError = "timeout")
        assertEquals("Unavailable", ProfileHealth.delayLabel(ProfileHealth.displayDelay(stored, null, now, networkKey)))
        assertEquals("Stale; refresh", ProfileHealth.delayLabel(ProfileHealth.displayDelay(
            stored, null, now + ProfileHealth.DELAY_FRESHNESS_MS + 1, networkKey
        )))
    }

    @Test
    fun newSuccessDoesNotInheritAnOldErrorOrSampleCount() {
        val now = 1_000_000L
        val stored = profile(now - 1000, 3, 3).copy(lastDelayError = "old failure")
        val result = ProfileHealth.displayDelay(stored, ProfileDelayState(
            delayMs = 280, testedAt = now, sampleCount = 1, successfulSamples = 1, networkKey = networkKey
        ), now, networkKey)
        assertEquals(null, result.error)
        assertEquals("280 ms (quick)", ProfileHealth.delayLabel(result))
    }

    @Test
    fun delayTailLabelsReflectSuccessfulSampleCount() {
        val small = ProfileDelayState(delayMs = 100, p95Ms = 220, successfulSamples = 3, sampleCount = 5)
        assertEquals("100 ms (worst of 3: 220 ms)", ProfileHealth.delayLabel(small))
        assertEquals("p95 220 ms", ProfileHealth.tailLabel(small.copy(successfulSamples = 20, sampleCount = 20)))
        assertEquals(null, ProfileHealth.tailLabel(small.copy(successfulSamples = 0)))
        assertEquals(null, ProfileHealth.tailLabel(small.copy(successfulSamples = 6)))
        assertEquals(null, ProfileHealth.tailLabel(small.copy(p95Ms = null)))
    }

    @Test
    fun olderUiSnapshotDoesNotOverrideNewerPersistedMeasurement() {
        val now = 1_000_000L
        val result = ProfileHealth.displayDelay(profile(now, 3, 3), ProfileDelayState(
            error = "old failure", testedAt = now - 1, networkKey = networkKey
        ), now, networkKey)
        assertEquals(100L, result.delayMs)
        assertEquals(null, result.error)
    }

    @Test
    fun untestedAndInProgressRemainDistinct() {
        val now = 1_000_000L
        val stored = profile(now, 0, 0).copy(lastDelayMs = null, lastDelayTestedAt = null)
        assertEquals("Not tested", ProfileHealth.delayLabel(ProfileHealth.displayDelay(stored, null, now)))
        assertEquals("Testing...", ProfileHealth.delayLabel(ProfileHealth.displayDelay(
            stored, ProfileDelayState(testing = true), now
        )))
    }

    @Test
    fun delayResultsExpireAfterTheFreshnessWindow() {
        val now = 1_000_000L

        assertTrue(ProfileHealth.isDelayFresh(now - ProfileHealth.DELAY_FRESHNESS_MS, now))
        assertFalse(ProfileHealth.isDelayFresh(now - ProfileHealth.DELAY_FRESHNESS_MS - 1, now))
        assertFalse(ProfileHealth.isDelayFresh(null, now))
    }

    @Test
    fun lowSampleResultsRankBelowFullyMeasuredFreshResults() {
        val now = 1_000_000L
        val full = profile(now - 1_000, successfulSamples = 3, sampleCount = 3)
        val provisional = profile(now - 1_000, successfulSamples = 1, sampleCount = 3)

        assertEquals(0, ProfileHealth.rank(full, now, networkKey))
        assertEquals(1, ProfileHealth.rank(provisional, now, networkKey))
    }

    @Test
    fun oneSampleQuickScanIsProvisionalEvenWhenItSucceeds() {
        val now = 1_000_000L
        val quick = profile(now - 1_000, successfulSamples = 1, sampleCount = 1)

        assertEquals(1, ProfileHealth.rank(quick, now, networkKey))
    }

    @Test
    fun throughputSamplesExpireAndRejectFutureTimestamps() {
        val now = 10_000_000L
        val fresh = profile(now, successfulSamples = 3, sampleCount = 3).copy(
            lastDownloadBps = 1_000_000L,
            lastThroughputTestedAt = now - ProfileHealth.THROUGHPUT_FRESHNESS_MS,
            lastThroughputNetworkKey = networkKey
        )

        assertTrue(ProfileHealth.isThroughputFresh(fresh, now, networkKey))
        assertFalse(ProfileHealth.isThroughputFresh(
            fresh.copy(lastThroughputTestedAt = now - ProfileHealth.THROUGHPUT_FRESHNESS_MS - 1L),
            now, networkKey
        ))
        assertFalse(ProfileHealth.isThroughputFresh(fresh.copy(lastThroughputTestedAt = now + 1L), now, networkKey))
        assertFalse(ProfileHealth.isThroughputFresh(fresh.copy(lastDownloadBps = null), now, networkKey))
    }

    @Test
    fun cleanupRequiresRepeatedFailureAndNeverDeletesAHealthyProfile() {
        val now = 1_000_000L
        val oneFailure = profile(now, successfulSamples = 0, sampleCount = 1).copy(
            lastDelayMs = null,
            lastDelayError = "timeout",
            delayFailureCount = 1
        )
        val repeatedFailure = oneFailure.copy(delayFailureCount = ProfileHealth.UNAVAILABLE_DELETE_FAILURES)
        val healthy = profile(now, successfulSamples = 3, sampleCount = 3)

        assertFalse(ProfileHealth.isUnavailableForCleanup(oneFailure, now, networkKey))
        assertTrue(ProfileHealth.isUnavailableForCleanup(repeatedFailure, now, networkKey))
        assertFalse(ProfileHealth.isUnavailableForCleanup(healthy, now, networkKey))
    }

    @Test
    fun delaySortValue_penalizesTailLatencyAndJitter() {
        val now = 1_000_000L
        val stable = profile(now, successfulSamples = 3, sampleCount = 3).copy(
            lastDelayP95Ms = 110L,
            lastDelayJitterMs = 5L
        )
        val unstable = stable.copy(lastDelayP95Ms = 400L, lastDelayJitterMs = 80L)

        assertTrue(ProfileHealth.delaySortValue(stable, now, networkKey) < ProfileHealth.delaySortValue(unstable, now, networkKey))
    }

    @Test
    fun browsingOrderUsesRetriesTailAndUsefulSmallTransfersBeforeRawPing() {
        val now = 1_000_000L
        val stable = profile(now, 3, 3).copy(id = "stable", lastDelayMs = 150, lastDelayP95Ms = 170,
            lastDownloadBps = 4_000_000, lastUploadBps = 900_000,
            lastThroughputTestedAt = now, lastThroughputNetworkKey = networkKey)
        val slowTransfer = stable.copy(id = "slow-transfer", lastDelayMs = 80, lastDelayP95Ms = 100,
            lastDownloadBps = 300_000)
        val unstable = stable.copy(id = "unstable", lastDelayMs = 85, lastDelayP95Ms = 520,
            lastDelayJitterMs = 90, lastDelaySuccessfulSamples = 2)
        val failed = stable.copy(id = "failed", lastDelayMs = null, lastDelaySuccessfulSamples = 0)
        assertEquals(listOf("stable", "unstable", "slow-transfer", "failed"),
            ProfileHealth.sortForBrowsing(listOf(failed, slowTransfer, unstable, stable), now, networkKey).map { it.id })
    }

    @Test
    fun browsingOrderDoesNotUseOtherNetworksTransferNumbersOrAcceptHalfSuccess() {
        val now = 1_000_000L
        val fasterHttps = profile(now, 3, 3).copy(id = "fast", lastDelayMs = 100,
            lastDownloadBps = 100_000, lastThroughputTestedAt = now, lastThroughputNetworkKey = "other-network")
        val slowerHttps = profile(now, 3, 3).copy(id = "slow", lastDelayMs = 200)
        val halfSuccess = profile(now, 2, 4).copy(id = "provisional", lastDelayMs = 50)
        assertEquals(listOf("fast", "slow", "provisional"),
            ProfileHealth.sortForBrowsing(listOf(halfSuccess, slowerHttps, fasterHttps), now, networkKey).map { it.id })
    }

    @Test
    fun olderResultsKeepTheListFromBestToWorst() {
        val now = 30_000_000L
        val old = now - ProfileHealth.DELAY_FRESHNESS_MS - 1
        fun row(id: String, delay: Long?, tested: Long? = old, key: String = networkKey) = profile(now, 3, 3).copy(
            id = id, lastDelayMs = delay, lastDelayTestedAt = tested, lastDelayNetworkKey = key,
            lastDelayError = if (delay == null && tested != null) "timeout" else null)
        val rows = listOf(row("failed-old", null), row("untested", null, tested = null), row("slow-old", 900),
            row("other-network", 50, now, "other-network"), row("fast-old", 200), row("fresh", 800, now),
            row("failed-new", null, now), row("middle-old", 400))
        assertEquals(listOf("fresh", "fast-old", "middle-old", "slow-old", "other-network", "untested",
            "failed-new", "failed-old"), ProfileHealth.sortForBrowsing(rows, now, networkKey).map { it.id })
    }

    @Test
    fun recentTransferFailureRanksBelowAnUntestedTransferOnTheSameNetwork() {
        val now = 30_000_000L
        val failed = profile(now, 3, 3).copy(id = "failed", lastDelayMs = 80,
            lastThroughputTestedAt = now, lastThroughputError = "timeout", lastThroughputNetworkKey = networkKey)
        val untested = profile(now, 3, 3).copy(id = "untested", lastDelayMs = 150)
        assertEquals(listOf("untested", "failed"),
            ProfileHealth.sortForBrowsing(listOf(failed, untested), now, networkKey).map { it.id })
        assertEquals("Route sample: transfer failed", ProfileHealth.transferLabel(failed, networkKey, now))
        for (sample in listOf(failed.copy(lastThroughputNetworkKey = "other-network"),
            failed.copy(lastThroughputTestedAt = now - ProfileHealth.THROUGHPUT_FRESHNESS_MS - 1))) {
            assertEquals(listOf("failed", "untested"),
                ProfileHealth.sortForBrowsing(listOf(untested, sample), now, networkKey).map { it.id })
            assertEquals("Route sample: stale; run Optimize", ProfileHealth.transferLabel(sample, networkKey, now))
        }
    }

    @Test
    fun onASlowNetworkAnUnmeasuredDownloadDoesNotBeatAMeasuredOne() {
        val now = 10_000_000L
        fun row(id: String, delay: Long, rate: Long?) = profile(now, 3, 3).copy(
            id = id, lastDelayMs = delay, lastDelayP95Ms = delay, lastDelayJitterMs = 0L,
            lastDownloadBps = rate, lastUploadBps = rate, lastThroughputTestedAt = rate?.let { now },
            lastThroughputNetworkKey = rate?.let { networkKey }
        )
        val fast = row("fast", 1_200L, 250_000L)
        val slow = row("slow", 1_200L, 80_000L)
        val unknown = row("unknown", 1_250L, null)
        assertEquals(listOf("fast", "unknown", "slow"),
            ProfileHealth.sortForBrowsing(listOf(slow, unknown, fast), now, networkKey).map { it.id })
        // Two slow samples show that the network is slow, not that both routes are worse than an untried one.
        val alsoSlow = row("also-slow", 1_100L, 80_000L)
        assertEquals(listOf("also-slow", "slow", "unknown"),
            ProfileHealth.sortForBrowsing(listOf(unknown, slow, alsoSlow), now, networkKey).map { it.id })
    }

    @Test
    fun theListRanksByTheDelayOfOpenConnections() {
        val now = 10_000_000L
        fun row(id: String, delay: Long, edge: Long?) = profile(now, 3, 3).copy(
            id = id, lastDelayMs = delay, lastDelayP95Ms = delay, lastDelayJitterMs = 0L, lastEdgeMs = edge
        )
        val american = row("american", 960L, 188L)
        val european = row("european", 940L, 104L)
        assertEquals(listOf("american", "european"),
            ProfileHealth.sortForBrowsing(listOf(european, american), now, networkKey).map { it.id })
        assertEquals("960 ms (worst of 3: 960 ms)",
            ProfileHealth.delayLabel(ProfileHealth.displayDelay(american, null, now, networkKey)))
        assertEquals(584L, ProfileHealth.warmDelay(960L, 188L))
        assertEquals("an impossible connect time must not win", 300L, ProfileHealth.warmDelay(400L, 300L))
        assertEquals(400L, ProfileHealth.warmDelay(400L, null))
        // A measured time counts more than what a delay test lets one guess.
        assertEquals(listOf("european", "american"), ProfileHealth.sortForBrowsing(
            listOf(american.copy(lastWarmMs = 480L), european.copy(lastWarmMs = 250L)), now, networkKey).map { it.id })
        // One lost test connection does not outweigh much quicker requests, two of three do.
        assertEquals(340L, ProfileHealth.responseCost(1_400L, 1_900L, 500L, 2, 3, 200L, warmMs = 290L))
        assertEquals(390L, ProfileHealth.responseCost(1_400L, 1_900L, 500L, 1, 3, 200L, warmMs = 290L))
    }

    // Values of 26 December. Side by side, all these gateways gave the same download speed.
    @Test
    fun aSingleTransferSampleDoesNotOutweighTheTimeOfOpenConnections() {
        val now = 10_000_000L
        fun row(id: String, warm: Long, download: Long?, upload: Long? = 80_000L) = profile(now, 3, 3).copy(
            id = id, lastDelayMs = 1_300L, lastWarmMs = warm, lastDownloadBps = download, lastUploadBps = upload,
            lastThroughputTestedAt = download?.let { now }, lastThroughputNetworkKey = download?.let { networkKey })
        val european = row("european", 340L, 633_000L, 124_500L)
        val american = row("american", 240L, 438_000L, 63_500L)
        val untried = row("untried", 250L, null)
        val crawling = row("crawling", 230L, 60_000L, 20_000L)
        val equalButUntried = row("equal-but-untried", 340L, null)
        assertEquals(listOf("american", "untried", "european", "equal-but-untried", "crawling"),
            ProfileHealth.sortForBrowsing(
                listOf(crawling, equalButUntried, european, untried, american), now, networkKey).map { it.id })
    }

    @Test
    fun olderResultsStayReadableWithTheirAge() {
        val now = 10_000_000_000L
        val old = profile(now - 25 * 60_000L, 3, 3)
        assertEquals("last result 100 ms, 25 min ago", ProfileHealth.lastResultLabel(old, networkKey, now))
        assertEquals("last result 100 ms, 25 min ago, other connection",
            ProfileHealth.lastResultLabel(old, "network-b", now))
        assertEquals("last result 100 ms, 3 h ago",
            ProfileHealth.lastResultLabel(old.copy(lastDelayTestedAt = now - 3 * 3_600_000L), networkKey, now))
        assertEquals(null, ProfileHealth.lastResultLabel(old.copy(lastDelayMs = null), networkKey, now))
    }

    @Test
    fun anotherNetworksFreshSuccessIsRetainedButNeverRankedOrDisplayedAsCurrent() {
        val now = 1_000_000L
        val stored = profile(now, 3, 3)
        assertTrue(ProfileHealth.isDelayFresh(stored, now, networkKey))
        assertFalse(ProfileHealth.isDelayFresh(stored, now, "network-b"))
        assertFalse(ProfileHealth.isDelayFresh(stored, now, null))
        assertEquals(3, ProfileHealth.rank(stored, now, "network-b"))
        assertEquals(Long.MAX_VALUE, ProfileHealth.delaySortValue(stored, now, "network-b"))
        assertEquals("Stale; refresh", ProfileHealth.delayLabel(ProfileHealth.displayDelay(stored, null, now, "network-b")))
        assertEquals(100L, stored.lastDelayMs)
    }

    @Test
    fun historicalFailuresCannotDeleteAConfigOnAnotherNetworkOrAfterExpiry() {
        val now = 1_000_000L
        val failure = profile(now, 0, 3).copy(lastDelayMs = null, lastDelayError = "timeout", delayFailureCount = 3)
        assertTrue(ProfileHealth.isUnavailableForCleanup(failure, now, networkKey))
        assertFalse(ProfileHealth.isUnavailableForCleanup(failure, now, "network-b"))
        assertFalse(ProfileHealth.isUnavailableForCleanup(failure, now + ProfileHealth.DELAY_FRESHNESS_MS + 1L, networkKey))
        assertEquals(3, ProfileHealth.rank(failure, now, "network-b"))
    }

    @Test
    fun throughputNeedsItsOwnMatchingNetworkEvenAfterAFreshDelayMeasurement() {
        val now = 1_000_000L
        val stored = profile(now, 3, 3).copy(
            lastDownloadBps = 1_000_000L, lastThroughputTestedAt = now,
            lastDelayNetworkKey = "network-b", lastThroughputNetworkKey = networkKey
        )
        assertTrue(ProfileHealth.isDelayFresh(stored, now, "network-b"))
        assertFalse(ProfileHealth.isThroughputFresh(stored, now, "network-b"))
        assertTrue(ProfileHealth.isThroughputFresh(stored, now, networkKey))
    }

    @Test
    fun matchingUiResultWinsOverAnotherNetworkRegardlessOfTheOldTimestamp() {
        val now = 1_000_000L
        val stored = profile(now, 3, 3)
        val current = ProfileDelayState(delayMs = 250L, testedAt = now - 1L, networkKey = "network-b")
        assertEquals(250L, ProfileHealth.displayDelay(stored, current, now, "network-b").delayMs)
        assertEquals(100L, ProfileHealth.displayDelay(stored, current, now, networkKey).delayMs)
    }

    private fun profile(testedAt: Long, successfulSamples: Int, sampleCount: Int) = StoredG2RayProfile(
        id = "profile",
        accountId = "account",
        displayName = "Profile",
        rawUri = "vless://profile",
        transport = Transport.XHTTP,
        address = "example.com",
        port = 443,
        sni = "example.com",
        hostHeader = "example.com",
        path = "/",
        isDefault = true,
        createdAt = 1L,
        updatedAt = 1L,
        lastDelayMs = 100L,
        lastDelayTestedAt = testedAt,
        lastDelaySuccessfulSamples = successfulSamples,
        lastDelaySampleCount = sampleCount,
        lastDelayNetworkKey = networkKey
    )
}
