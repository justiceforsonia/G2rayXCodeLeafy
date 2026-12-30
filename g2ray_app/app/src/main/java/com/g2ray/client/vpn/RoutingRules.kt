package com.g2ray.client.vpn

import com.squareup.moshi.JsonReader
import java.net.IDN
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

enum class RoutingAction(val label: String, val tag: String) {
    Direct("Direct", "direct"),
    Block("Block", "block"),
    Proxy("Proxy", "proxy")
}

data class RoutingRule(
    val action: RoutingAction,
    val enabled: Boolean = true,
    val remarks: String = "",
    val domains: List<String> = emptyList(),
    val ip: List<String> = emptyList(),
    val protocols: List<String> = emptyList(),
    val network: String? = null,
    val port: String? = null
) {
    fun matchSummary(): String = buildList {
        addAll(domains)
        addAll(ip)
        addAll(protocols)
        network?.let(::add)
        port?.let { add("port $it") }
    }.joinToString(", ")

    internal fun matchFields(): JSONObject = JSONObject().apply {
        if (domains.isNotEmpty()) put("domain", JSONArray(domains.map { it.removePrefix("keyword:") }))
        if (ip.isNotEmpty()) put("ip", JSONArray(ip))
        if (protocols.isNotEmpty()) put("protocol", JSONArray(protocols))
        network?.let { put("network", it) }
        port?.let { put("port", it) }
    }

    /**
     * The part of a direct rule that a public DNS server could match. A server at home is no leak and
     * cannot be reached through the tunnel, and whoever names a port has decided about it.
     */
    internal fun publicPartWithoutPort(): RoutingRule? {
        if (action != RoutingAction.Direct || port != null) return null
        val part = copy(domains = domains - setOf("geosite:private"), ip = ip - setOf("geoip:private"))
        return part.takeUnless { it.domains.isEmpty() != domains.isEmpty() || it.ip.isEmpty() != ip.isEmpty() }
    }

    /** Whether the user asked for UDP 443 itself. Other rules see the same website over TCP. */
    internal fun requestsQuic(): Boolean {
        if (action == RoutingAction.Block) return false
        val networks = network?.split(',')?.map { it.trim().lowercase() }.orEmpty()
        if (networks.isNotEmpty() && "udp" !in networks) return false
        if (networks.isEmpty() && port == null && "quic" !in protocols) return false
        return port == null || port.split(',').any { part ->
            val ends = part.trim().split('-').mapNotNull { it.trim().toIntOrNull() }
            ends.isNotEmpty() && 443 in ends.first()..ends.last()
        }
    }
}

/** A subset of rule JSON, not an import of arbitrary Xray configuration. */
object RoutingRules {
    const val MAX_TEXT_CHARS = 64_000
    private const val MAX_RULES = 64
    private const val MAX_MATCHERS = 512
    private val allowedKeys = setOf("outboundTag", "enabled", "remarks", "domain", "ip", "protocol",
        "network", "port", "id", "locked", "type")
    private val geoSites = setOf("private", "category-ir", "category-ads-all")
    private val geoIps = setOf("private", "ir")
    private val protocols = setOf("bittorrent", "http", "tls", "quic")
    private val hostLabel = Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")
    private val keywordPattern = Regex("[a-z0-9._-]{1,128}")
    private val listSeparators = Regex("[\\s,;]+")

    fun parse(text: String): List<RoutingRule> {
        require(text.length <= MAX_TEXT_CHARS) { "Routing rules are too large" }
        val values = try {
            JsonReader.of(Buffer().writeUtf8(text)).use { reader ->
                val list = reader.readJsonValue() as? List<*> ?: error("Expected a JSON array")
                require(reader.peek() == JsonReader.Token.END_DOCUMENT)
                list
            }
        } catch (_: Exception) {
            throw IllegalArgumentException("Paste one valid JSON array of routing rules")
        }
        require(values.size <= MAX_RULES) { "Use at most $MAX_RULES routing rules" }
        var matchers = 0
        val parsed = values.mapIndexed { index, value ->
            try {
                val fields = value as? Map<*, *> ?: error("Expected an object")
                val unsupported = fields.keys - allowedKeys
                require(unsupported.isEmpty()) { "Unsupported fields: ${unsupported.joinToString()}" }
                fun string(key: String): String? = if (key !in fields) null else
                    fields[key] as? String ?: error("$key must be text")
                fun strings(key: String): List<String> = if (key !in fields) emptyList() else
                    (fields[key] as? List<*> ?: error("$key must be an array")).map {
                        (it as? String)?.trim()?.takeIf(String::isNotEmpty)
                            ?: error("$key entries must be nonempty text")
                    }.also {
                        matchers += it.size
                        require(it.size <= 128 && matchers <= MAX_MATCHERS) { "Too many matchers" }
                    }
                fun boolean(key: String, default: Boolean): Boolean =
                    if (key !in fields) default else fields[key] as? Boolean ?: error("$key must be true or false")

                require(string("type") in setOf(null, "field")) { "Only field rules are supported" }
                val action = RoutingAction.entries.find { it.tag.equals(string("outboundTag")?.trim(), true) }
                    ?: error("Action must be direct, block, or proxy")
                val remarks = string("remarks")?.trim().orEmpty()
                require(remarks.length <= 120 && remarks.none(Char::isISOControl)) { "Invalid rule name" }
                require((string("id")?.length ?: 0) <= 128) { "Invalid rule ID" }
                boolean("locked", false) // External editor metadata, not a protected built-in rule.
                val domains = strings("domain").map(::normalizeDomainMatcher).distinct()
                val ips = strings("ip").map(::normalizeIp).distinct()
                val protos = strings("protocol").map { it.lowercase() }.distinct().also {
                    require(it.all { protocol -> protocol in protocols }) { "Unsupported application protocol" }
                }
                val network = string("network")?.split(',')?.map { it.trim().lowercase() }?.distinct()?.let { names ->
                    require(names.all { it == "tcp" || it == "udp" }) { "Network must be tcp, udp, or tcp,udp" }
                    names.joinToString(",")
                }
                val port = if ("port" !in fields) null else normalizePort(fields["port"])
                require(domains.isNotEmpty() || ips.isNotEmpty() || protos.isNotEmpty() || network != null || port != null) {
                    "At least one matcher is required"
                }
                RoutingRule(action, boolean("enabled", true), remarks, domains, ips, protos, network, port)
            } catch (error: IllegalArgumentException) {
                throw IllegalArgumentException("Rule ${index + 1}: ${error.message}", error)
            } catch (error: IllegalStateException) {
                throw IllegalArgumentException("Rule ${index + 1}: ${error.message}", error)
            }
        }
        require(format(parsed).length <= MAX_TEXT_CHARS) { "Normalized routing rules are too large" }
        return parsed
    }

    fun format(rules: List<RoutingRule>): String = JSONArray().apply {
        rules.forEach { rule ->
            put(rule.matchFields().apply {
                if (rule.domains.isNotEmpty()) put("domain", JSONArray(rule.domains))
                put("outboundTag", rule.action.tag)
                put("enabled", rule.enabled)
                if (rule.remarks.isNotEmpty()) put("remarks", rule.remarks)
            })
        }
    }.toString(2)

    fun plainDomains(text: String): List<String> {
        val values = text.split(listSeparators).filter(String::isNotBlank)
        require(values.size <= 100) { "Use at most 100 bypass domains" }
        return values.map { host(it, allowTld = false, allowWildcard = true) }.distinct()
    }

    private fun normalizeDomainMatcher(raw: String): String {
        val prefix = raw.substringBefore(':', "").lowercase()
        val value = raw.substringAfter(':', raw).trim().lowercase()
        return when (prefix) {
            "", "domain" -> "domain:${host(value, allowTld = prefix == "domain" || value.startsWith('.'), allowWildcard = true)}"
            "full" -> "full:${host(value, allowTld = true, allowWildcard = false)}"
            "keyword" -> {
                require(keywordPattern.matches(value)) { "Invalid keyword" }
                "keyword:$value"
            }
            "geosite" -> {
                require(value in geoSites) { "Available geosite lists: ${geoSites.joinToString()}" }
                "geosite:$value"
            }
            else -> error("Unsupported domain matcher. Use domain, full, keyword, or geosite")
        }
    }

    private fun host(raw: String, allowTld: Boolean, allowWildcard: Boolean): String {
        val error = "Enter domain names, such as example.ir; not URLs, IPs or paths"
        require(raw.length in 1..512) { error }
        val trimmed = raw.trim().trimEnd('.')
        val stars = trimmed.takeWhile { it == '*' || it == '\\' }
        val value = when {
            allowWildcard && '*' in stars && trimmed.getOrNull(stars.length) == '.' -> trimmed.drop(stars.length + 1)
            allowWildcard -> trimmed.removePrefix(".")
            else -> trimmed
        }
        val name = try { IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).lowercase() }
        catch (_: IllegalArgumentException) { throw IllegalArgumentException(error) }
        require(name.length in 1..253 && (allowTld || '.' in name) &&
            name.any { it in 'a'..'z' } && name.split('.').all { it.length <= 63 && hostLabel.matches(it) }) { error }
        return name
    }

    private fun normalizeIp(raw: String): String {
        val text = raw.lowercase()
        if (text.startsWith("geoip:")) {
            require(text.substringAfter(':') in geoIps) { "Available geoip lists: ${geoIps.joinToString()}" }
            return text
        }
        require(text.length <= 64) { "Invalid IP or CIDR range" }
        val components = text.split('/', limit = 3)
        val literal = components.first().removeSurrounding("[", "]")
        require(components.size <= 2 && '%' !in literal && SocketProtector.isNumericAddress(literal)) { "Invalid IP or CIDR range" }
        val ipv6 = ':' in literal
        val address = if (ipv6) literal else literal.split('.').joinToString(".") { it.toInt().toString() }
        if (components.size == 1) return address
        val prefix = components[1].toIntOrNull()
        require(prefix != null && prefix in 0..if (ipv6) 128 else 32) { "Invalid CIDR prefix" }
        return "$address/$prefix"
    }

    private fun normalizePort(value: Any?): String {
        val text = when (value) {
            is String -> value
            is Number -> value.toInt().takeIf { it.toDouble() == value.toDouble() }?.toString()
            else -> null
        }
        require(text != null && text.length in 1..256) { "Invalid port list" }
        fun number(raw: String): Int {
            val digits = raw.trim()
            val port = digits.toIntOrNull()
            require(port != null && port in 1..65535 && digits.all { it in '0'..'9' }) { "Invalid port" }
            return port
        }
        return text.split(',').map { item ->
            val bounds = item.split('-', limit = 3)
            val from = number(bounds[0])
            if (bounds.size == 1) from.toString() else {
                val to = number(bounds[1])
                require(bounds.size == 2 && from <= to) { "Invalid port range" }
                "$from-$to"
            }
        }.distinct().joinToString(",")
    }
}
