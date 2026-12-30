package com.g2ray.client.vpn

import android.content.Context
import com.g2ray.client.data.EncryptedPrefsStore
import com.g2ray.client.data.SecureKeyValueStore
import com.g2ray.client.model.VpnEngineMode
import com.g2ray.client.network.RouteCandidateDiscovery
import com.g2ray.client.network.RouteEndpoint
import com.g2ray.client.parser.VlessUriParser
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal data class VpnSettingsSnapshot(
    val mode: VpnEngineMode = VpnEngineMode.Auto,
    val fastDnsEnabled: Boolean = true,
    val ipv4OnlyEnabled: Boolean = false,
    val dpiCompatibilityEnabled: Boolean = false,
    val autoRouteOptimizationEnabled: Boolean = true,
    val seamlessFailoverEnabled: Boolean = true,
    val routingPolicy: RoutingPolicy = RoutingPolicy(),
    val diagnosticsEnabled: Boolean = false,
    val standbyAccountId: String? = null,
    val localProxyEnabled: Boolean = false,
    val localProxyPort: Int = DEFAULT_LOCAL_PROXY_PORT,
    val exitRoute: ExitRoute = ExitRoute.Codespace,
    val cloudflareReady: Set<String> = emptySet()
)

// Below the range from which Android takes ports for ordinary connections, and used by no known app.
internal const val DEFAULT_LOCAL_PROXY_PORT = 27431
internal val LOCAL_PROXY_PORTS = 1024..65535

/** Persists the user's engine preference independently of a VPN service restart. */
class VpnEnginePreferences internal constructor(
    private val store: SecureKeyValueStore
) {
    constructor(context: Context) : this(EncryptedPrefsStore(context.applicationContext))

    internal fun readSettings(): VpnSettingsSnapshot = VpnSettingsSnapshot(
        mode = getMode(),
        fastDnsEnabled = isFastDnsEnabled(),
        ipv4OnlyEnabled = isIpv4OnlyEnabled(),
        dpiCompatibilityEnabled = isDpiCompatibilityEnabled(),
        autoRouteOptimizationEnabled = isAutoRouteOptimizationEnabled(),
        seamlessFailoverEnabled = isSeamlessFailoverEnabled(),
        routingPolicy = getRoutingPolicy(),
        diagnosticsEnabled = isDiagnosticsEnabled(),
        standbyAccountId = getStandbyAccountId(),
        localProxyEnabled = isLocalProxyEnabled(),
        localProxyPort = getLocalProxyPort(),
        exitRoute = getExitRoute(),
        cloudflareReady = getCloudflareReady()
    )

    fun getMode(): VpnEngineMode = VpnEngineMode.fromStorage(store.getString(PREF_VPN_ENGINE_MODE, null))

    fun setMode(mode: VpnEngineMode) {
        store.putString(PREF_VPN_ENGINE_MODE, mode.storageValue)
    }

    // Every new site opened 0.34 s sooner with it on the phone (26 December, 9 of 9 sites).
    fun isFastDnsEnabled(): Boolean = readBoolean(PREF_FAST_DNS_ENABLED, defaultValue = true)

    fun setFastDnsEnabled(enabled: Boolean) {
        store.putString(PREF_FAST_DNS_ENABLED, enabled.toString())
    }

    fun isIpv4OnlyEnabled(): Boolean = readBoolean(PREF_IPV4_ONLY_ENABLED)

    fun setIpv4OnlyEnabled(enabled: Boolean) {
        store.putString(PREF_IPV4_ONLY_ENABLED, enabled.toString())
    }

    fun isDpiCompatibilityEnabled(): Boolean = readBoolean(PREF_DPI_COMPATIBILITY_ENABLED)

    fun setDpiCompatibilityEnabled(enabled: Boolean) {
        store.putString(PREF_DPI_COMPATIBILITY_ENABLED, enabled.toString())
    }

    fun isAutoRouteOptimizationEnabled(): Boolean {
        return readBoolean(PREF_AUTO_ROUTE_OPTIMIZATION_ENABLED, defaultValue = true)
    }

    fun setAutoRouteOptimizationEnabled(enabled: Boolean) {
        store.putString(PREF_AUTO_ROUTE_OPTIMIZATION_ENABLED, enabled.toString())
    }

    fun isSeamlessFailoverEnabled(): Boolean {
        return readBoolean(PREF_SEAMLESS_FAILOVER_ENABLED, defaultValue = true)
    }

    fun setSeamlessFailoverEnabled(enabled: Boolean) {
        store.putString(PREF_SEAMLESS_FAILOVER_ENABLED, enabled.toString())
    }

    internal fun isLocalProxyEnabled(): Boolean = readBoolean(PREF_LOCAL_PROXY_ENABLED)

    internal fun getLocalProxyPort(): Int =
        store.getString(PREF_LOCAL_PROXY_PORT, null)?.toIntOrNull()?.takeIf { it in LOCAL_PROXY_PORTS }
            ?: DEFAULT_LOCAL_PROXY_PORT

    internal fun setLocalProxy(enabled: Boolean, port: Int) {
        require(port in LOCAL_PROXY_PORTS) { "Choose a port from ${LOCAL_PROXY_PORTS.first} to ${LOCAL_PROXY_PORTS.last}." }
        store.putStrings(mapOf(PREF_LOCAL_PROXY_ENABLED to enabled.toString(), PREF_LOCAL_PROXY_PORT to port.toString()))
    }

    internal fun getExitRoute(): ExitRoute = ExitRoute.fromStorage(store.getString(PREF_EXIT_ROUTE, null))

    internal fun setExitRoute(route: ExitRoute) = store.putString(PREF_EXIT_ROUTE, route.storageValue)

    /** Codespaces whose server is set up to send traffic on through Cloudflare. */
    internal fun getCloudflareReady(): Set<String> =
        store.getString(PREF_CLOUDFLARE_READY, null).orEmpty().split(' ').filterTo(linkedSetOf(), String::isNotEmpty)

    internal fun addCloudflareReady(codespace: String) = synchronized(store) {
        require(codespace.isNotBlank() && codespace.none(Char::isWhitespace)) { "Invalid Codespace name" }
        store.putString(PREF_CLOUDFLARE_READY, (getCloudflareReady() + codespace.lowercase()).joinToString(" "))
    }

    internal fun removeCloudflareReady(codespace: String) = synchronized(store) {
        store.putString(PREF_CLOUDFLARE_READY, (getCloudflareReady() - codespace.lowercase()).joinToString(" "))
    }

    internal fun getStandbyAccountId(): String? =
        store.getString(PREF_STANDBY_ACCOUNT_ID, null)?.takeIf { it.isNotBlank() }

    internal fun setStandbyAccountId(accountId: String?) {
        require(accountId == null || accountId.isNotBlank()) { "A standby Codespace account is required" }
        store.putString(PREF_STANDBY_ACCOUNT_ID, accountId)
    }

    fun getRoutingPolicy(): RoutingPolicy {
        val domains = store.getString("vpn_bypass_domains", null)
        val packages = store.getString("vpn_excluded_packages", null)
        val bypassIranianDomains = readBoolean("vpn_bypass_ir")
        // Invalid persisted rules must not introduce bypass or prevent a full-tunnel start.
        return runCatching {
            validateRoutingPolicy(RoutingPolicy(
                bypassIranianDomains,
                readRoutingStrings(domains, 100),
                readRoutingStrings(packages, 200).toSet(),
                customRulesEnabled = readBoolean("vpn_custom_routing_enabled"),
                customRules = store.getString("vpn_custom_routing_rules", null)?.let(RoutingRules::parse).orEmpty()
            ))
        }.getOrDefault(RoutingPolicy())
    }

    fun setRoutingPolicy(policy: RoutingPolicy) {
        store.putStrings(routingValues(policy))
    }

    internal fun transferValues(settings: VpnSettingsSnapshot): Map<String, String?> {
        require("com.g2ray.client" !in settings.routingPolicy.excludedPackages)
        return routingValues(settings.routingPolicy) + mapOf(
            PREF_VPN_ENGINE_MODE to settings.mode.storageValue,
            PREF_FAST_DNS_ENABLED to settings.fastDnsEnabled.toString(),
            PREF_IPV4_ONLY_ENABLED to settings.ipv4OnlyEnabled.toString(),
            PREF_DPI_COMPATIBILITY_ENABLED to settings.dpiCompatibilityEnabled.toString(),
            PREF_AUTO_ROUTE_OPTIMIZATION_ENABLED to settings.autoRouteOptimizationEnabled.toString(),
            PREF_SEAMLESS_FAILOVER_ENABLED to settings.seamlessFailoverEnabled.toString(),
            PREF_STANDBY_ACCOUNT_ID to settings.standbyAccountId,
            PREF_LOCAL_PROXY_ENABLED to settings.localProxyEnabled.toString(),
            PREF_LOCAL_PROXY_PORT to settings.localProxyPort.toString(),
            PREF_EXIT_ROUTE to settings.exitRoute.storageValue,
            PREF_CLOUDFLARE_READY to settings.cloudflareReady.joinToString(" ")
        )
    }

    private fun routingValues(policy: RoutingPolicy): Map<String, String> {
        val validated = validateRoutingPolicy(policy)
        return mapOf(
            "vpn_bypass_ir" to validated.bypassIranianDomains.toString(),
            "vpn_bypass_domains" to JSONArray(validated.bypassDomains).toString(),
            "vpn_excluded_packages" to JSONArray(validated.excludedPackages.sorted()).toString(),
            "vpn_custom_routing_enabled" to validated.customRulesEnabled.toString(),
            "vpn_custom_routing_rules" to RoutingRules.format(validated.customRules)
        )
    }

    private fun validateRoutingPolicy(policy: RoutingPolicy): RoutingPolicy {
        val domains = RoutingPolicy.parseDomains(policy.bypassDomains.joinToString("\n"))
        require(policy.excludedPackages.size <= 200 && policy.excludedPackages.all {
            it.length <= 255 && it.matches(Regex("[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+"))
        }) { "Invalid app selection" }
        return policy.copy(
            bypassDomains = domains,
            customRules = if (policy.customRules.isEmpty()) emptyList() else
                RoutingRules.parse(RoutingRules.format(policy.customRules))
        )
    }

    private fun readRoutingStrings(text: String?, limit: Int): List<String> {
        if (text == null) return emptyList()
        val array = JSONArray(text)
        require(array.length() <= limit) { "Too many saved routing rules" }
        return (0 until array.length()).map { array.get(it) as? String ?: error("Invalid saved routing rule") }
    }

    fun isDiagnosticsEnabled(): Boolean = readBoolean("vpn_diagnostics_enabled")
    fun setDiagnosticsEnabled(enabled: Boolean) = store.putString("vpn_diagnostics_enabled", enabled.toString())

    fun getLastRouteOptimizationAttemptAt(accountId: String, networkKey: String? = null): Long {
        if (!networkKey.isNullOrBlank() &&
            store.getString("${routeOptimizationAttemptKey(accountId)}_network", null) != networkKey
        ) return 0L
        return store.getString(routeOptimizationAttemptKey(accountId), null)
            ?.toLongOrNull()
            ?.coerceAtLeast(0L)
            ?: 0L
    }

    fun setLastRouteOptimizationAttemptAt(accountId: String, timestampMs: Long, networkKey: String? = null) {
        val key = routeOptimizationAttemptKey(accountId)
        store.putStrings(mapOf(key to timestampMs.coerceAtLeast(0L).toString(), "${key}_network" to networkKey))
    }

    // Untrusted scan hints, never resolver entries, profiles or route-health evidence.
    internal fun edgeHints(
        endpoints: Collection<RouteEndpoint>, nowMs: Long = System.currentTimeMillis()
    ): Map<RouteEndpoint, List<String>> {
        val keys = endpoints.mapNotNull { it.normalized() }.toSet()
        if (keys.isEmpty()) return emptyMap()
        return try {
            readEdgeHints(nowMs).filterKeys { it in keys }.mapValues { it.value.addresses }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An unavailable optional cache must never prevent a saved-profile scan.
            emptyMap()
        }
    }

    private data class EdgeHints(val at: Long, val addresses: List<String>)

    private fun validatedAddresses(addresses: Sequence<String>) = addresses
        .filter(VlessUriParser::isUsablePublicIpv4).distinct()
        .take(RouteCandidateDiscovery.MAX_CANDIDATES).toList()

    private fun readEdgeHints(nowMs: Long): Map<RouteEndpoint, EdgeHints> {
        val raw = store.getString(PREF_EDGE_HINTS, null) ?: return emptyMap()
        if (raw.length > 32_768) return emptyMap()
        val rows = try { JSONArray(raw) } catch (_: org.json.JSONException) { return emptyMap() }
        return buildMap {
            for (index in 0 until minOf(rows.length(), MAX_HINT_ENDPOINTS)) {
                val row = rows.optJSONObject(index) ?: continue
                val at = row.optLong("at", 0L)
                if (at !in 1L..nowMs || nowMs - at >= EDGE_HINT_TTL_MS) continue
                val endpoint = RouteEndpoint(row.optString("host"), row.optInt("port")).normalized() ?: continue
                val ips = row.optJSONArray("ips") ?: continue
                val addresses = validatedAddresses((0 until ips.length()).asSequence().map { ips.optString(it) })
                if (addresses.isNotEmpty()) put(endpoint, EdgeHints(at, addresses))
            }
        }
    }

    internal fun rememberEdgeHints(
        endpoint: RouteEndpoint, addresses: List<String>, nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val key = endpoint.normalized() ?: return false
        val validated = validatedAddresses(addresses.asSequence())
        if (nowMs <= 0L || validated.isEmpty()) return false
        synchronized(store) {
            val rows = JSONArray()
            fun add(host: RouteEndpoint, data: EdgeHints) {
                rows.put(JSONObject().put("host", host.hostname).put("port", host.port)
                    .put("at", data.at).put("ips", JSONArray(data.addresses)))
            }
            add(key, EdgeHints(nowMs, validated))
            for ((other, data) in readEdgeHints(nowMs)) {
                if (rows.length() == MAX_HINT_ENDPOINTS) break
                if (other != key) add(other, data)
            }
            store.putString(PREF_EDGE_HINTS, rows.toString())
        }
        return true
    }

    private fun readBoolean(key: String, defaultValue: Boolean = false): Boolean {
        return store.getString(key, null)?.toBooleanStrictOrNull() ?: defaultValue
    }

    private fun routeOptimizationAttemptKey(accountId: String): String {
        require(accountId.isNotBlank()) { "Account ID is empty" }
        return "$PREF_ROUTE_OPTIMIZATION_ATTEMPT_PREFIX$accountId"
    }

    companion object {
        internal const val EDGE_HINT_TTL_MS = 24 * 60 * 60 * 1000L
        private const val MAX_HINT_ENDPOINTS = 16
        private const val PREF_EDGE_HINTS = "vpn_edge_hints_v1"
        private const val PREF_VPN_ENGINE_MODE = "vpn_engine_mode"
        private const val PREF_FAST_DNS_ENABLED = "vpn_fast_dns_enabled"
        private const val PREF_IPV4_ONLY_ENABLED = "vpn_ipv4_only_enabled"
        private const val PREF_DPI_COMPATIBILITY_ENABLED = "vpn_dpi_compatibility_enabled"
        private const val PREF_AUTO_ROUTE_OPTIMIZATION_ENABLED = "vpn_auto_route_optimization_enabled"
        private const val PREF_SEAMLESS_FAILOVER_ENABLED = "vpn_seamless_failover_enabled"
        private const val PREF_LOCAL_PROXY_ENABLED = "vpn_local_proxy_enabled"
        private const val PREF_LOCAL_PROXY_PORT = "vpn_local_proxy_port"
        private const val PREF_EXIT_ROUTE = "vpn_exit_route"
        private const val PREF_CLOUDFLARE_READY = "vpn_cloudflare_ready_codespaces"
        private const val PREF_STANDBY_ACCOUNT_ID = "vpn_standby_account_id"
        private const val PREF_ROUTE_OPTIMIZATION_ATTEMPT_PREFIX = "vpn_route_optimization_attempt_"
    }
}
