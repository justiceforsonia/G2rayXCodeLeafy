package com.g2ray.client.network

import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.vpn.SocketProtector
import java.io.IOException
import java.net.IDN
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

internal data class RouteEndpoint(val hostname: String, val port: Int) {
    fun normalized(): RouteEndpoint? {
        if (port !in 1..65535) return null
        return RouteCandidateDiscovery.normalizeHostname(hostname)?.let { RouteEndpoint(it, port) }
    }

    companion object {
        fun from(profile: G2RayProfile): RouteEndpoint? {
            // A numeric dial address uses its TLS identity; a custom front uses its own DNS, not Host.
            val dial = profile.address.trim()
            val host = if (SocketProtector.isNumericAddress(dial)) profile.sni else dial
            return RouteEndpoint(host.orEmpty(), profile.port).normalized()
        }
    }
}

internal data class DiscoveredRouteCandidate(
    val endpoint: RouteEndpoint,
    val address: String,
    val sources: Set<String>
)

/**
 * Discovers only DNS-advertised addresses for the exact Codespaces hostname.
 * Compatibility is established later by a real libXray request from the phone;
 * DNS presence by itself never makes a candidate eligible for persistence.
 */
internal class RouteCandidateDiscovery(
    httpClient: OkHttpClient,
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val gatewayRegions: List<String> = GATEWAY_REGIONS,
    private val systemLookup: (String) -> List<InetAddress>
) {
    private val httpClient = httpClient.newBuilder().followRedirects(false).build()
    internal data class Answer(val addresses: List<String>, val ttlSeconds: Long)
    private data class Cached(val addresses: List<String>, val expiresMs: Long)
    private val cache = linkedMapOf<Pair<RouteMeasurementContext.Snapshot, String>, Cached>()

    suspend fun discover(
        targets: Map<RouteEndpoint, List<String>>,
        network: RouteMeasurementContext.Snapshot? = null,
        maxCandidates: Int = MAX_CANDIDATES,
        hints: Map<RouteEndpoint, List<String>> = emptyMap()
    ): List<DiscoveredRouteCandidate> = coroutineScope {
        val limit = maxCandidates.coerceIn(1, MAX_CANDIDATES)
        val hosts = targets.keys.mapNotNull { normalizeHostname(it.hostname) }.distinct().take(MAX_HOSTNAMES)
        val lookups = hosts.associateWith { hostname ->
            mutableListOf(
                async(Dispatchers.IO) {
                    queryOrEmpty {
                        interruptibleDnsLookup { systemLookup(hostname) }
                            .filterIsInstance<Inet4Address>()
                            .mapNotNull(InetAddress::getHostAddress)
                            .map { it to SOURCE_SYSTEM }
                    }
                },
                async(Dispatchers.IO) {
                    queryOrEmpty { queryDoh(CLOUDFLARE_DOH, hostname, network).map { it to SOURCE_CLOUDFLARE } }
                },
                async(Dispatchers.IO) {
                    queryOrEmpty { queryDoh(GOOGLE_DOH, hostname, network).map { it to SOURCE_GOOGLE } }
                }
            )
        }
        // A few curated ECS views can expose legitimate anycast answers that
        // the phone's default resolver does not return. Keep this to the first
        // hostname and a small fixed list so discovery stays fast and bounded.
        lookups.entries.firstOrNull()?.let { (hostname, jobs) ->
            GOOGLE_ECS_SUBNETS.forEach { subnet ->
                jobs += async(Dispatchers.IO) {
                    queryOrEmpty {
                        queryDoh(GOOGLE_DOH, hostname, network, subnet)
                            .map { it to "google_ecs_$subnet" }
                    }
                }
            }
        }
        // GitHub runs one gateway per region under a fixed name, and each of them reaches every
        // Codespace. The Codespace's own name only gives the gateway nearest to the resolver.
        val gateways = hosts.any { it.endsWith(CODESPACES_SUFFIX) }.let { github ->
            if (!github) emptyList() else gatewayRegions.map { region ->
                async(Dispatchers.IO) { queryGateway(region, network) }
            }
        }
        val answers = lookups.mapValues { (_, jobs) -> jobs.awaitAll().flatten() }
        val regional = gateways.awaitAll().flatten()
        val groups = targets.map { (endpoint, saved) ->
            val sources = linkedMapOf<String, MutableSet<String>>()
            fun observe(address: String, source: String) {
                val ip = address.trim()
                if (VlessUriParser.isUsablePublicIpv4(ip)) sources.getOrPut(ip) { linkedSetOf() } += source
            }
            answers[normalizeHostname(endpoint.hostname)].orEmpty().forEach { (ip, source) -> observe(ip, source) }
            hints[endpoint.normalized()].orEmpty().forEach { observe(it, SOURCE_HINT) }
            if (normalizeHostname(endpoint.hostname)?.endsWith(CODESPACES_SUFFIX) == true) {
                regional.forEach { (ip, source) -> observe(ip, source) }
            }
            saved.forEach { observe(it, SOURCE_EXISTING) }
            sources.entries.take(limit).map { (ip, labels) -> DiscoveredRouteCandidate(endpoint, ip, labels) }
        }
        // Give each origin a turn before spending the rest of the scan on one large RRset.
        buildList {
            for (index in 0 until limit) {
                for (group in groups) {
                    group.getOrNull(index)?.let(::add)
                    if (size == limit) return@buildList
                }
            }
        }
    }

    private suspend fun queryGateway(
        region: String, network: RouteMeasurementContext.Snapshot?
    ): List<Pair<String, String>> {
        val name = "v3-$region.cluster.rel.tunnels.api.visualstudio.com"
        val source = SOURCE_GATEWAY + region
        // Some networks block one of the resolvers, so the next one is asked only without an answer.
        return queryOrEmpty(GATEWAY_QUERY_TIMEOUT_MS) { queryDoh(CLOUDFLARE_DOH, name, network).map { it to source } }
            .ifEmpty { queryOrEmpty(GATEWAY_QUERY_TIMEOUT_MS) { queryDoh(GOOGLE_DOH, name, network).map { it to source } } }
            .ifEmpty {
                queryOrEmpty(GATEWAY_QUERY_TIMEOUT_MS) {
                    interruptibleDnsLookup { systemLookup(name) }.filterIsInstance<Inet4Address>()
                        .mapNotNull(InetAddress::getHostAddress).map { it to source }
                }
            }
    }

    private suspend fun queryOrEmpty(
        timeoutMs: Long = QUERY_TIMEOUT_MS, query: suspend () -> List<Pair<String, String>>
    ): List<Pair<String, String>> {
        currentCoroutineContext().ensureActive()
        return try {
            withTimeoutOrNull(timeoutMs) { query() }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            emptyList()
        }
    }

    private suspend fun queryDoh(
        endpoint: String,
        hostname: String,
        network: RouteMeasurementContext.Snapshot?,
        ednsClientSubnet: String? = null
    ): List<String> {
        val url = endpoint.toHttpUrl().newBuilder()
            .addQueryParameter("name", hostname)
            .addQueryParameter("type", "A")
            .apply {
                ednsClientSubnet?.let { addQueryParameter("edns_client_subnet", it) }
            }
            .build()
        val key = network?.let { it to url.toString() }
        val start = nowMs()
        if (key != null) synchronized(cache) {
            cache[key]?.takeIf { start < it.expiresMs }?.let { return it.addresses }
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .get()
            .build()
        // Include dispatcher queue time in the deadline and cancel obsolete
        // network requests when the caller starts VPN or changes networks.
        val answer = suspendCancellableCoroutine<Answer> { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e.cause as? CancellationException ?: e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        Result.success(response.use { extractResponse(it, hostname) })
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                    continuation.resumeWith(result)
                }
            })
        }
        if (key != null && answer.addresses.isNotEmpty() && answer.ttlSeconds > 0) {
            synchronized(cache) {
                if (cache.size >= MAX_CACHE_ENTRIES) cache.remove(cache.keys.first())
                cache[key] = Cached(answer.addresses, start + answer.ttlSeconds * 1_000L)
            }
        }
        return answer.addresses
    }

    private fun extractResponse(response: Response, hostname: String): Answer {
        if (response.code != 200) throw IOException("DoH returned HTTP ${response.code}")
        val body = response.body ?: throw IOException("DoH returned an empty response")
        if (body.contentLength() > MAX_DOH_RESPONSE_BYTES) throw IOException("DoH response is too large")
        val source = body.source()
        source.request(MAX_DOH_RESPONSE_BYTES + 1)
        if (source.buffer.size > MAX_DOH_RESPONSE_BYTES) throw IOException("DoH response is too large")
        val answer = extractIpv4Answers(source.readUtf8(), hostname)
        val age = response.header("Age")?.let { it.toLongOrNull()?.coerceAtLeast(0) ?: Long.MAX_VALUE } ?: 0
        val policy = response.cacheControl
        if (policy.noStore || policy.noCache) return answer.copy(ttlSeconds = 0)
        val maxAge = policy.maxAgeSeconds.takeIf { it >= 0 }?.toLong() ?: MAX_TTL_SECONDS
        return answer.copy(ttlSeconds = minOf(answer.ttlSeconds, maxAge) - age)
    }

    companion object {
        private const val MAX_HOSTNAMES = 4
        const val MAX_CANDIDATES = 32
        private const val QUERY_TIMEOUT_MS = 5_000L
        private const val GATEWAY_QUERY_TIMEOUT_MS = 2_500L
        private const val CODESPACES_SUFFIX = ".app.github.dev"
        const val SOURCE_GATEWAY = "gateway_"
        val GATEWAY_REGIONS = listOf(
            "use", "use2", "usw2", "usw3", "euw", "eun1", "uks1", "inc1", "asse", "jpe1", "aue", "aue01", "auc1", "brs"
        )
        private const val MAX_CACHE_ENTRIES = 48
        private const val MAX_TTL_SECONDS = 300L
        private const val MAX_CNAME_DEPTH = 8
        private const val MAX_DOH_RESPONSE_BYTES = 65_536L
        private const val CLOUDFLARE_DOH = "https://cloudflare-dns.com/dns-query"
        private const val GOOGLE_DOH = "https://dns.google/resolve"
        const val SOURCE_HINT = "tunnel_hint"
        private const val SOURCE_EXISTING = "saved"
        private const val SOURCE_SYSTEM = "system_dns"
        private const val SOURCE_CLOUDFLARE = "cloudflare_doh"
        private const val SOURCE_GOOGLE = "google_doh"
        private val GOOGLE_ECS_SUBNETS = listOf(
            "1.1.1.0/24",
            "8.8.8.0/24",
            "9.9.9.0/24",
            "94.140.14.0/24",
            "185.228.168.0/24"
        )

        fun normalizeHostname(value: String): String? {
            val host = value.trim().removeSuffix(".")
            if (host.isEmpty() || host.length > 253) return null
            val ascii = try {
                IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).lowercase()
            } catch (_: IllegalArgumentException) {
                return null
            }
            return ascii.takeIf {
                it.length in 1..253 && '.' in it && !it.endsWith('.') && it.any { c -> c in 'a'..'z' }
            }
        }

        // Follow only the answer chain for the requested name. A CNAME is
        // evidence for the next owner, never an independently trusted dial host.
        internal fun extractIpv4Answers(json: String, requested: String): Answer {
            val empty = Answer(emptyList(), 0L)
            val root = JSONObject(json)
            if (root.optInt("Status", -1) != 0 || root.optBoolean("TC", false)) return empty
            val questions = root.optJSONArray("Question") ?: return empty
            if (questions.length() != 1) return empty
            val question = questions.optJSONObject(0) ?: return empty
            var owner = normalizeHostname(requested) ?: return empty
            if (question.optInt("type") != 1 || normalizeHostname(question.optString("name")) != owner) return empty
            val answers = root.optJSONArray("Answer") ?: return empty
            val records = (0 until answers.length()).mapNotNull { answers.optJSONObject(it) }
                .groupBy { normalizeHostname(it.optString("name")) }
            var ttl = MAX_TTL_SECONDS
            val seen = mutableSetOf<String>()
            while (seen.size <= MAX_CNAME_DEPTH && seen.add(owner)) {
                val ips = linkedSetOf<String>()
                var next: String? = null
                var hasAddress = false
                for (record in records[owner].orEmpty()) {
                    val data = record.optString("data").trim()
                    when (record.optInt("type")) {
                        1 -> {
                            hasAddress = true
                            if (VlessUriParser.isUsablePublicIpv4(data)) ips += data
                        }
                        5 -> {
                            val target = normalizeHostname(data) ?: return empty
                            if (next != null && next != target) return empty
                            next = target
                        }
                        else -> continue
                    }
                    ttl = minOf(ttl, record.optLong("TTL", 0L).coerceAtLeast(0L))
                }
                if (next == null) return Answer(ips.take(MAX_CANDIDATES), ttl)
                if (hasAddress) return empty
                owner = next
            }
            return empty
        }
    }
}
