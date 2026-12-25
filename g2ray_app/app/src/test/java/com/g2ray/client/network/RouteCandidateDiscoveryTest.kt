package com.g2ray.client.network

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.ResponseBody
import okhttp3.MediaType
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
class RouteCandidateDiscoveryTest {
    @Test
    fun unavailableResolversUseOnlyMatchingCachedHintsAndKeepSavedProvenance() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { emptyList() }
        val endpoint = RouteEndpoint("space-443.app.github.dev", 443)
        val other = endpoint.copy(port = 8443)
        val results = discovery.discover(
            targets = mapOf(endpoint to listOf("20.85.77.48"), other to emptyList()),
            hints = mapOf(endpoint to listOf("20.85.77.48", "8.8.8.8", "127.0.0.1", "fake.host"),
                endpoint.copy(hostname = "other.example.org") to listOf("1.1.1.1"))
        )
        assertEquals(listOf("20.85.77.48", "8.8.8.8"), results.map { it.address })
        assertTrue(results.all { it.endpoint == endpoint })
        assertEquals(setOf("saved", "tunnel_hint"), results.first().sources)
        assertEquals(setOf("tunnel_hint"), results.last().sources)
    }

    @Test
    fun everyRegionalGatewayIsACandidateEvenWithABlockedResolver() = runTest {
        val gateways = mapOf("use2" to "40.84.90.94", "euw" to "57.153.247.10", "uks1" to "85.210.196.8")
        val asked = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val name = url.queryParameter("name")!!
            val region = name.substringAfter("v3-").substringBefore('.')
            if (region in gateways) asked += "${url.host} $region"
            // Cloudflare is unreachable, and Google knows only one of the three names.
            if (url.host == "cloudflare-dns.com") throw IOException("blocked")
            val address = gateways[region]?.takeIf { region == "use2" }
            val body = if (address == null) """{"Status":3,"Question":[{"name":"$name","type":1}]}"""
                else """{"Status":0,"Question":[{"name":"$name","type":1}],"Answer":[
                    {"name":"$name","type":5,"TTL":60,"data":"edge.eastus2.cloudapp.azure.com."},
                    {"name":"edge.eastus2.cloudapp.azure.com","type":1,"TTL":60,"data":"$address"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/dns-json".toMediaType())).build()
        }.build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = gateways.keys.toList()) { name ->
            if ("v3-euw." in name) listOf(InetAddress.getByName(gateways.getValue("euw"))) else emptyList()
        }
        val found = discovery.discover(listOf("space-443.app.github.dev"), listOf("40.84.90.94"))
        assertEquals(mapOf("40.84.90.94" to setOf("gateway_use2", "saved"), "57.153.247.10" to setOf("gateway_euw")),
            found.associate { it.address to it.sources })
        assertEquals(6, asked.size)
        asked.clear()
        assertTrue(discovery.discover(listOf("vpn.example.org")).isEmpty())
        assertTrue("A custom front must not get GitHub's gateways", asked.isEmpty())
        assertEquals(14, RouteCandidateDiscovery.GATEWAY_REGIONS.distinct().size)
    }

    private suspend fun RouteCandidateDiscovery.discover(
        hostnames: List<String>, existingAddresses: List<String> = emptyList(),
        maxCandidates: Int = RouteCandidateDiscovery.MAX_CANDIDATES
    ) = discover(hostnames.ifEmpty { listOf("") }.associate {
        RouteEndpoint(it, 443) to existingAddresses
    }, maxCandidates = maxCandidates)

    @Test
    fun unrelatedAndFailedDnsAnswersNeverBecomeRouteCandidates() = runBlocking {
        val host = "demo-443.app.github.dev"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val question = if (chain.request().url.host == "cloudflare-dns.com") "other.example" else host
            val status = if (chain.request().url.queryParameter("edns_client_subnet") == null) 0 else 2
            val body = """{"Status":$status,"Question":[{"name":"$question","type":1}],"Answer":[
                {"name":"unrelated.example","type":1,"data":"20.85.77.42"},
                {"name":"$host","type":5,"data":"edge.example."},
                {"name":"EDGE.example","type":1,"data":"20.85.77.43"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(body.toResponseBody()).build()
        }.build()
        try {
            val found = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { emptyList() }.discover(listOf(host))
            assertEquals(listOf("20.85.77.43"), found.map { it.address })
            assertEquals(setOf("google_doh"), found.single().sources)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun discover_cancellationInterruptsAnOutstandingSystemLookup() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body("""{"Answer":[]}""".toResponseBody("application/dns-json".toMediaType()))
                    .build()
            }
            .build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) {
            started.complete(Unit)
            release.await()
            emptyList()
        }
        val job = launch { discovery.discover(listOf("space-443.app.github.dev")) }
        try {
            withTimeout(5_000) { started.await() }
            job.cancel()
            val finishedPromptly = withTimeoutOrNull(1_500) { job.join(); true } ?: false
            assertTrue("Cancellation must interrupt the system-lookup wait", finishedPromptly)
        } finally {
            release.countDown()
            withTimeout(5_000) { job.cancelAndJoin() }
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun discover_deadlineAlsoCancelsRequestsStillQueuedInOkHttp() = runBlocking {
        val release = AtomicBoolean(false)
        val calls = CopyOnWriteArrayList<Call>()
        val dispatcher = Dispatcher().apply {
            maxRequests = 1
            maxRequestsPerHost = 1
        }
        val client = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) { calls += call }
            })
            .addInterceptor { chain ->
                while (!chain.call().isCanceled() && !release.get()) Thread.sleep(5)
                throw IOException("Request ended")
            }
            .build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { emptyList() }
        val job = async { discovery.discover(listOf("space-443.app.github.dev"), listOf("20.85.77.48")) }
        try {
            val result = withTimeout(7_000) { job.await() }
            assertEquals(listOf("20.85.77.48"), result.map { it.address })
            assertEquals(setOf("saved"), result.single().sources)
            assertEquals(7, calls.size)
            assertTrue("Deadlines must cancel both running and queued requests", calls.all { it.isCanceled() })
        } finally {
            release.set(true)
            client.dispatcher.cancelAll()
            withTimeout(5_000) { job.cancelAndJoin() }
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun discover_collectsValidAnswersAndPreservesTheirSources() = runTest {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val address = if (chain.request().url.host == "cloudflare-dns.com") "20.85.77.48" else "20.120.56.11"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body("""{"Status":0,"Question":[{"name":"space-443.app.github.dev","type":1}],
                        "Answer":[{"name":"space-443.app.github.dev.","type":1,"data":"$address"}]}"""
                        .toResponseBody("application/dns-json".toMediaType()))
                    .build()
            }
            .build()
        try {
            val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { listOf(InetAddress.getByName("20.125.70.28")) }
            val result = discovery.discover(listOf("space-443.app.github.dev"), listOf("20.85.77.48"))
            assertEquals(listOf("20.125.70.28", "20.85.77.48", "20.120.56.11"), result.map { it.address })
            assertEquals(setOf("system_dns"), result[0].sources)
            assertEquals(setOf("cloudflare_doh", "saved"), result[1].sources)
            assertTrue(result[2].sources.contains("google_doh"))
            assertEquals(6, result[2].sources.size)
        } finally {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun discover_cancellationCancelsInflightDohCallsWithoutWaitingForTheirTimeouts() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = AtomicBoolean(false)
        val calls = CopyOnWriteArrayList<Call>()
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) { calls += call }
            })
            .addInterceptor { chain ->
                started.complete(Unit)
                while (!chain.call().isCanceled() && !release.get()) Thread.sleep(5)
                throw IOException("Request ended")
            }
            .build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { emptyList() }
        val job = launch { discovery.discover(listOf("space-443.app.github.dev")) }
        try {
            withTimeout(5_000) { started.await() }
            job.cancel()
            val finishedPromptly = withTimeoutOrNull(1_500) { job.join(); true } ?: false
            assertTrue("Cancel must reach the in-flight requests, not wait for their timeout", finishedPromptly)
            assertTrue(calls.isNotEmpty())
            assertTrue("Canceled discovery must not leave running or queued HTTP calls", calls.all { it.isCanceled() })
        } finally {
            release.set(true)
            client.dispatcher.cancelAll()
            withTimeout(5_000) { job.cancelAndJoin() }
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun discover_oversizedDohIsRejectedWithoutLosingSystemOrSavedCandidates() = runTest {
        for (unknownLength in listOf(false, true)) {
            val payload = """{"Status":0,"Question":[{"name":"space-443.app.github.dev","type":1}],
                "Answer":[{"name":"space-443.app.github.dev","type":1,"data":"20.85.77.48"}],
                "padding":"${"x".repeat(65_536)}"}"""
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val body = if (unknownLength) object : ResponseBody() {
                        private val buffer = Buffer().writeUtf8(payload)
                        override fun contentType(): MediaType = "application/dns-json".toMediaType()
                        override fun contentLength(): Long = -1
                        override fun source(): BufferedSource = buffer
                    } else payload.toResponseBody("application/dns-json".toMediaType())
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body(body).build()
                }
                .build()
            try {
                val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { listOf(InetAddress.getByName("20.120.56.11")) }
                val result = discovery.discover(listOf("space-443.app.github.dev"), listOf("20.69.79.91"))
                assertEquals("unknownLength=$unknownLength", listOf("20.120.56.11", "20.69.79.91"), result.map { it.address })
                assertEquals(setOf("system_dns"), result[0].sources)
                assertEquals(setOf("saved"), result[1].sources)
            } finally {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun discover_unavailableResolversKeepValidSavedRoutes() = runTest {
        val client = OkHttpClient.Builder()
            .addInterceptor { throw IOException("Resolver unavailable") }
            .build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { throw IOException("Resolver unavailable") }

        val result = discovery.discover(listOf("space-443.app.github.dev"), listOf("20.85.77.48"))

        assertEquals(listOf("20.85.77.48"), result.map { it.address })
        assertEquals(setOf("saved"), result.single().sources)
    }

    @Test(expected = CancellationException::class)
    fun discover_propagatesSystemResolverCancellation() = runTest {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{\"Answer\":[]}".toResponseBody("application/dns-json".toMediaType()))
                    .build()
            }
            .build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { throw CancellationException("Scan canceled") }

        discovery.discover(listOf("space-443.app.github.dev"), listOf("20.85.77.48"))
    }

    @Test(expected = CancellationException::class)
    fun discover_propagatesDohCancellation() = runTest {
        val client = OkHttpClient.Builder()
            // Async OkHttp reports interceptor failures through IOException.
            .addInterceptor { throw IOException("Scan canceled", CancellationException("Scan canceled")) }
            .build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { emptyList() }

        discovery.discover(listOf("space-443.app.github.dev"), listOf("20.85.77.48"))
    }

    @Test
    fun extractIpv4Answers_keepsOnlyPublicARecordsAndDeduplicates() {
        val json = """
            {
              "Status": 0, "Question": [{"name": "edge.example", "type": 1}],
              "Answer": [
                {"name": "edge.example", "type": 1, "data": "20.85.77.48"},
                {"name": "edge.example", "type": 28, "data": "2606:4700::1"},
                {"name": "edge.example", "type": 1, "data": "10.0.0.1"},
                {"name": "edge.example", "type": 1, "data": "20.85.77.48"},
                {"name": "edge.example", "type": 1, "data": "20.120.56.11"}
              ]
            }
        """.trimIndent()

        assertEquals(
            listOf("20.85.77.48", "20.120.56.11"),
            RouteCandidateDiscovery.extractIpv4Answers(json, "edge.example").addresses
        )
    }

    @Test
    fun refusesTruncationAmbiguousChainsInvalidOwnersAndLoops() {
        val a = """{"name":"space.example","type":1,"data":"20.85.77.48"}"""
        val alias = """{"name":"space.example","type":5,"data":"edge.example"}"""
        val target = """{"name":"edge.example","type":1,"data":"20.85.77.48"}"""
        val cycle = """{"name":"edge.example","type":5,"data":"space.example"}"""
        fun parse(records: String, truncated: Boolean = false) = RouteCandidateDiscovery.extractIpv4Answers(
            """{"Status":0,"TC":$truncated,"Question":[{"name":"space.example","type":1}],"Answer":[$records]}""",
            "space.example"
        ).addresses
        assertEquals(listOf("20.85.77.48"), parse("$target,$alias"))
        assertTrue(parse(a, truncated = true).isEmpty())
        assertTrue(parse("$alias,$target,$a").isEmpty())
        assertTrue(parse("$alias,$target," + a.replace("20.85.77.48", "10.0.0.1")).isEmpty())
        assertTrue(parse("$alias,$cycle").isEmpty())
        assertTrue(parse("$alias,$target," + alias.replace("edge.", "other.")).isEmpty())
        assertTrue(parse(target).isEmpty())
        assertTrue(parse(alias.replace("edge.example", "invalid/address")).isEmpty())
    }

    @Test
    fun ttlUsesShortestLinkAndNetworkScopeAndDoesNotRefreshOnHits() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        var now = 1_000L
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            val json = """{"Status":0,"Question":[{"name":"space.example","type":1}],"Answer":[
                {"name":"space.example","type":5,"data":"edge.example.","TTL":10},
                {"name":"edge.example","type":1,"data":"20.85.77.48","TTL":300}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .header("Age", "2").message("OK").body(json.toResponseBody()).build()
        }.build()
        try {
            val discovery = RouteCandidateDiscovery(client, nowMs = { now }, gatewayRegions = emptyList()) { emptyList() }
            val network = RouteMeasurementContext.Snapshot("cell", 1L, 1L)
            val targets = mapOf(RouteEndpoint("space.example", 443) to emptyList<String>(),
                RouteEndpoint("space.example", 8443) to listOf("20.85.77.49"))
            val first = discovery.discover(targets, network)
            assertEquals(listOf(443, 8443, 8443), first.map { it.endpoint.port })
            assertEquals(7, calls.get())
            now += 7_999L
            assertEquals(first, discovery.discover(targets, network))
            assertEquals(7, calls.get())
            now++
            discovery.discover(targets, network)
            assertEquals(14, calls.get())
            discovery.discover(targets, network.copy(generation = 2L))
            assertEquals(21, calls.get())
            discovery.discover(targets, network.copy(networkKey = "wifi"))
            assertEquals(28, calls.get())
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun resolverFailuresKeepSavedRoutesSeparateAndBoundTheWholeScan() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        val release = CountDownLatch(1)
        try {
            val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { release.await(); emptyList() }
            val a = RouteEndpoint("a.example", 443)
            val b = RouteEndpoint("b.example", 443)
            val result = withTimeout(7_000) {
                discovery.discover(mapOf(a to listOf("20.85.77.1", "20.85.77.2"),
                    b to listOf("20.85.77.3")), maxCandidates = 2)
            }
            assertEquals(listOf(a to "20.85.77.1", b to "20.85.77.3"), result.map { it.endpoint to it.address })
        } finally {
            release.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun discover_withoutHostnames_keepsBoundedValidSavedCandidates() = runTest {
        val discovery = RouteCandidateDiscovery(OkHttpClient(), gatewayRegions = emptyList()) { emptyList() }

        val candidates = discovery.discover(
            hostnames = emptyList(),
            existingAddresses = listOf("20.85.77.48", "10.0.0.1", "20.85.77.48", "20.120.56.11"),
            maxCandidates = 1
        )

        assertEquals(listOf("20.85.77.48"), candidates.map { it.address })
        assertEquals(setOf("saved"), candidates.single().sources)
    }

    @Test
    fun discover_queriesOnlyABoundedCuratedSetOfGoogleEcsViews() = runTest {
        val urls = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                urls += chain.request().url.toString()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{\"Answer\":[]}".toResponseBody("application/dns-json".toMediaType()))
                    .build()
            }
            .build()
        val discovery = RouteCandidateDiscovery(client, gatewayRegions = emptyList()) { emptyList() }

        discovery.discover(listOf("space-443.app.github.dev", "space-8443.app.github.dev"))

        val ecsQueries = urls.map { it.toHttpUrl() }
            .count { it.queryParameter("edns_client_subnet") != null }
        assertEquals(5, ecsQueries)
    }
}
