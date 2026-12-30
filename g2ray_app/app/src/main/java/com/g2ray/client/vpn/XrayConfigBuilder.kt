package com.g2ray.client.vpn

import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.ActiveVpnEngine
import com.g2ray.client.model.Transport
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.parser.VlessUriParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

object XrayConfigBuilder {
    const val VPN_TUN_MTU = 1500
    private const val DNS_INBOUND_TAG = "dns-inbound"
    private const val DNS_OUTBOUND_TAG = "dns-out"
    private const val LOCAL_PROXY_TAG = "local-proxy"
    private const val CLIENT_BUFFER_SIZE_KIB = 512
    // Reduce exposure to short phone-to-edge NAT idle windows. These probes
    // run only while the socket is otherwise idle.
    private const val OUTER_TCP_KEEPALIVE_IDLE_SECONDS = 25
    private const val OUTER_TCP_KEEPALIVE_INTERVAL_SECONDS = 15
    private const val PROXY_OUTBOUND_PREFIX = "proxy-"
    private const val PROXY_BALANCER_TAG = "proxy-balancer"
    private const val OBSERVATORY_PROBE_INTERVAL = "20s"
    private const val DNS_OVER_TLS_PORT = 853
    private const val MAX_LIVE_PROXY_OUTBOUNDS = 3
    private const val FAKE_DNS_IPV4_POOL = "240.0.0.0/12"
    private const val LOCAL_DNS = "198.18.0.2"
    private const val FAKE_DNS_POOL_SIZE = 65_535
    private const val DNS_POLICY_LEVEL = 1
    // Longer than Xray's own lookups may take (two DoH servers, four seconds each).
    private const val DNS_IDLE_SECONDS = 10
    // Same object the server exports. Xray's defaults (1 MB POSTs, 30 ms apart)
    // uploaded at half the speed or less through the Codespaces edge, at equal
    // latency (0.22 vs 0.47 MB/s on 2026-12-22 over a 0.78 MB/s uplink).
    private const val CODESPACE_XHTTP_EXTRA = """{"scMaxEachPostBytes":60000,"scMinPostsIntervalMs":10,"xmux":{"maxConnections":3,"hMaxRequestTimes":"600-900","hMaxReusableSecs":"1800-3000","hKeepAlivePeriod":20}}"""
    private const val DPI_COMPATIBILITY_FINAL_MASK = """{"tcp":[{"type":"fragment","settings":{"packets":"tlshello","lengths":["5","94","1"],"delays":["0"],"maxSplit":"0"}},{"type":"fragment","settings":{"packets":"1-1","lengths":["109","1"],"delays":["1"],"maxSplit":"355"}}]}"""

    /** True when a Codespace link has no `extra` of its own and gets the measured one. */
    internal fun usesCodespaceTuning(profile: G2RayProfile): Boolean =
        profile.transport == Transport.XHTTP && profile.xhttpExtraJson == null &&
            CodespaceProfileIdentity.hasKnownOrigin(profile)

    fun buildConfig(profile: G2RayProfile, socksPort: Int = 10808): String {
        val root = JSONObject()

        val log = JSONObject().apply {
            put("loglevel", "warning")
        }
        root.put("log", log)

        root.put("dns", buildProxyDnsObject())
        root.put("policy", buildClientPolicy())

        val inbounds = JSONArray()
        val localSocks = JSONObject().apply {
            put("port", socksPort)
            put("listen", "127.0.0.1")
            put("protocol", "socks")
            put("settings", JSONObject().apply {
                put("udp", true)
            })
        }
        inbounds.put(localSocks)
        root.put("inbounds", inbounds)

        val outbounds = JSONArray()
        outbounds.put(buildVlessOutbound(profile).apply { put("tag", "proxy") })
        root.put("outbounds", outbounds)

        return root.toString(2)
    }

    fun buildDelayTestConfig(
        profile: G2RayProfile,
        socksPort: Int,
        dpiCompatibilityEnabled: Boolean = false
    ): String {
        val root = JSONObject(buildConfig(profile, socksPort))
        if (dpiCompatibilityEnabled) {
            val streamSettings = root.getJSONArray("outbounds")
                .getJSONObject(0)
                .getJSONObject("streamSettings")
            streamSettings.getJSONObject("tlsSettings").put("fingerprint", "unsafe")
            if (!streamSettings.has("finalmask")) {
                streamSettings.put("finalmask", JSONObject(DPI_COMPATIBILITY_FINAL_MASK))
            }
        }
        return root.toString(2)
    }

    fun buildVpnConfig(
        profile: G2RayProfile,
        healthSocksPort: Int = 10808,
        engine: ActiveVpnEngine = ActiveVpnEngine.XrayNative,
        fakeDnsEnabled: Boolean = false,
        ipv4Only: Boolean = false,
        dpiCompatibilityEnabled: Boolean = false,
        tunFd: Int? = null,
        fallbackProfiles: List<G2RayProfile> = emptyList(),
        routingPolicy: RoutingPolicy = RoutingPolicy(),
        assetDirectory: String? = null,
        standbyProfile: G2RayProfile? = null,
        standbyAlternatives: List<G2RayProfile> = emptyList(),
        localProxyPort: Int? = null
    ): String {
        require(healthSocksPort in 1..65535) { "Health SOCKS port must be valid" }
        require(localProxyPort == null || (localProxyPort in 1..65535 && localProxyPort != healthSocksPort)) {
            "Local proxy port must be valid"
        }
        val root = JSONObject()
        val routeProfiles = compatibleRouteProfiles(profile, fallbackProfiles)
        val observePrimaryRoutes = routeProfiles.size > 1
        val balancedRoutes = observePrimaryRoutes || standbyProfile != null
        val customRules = routingPolicy.activeRules
        val sniffForRouting = routingPolicy.hasDomainBypass || customRules.isNotEmpty()

        root.put("log", JSONObject().apply {
            put("loglevel", "warning")
        })

        root.put("dns", buildProxyDnsObject(fakeDnsEnabled))
        // Xray deserializes the root env object as map[string]string. Keep the
        // descriptor textual here; a JSON number makes native-TUN startup fail
        // before the Android fd can be opened.
        val environment = JSONObject().apply {
            tunFd?.takeIf { it >= 0 }?.let {
                put("xray.tun.fd", it.toString())
                // Answer blocked QUIC at once so apps switch to TCP without waiting
                // for a timeout. Only a rule that asks for UDP 443 comes first; for all
                // others the same website follows over TCP and meets the same rule.
                // Always written: this process environment outlives one session.
                put("xray.tun.reject.quic", if (customRules.any { it.requestsQuic() }) "0" else "1")
            }
            // The pinned core applies its config environment before loading rules.
            assetDirectory?.let { put("xray.location.asset", it) }
        }
        if (environment.length() > 0) root.put("env", environment)
        if (fakeDnsEnabled) {
            // Xray's root schema uses camel-case `fakeDns`; the DNS server and
            // sniffing protocol tokens below intentionally remain `fakedns`.
            root.put("fakeDns", JSONObject().apply {
                put("ipPool", FAKE_DNS_IPV4_POOL)
                put("poolSize", FAKE_DNS_POOL_SIZE)
            })
        }
        root.put("policy", buildClientPolicy().apply {
            // Every name question comes from a port of its own, and the answer is there at
            // once. Under the long limit for apps each one kept 40 KB for 15 minutes.
            getJSONObject("levels").put("$DNS_POLICY_LEVEL", JSONObject().put("connIdle", DNS_IDLE_SECONDS))
            // The payload that really arrives shows whether the route still works.
            root.put("stats", JSONObject())
            put("system", JSONObject().put("statsOutboundDownlink", true).apply {
                if (standbyProfile != null) put("statsOutboundUplink", true)
            })
        })

        val localInboundTag = if (engine == ActiveVpnEngine.Hev) "tun-socks" else "health-socks"
        val dnsIngressTags = JSONArray().apply {
            if (engine == ActiveVpnEngine.XrayNative) {
                put("tun-in")
            }
            put(localInboundTag)
            // For apps that are told to use this port. The same DNS and routing rules apply to them.
            if (localProxyPort != null) put(LOCAL_PROXY_TAG)
        }
        root.put("inbounds", JSONArray().apply {
            if (engine == ActiveVpnEngine.XrayNative) {
                put(buildTunInbound(fakeDnsEnabled, ipv4Only, sniffForRouting))
            }
            put(buildSocksInbound(
                port = healthSocksPort,
                tag = localInboundTag,
                udp = engine == ActiveVpnEngine.Hev,
                sniffTraffic = engine == ActiveVpnEngine.Hev,
                fakeDnsEnabled = fakeDnsEnabled,
                domainBypassEnabled = sniffForRouting
            ))
            localProxyPort?.let {
                put(buildSocksInbound(it, LOCAL_PROXY_TAG, udp = true, sniffTraffic = true,
                    fakeDnsEnabled = fakeDnsEnabled, domainBypassEnabled = sniffForRouting))
            }
        })

        root.put("outbounds", JSONArray().apply {
            fun addProxy(routeProfile: G2RayProfile, tag: String) {
                put(buildVlessOutbound(routeProfile, dpiCompatibilityEnabled).apply {
                    put("tag", tag)
                    // XHTTP already manages its own multiplexing. Keep classic Mux
                    // disabled to avoid stream contention and configuration drift.
                    put("mux", JSONObject().apply {
                        put("enabled", false)
                        put("concurrency", -1)
                    })
                })
            }
            routeProfiles.forEachIndexed { index, routeProfile ->
                addProxy(routeProfile, if (balancedRoutes) "$PROXY_OUTBOUND_PREFIX$index" else "proxy")
            }
            // Outside the "proxy-" prefix: never probe or select an inactive
            // peer. Only the native balancer override can route traffic here.
            standbyProfile?.let { selected ->
                standbyRoutes(selected, standbyAlternatives).forEachIndexed { index, route ->
                    addProxy(route, if (index == 0) "g2ray-standby" else "g2ray-alt-$index")
                }
            }
            // There is no direct egress unless the user opted in to bypass.
            if (routingPolicy.hasDomainBypass || customRules.any { it.action == RoutingAction.Direct }) put(JSONObject().apply {
                put("tag", "bypass")
                put("protocol", "freedom")
                put("settings", JSONObject().put("domainStrategy", "UseIPv4"))
            })
            put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
            })
            // The DNS outbound hands intercepted DNS packets to Xray's DNS
            // module. Its DoH upstream requests are routed back to proxy.
            put(JSONObject().apply {
                put("tag", DNS_OUTBOUND_TAG)
                put("protocol", "dns")
                put("settings", JSONObject().put("userLevel", DNS_POLICY_LEVEL))
            })
        })

        if (observePrimaryRoutes) {
            root.put("observatory", JSONObject().apply {
                put("subjectSelector", JSONArray().put(PROXY_OUTBOUND_PREFIX))
                put("probeURL", "https://cp.cloudflare.com/generate_204")
                put("probeInterval", OBSERVATORY_PROBE_INTERVAL)
                put("enableConcurrency", true)
            })
        }

        root.put("routing", JSONObject().apply {
            // Every VPN ingress path has an explicit outbound rule. Keep
            // routing domain-transparent and let the proxied DNS path handle
            // resolution instead of triggering an unnecessary fallback lookup.
            put("domainStrategy", "AsIs")
            if (balancedRoutes) {
                put("balancers", JSONArray().put(JSONObject().apply {
                    put("tag", PROXY_BALANCER_TAG)
                    put("selector", JSONArray().put(PROXY_OUTBOUND_PREFIX))
                    if (observePrimaryRoutes) {
                        put("strategy", JSONObject().put("type", "leastPing"))
                        put("fallbackTag", "${PROXY_OUTBOUND_PREFIX}0")
                    } else {
                        // Exactly one eligible primary. No observatory or fallback
                        // tag (Xray requires an observatory if fallback is set).
                        put("strategy", JSONObject().put("type", "random"))
                    }
                }))
            }
            put("rules", JSONArray().apply {
                // Android sends resolver traffic to the TUN just like normal
                // traffic. Capture it explicitly so browsers cannot depend on
                // a local-network DNS path while the tunnel is active.
                put(JSONObject().apply {
                    put("type", "field")
                    put("inboundTag", dnsIngressTags)
                    put("port", "53")
                    put("outboundTag", DNS_OUTBOUND_TAG)
                })
                // Non-local DoH requests emitted by the built-in DNS module
                // must use the VLESS route, not the physical network.
                put(JSONObject().apply {
                    put("type", "field")
                    put("inboundTag", JSONArray().put(DNS_INBOUND_TAG))
                    putProxyTarget(balancedRoutes)
                })
                // Android may probe the advertised DNS server for encrypted DNS.
                // This virtual address is local only; never send those probes to a
                // bypass rule or to the remote exit. Explicit external DoT is untouched.
                if (fakeDnsEnabled) put(JSONObject().apply {
                    put("type", "field")
                    put("inboundTag", dnsIngressTags)
                    put("ip", JSONArray().put("$LOCAL_DNS/32"))
                    put("outboundTag", "block")
                })
                if (sniffForRouting) {
                    val verificationHosts = SocksRunningRouteProbe.HEALTH_URLS.map { it.toHttpUrl().host }.filter { host ->
                        customRules.isNotEmpty() ||
                            routingPolicy.bypassDomains.any { host == it || host.endsWith(".$it") }
                    }
                    // Custom and legacy routes cannot bypass or block proof of the proxy path.
                    if (verificationHosts.isNotEmpty()) put(JSONObject().apply {
                        put("type", "field")
                        put("inboundTag", dnsIngressTags)
                        put("network", "tcp")
                        put("port", "443")
                        put("domain", JSONArray(verificationHosts.map { "full:$it" }))
                        putProxyTarget(balancedRoutes)
                    })
                }
                // Android's "Private DNS" can point to a resolver that a bypass matches. It would then
                // see every website name together with the phone's own address, so lookups on this
                // port stay in the tunnel unless a rule is about the port itself.
                fun keepLookupsInTunnel(match: JSONObject) = put(match.apply {
                    put("type", "field")
                    put("inboundTag", dnsIngressTags)
                    put("port", "$DNS_OVER_TLS_PORT")
                    putProxyTarget(balancedRoutes)
                })
                customRules.forEach { rule ->
                    rule.publicPartWithoutPort()?.let { keepLookupsInTunnel(it.matchFields()) }
                    put(rule.matchFields().apply {
                        put("type", "field")
                        put("inboundTag", dnsIngressTags)
                        when (rule.action) {
                            RoutingAction.Direct -> put("outboundTag", "bypass")
                            RoutingAction.Block -> put("outboundTag", "block")
                            RoutingAction.Proxy -> putProxyTarget(balancedRoutes)
                        }
                    })
                }
                if (routingPolicy.hasDomainBypass) {
                    fun bypassed() = JSONArray().apply {
                        if (routingPolicy.bypassIranianDomains) put("domain:ir")
                        routingPolicy.bypassDomains.forEach { put("domain:$it") }
                    }
                    keepLookupsInTunnel(JSONObject().put("domain", bypassed()))
                    put(JSONObject().apply {
                        put("type", "field")
                        put("inboundTag", dnsIngressTags)
                        put("domain", bypassed())
                        put("outboundTag", "bypass")
                    })
                }
                // Codespaces XHTTP is a TCP-oriented path. Force browser QUIC
                // to fall back to the same TCP transport used by the server.
                put(JSONObject().apply {
                    put("type", "field")
                    put("network", "udp")
                    put("port", "443")
                    put("outboundTag", "block")
                })
                put(JSONObject().apply {
                    put("type", "field")
                    put("inboundTag", JSONArray().put(localInboundTag).apply {
                        if (localProxyPort != null) put(LOCAL_PROXY_TAG)
                    })
                    putProxyTarget(balancedRoutes)
                })
                if (engine == ActiveVpnEngine.XrayNative) {
                    put(JSONObject().apply {
                        put("type", "field")
                        put("inboundTag", JSONArray().put("tun-in"))
                        putProxyTarget(balancedRoutes)
                    })
                }
            })
        })

        return root.toString(2)
    }

    internal fun standbyRoutes(selected: G2RayProfile, candidates: List<G2RayProfile>): List<G2RayProfile> =
        compatibleRouteProfiles(selected, candidates.filter {
            !it.allowInsecure && VlessUriParser.isUsablePublicIpv4(it.address)
        })

    private fun compatibleRouteProfiles(
        selected: G2RayProfile,
        fallbacks: List<G2RayProfile>
    ): List<G2RayProfile> {
        val result = ArrayList<G2RayProfile>(MAX_LIVE_PROXY_OUTBOUNDS)
        val seenEndpoints = HashSet<String>()
        (sequenceOf(selected) + fallbacks.asSequence()).forEach { candidate ->
            if (result.size >= MAX_LIVE_PROXY_OUTBOUNDS) return@forEach
            if (!sameTransportTemplate(selected, candidate)) return@forEach
            val endpoint = "${candidate.address.lowercase()}:${candidate.port}"
            if (seenEndpoints.add(endpoint)) result += candidate
        }
        return result.ifEmpty { listOf(selected) }
    }

    private fun sameTransportTemplate(first: G2RayProfile, second: G2RayProfile): Boolean {
        return first.uuid.equals(second.uuid, ignoreCase = true) &&
            first.port == second.port &&
            first.security.equals(second.security, ignoreCase = true) &&
            first.sni.equals(second.sni, ignoreCase = true) &&
            first.hostHeader.equals(second.hostHeader, ignoreCase = true) &&
            first.transport == second.transport &&
            first.path == second.path &&
            first.mode.equals(second.mode, ignoreCase = true) &&
            first.alpn.map(String::lowercase) == second.alpn.map(String::lowercase) &&
            first.fingerprint.equals(second.fingerprint, ignoreCase = true) &&
            first.finalMaskJson == second.finalMaskJson &&
            first.cipherSuites == second.cipherSuites &&
            first.xhttpExtraJson == second.xhttpExtraJson
    }

    private fun JSONObject.putProxyTarget(balancedRoutes: Boolean) {
        if (balancedRoutes) {
            put("balancerTag", PROXY_BALANCER_TAG)
        } else {
            put("outboundTag", "proxy")
        }
    }

    private fun buildClientPolicy(): JSONObject {
        return JSONObject().apply {
            put("levels", JSONObject().apply {
                put("0", JSONObject().apply {
                    // ARM64 defaults to a 4 KiB per-request pipe. Use Xray's
                    // desktop default to avoid needless backpressure on
                    // high-latency links. Keep idle sessions aligned with the
                    // server so background-app reuse does not hit Xray's
                    // five-minute client default first.
                    put("bufferSize", CLIENT_BUFFER_SIZE_KIB)
                    put("connIdle", 900)
                    // After a local write FIN, allow the origin to finish processing
                    // the request. Xray's one-second default can truncate the reply.
                    put("downlinkOnly", 10)
                    // Once a reply has ended, tell the app at once. Xray's default
                    // hides the website's close for another second.
                    put("uplinkOnly", 0)
                })
            })
        }
    }

    internal fun tunDnsServers(fastDns: Boolean): List<String> =
        if (fastDns) listOf(LOCAL_DNS) else listOf("1.1.1.1", "8.8.8.8")

    private fun buildProxyDnsObject(fakeDnsEnabled: Boolean = false): JSONObject {
        return JSONObject().apply {
            put("servers", JSONArray().apply {
                if (fakeDnsEnabled) {
                    put("fakedns")
                }
                listOf(
                    "https://1.1.1.1/dns-query",
                    "https://8.8.8.8/dns-query"
                ).forEach { address ->
                    put(JSONObject().apply {
                        put("address", address)
                        put("queryStrategy", "UseIPv4")
                    })
                }
            })
            put("queryStrategy", "UseIPv4")
            // Query FakeDNS first, without competing DoH requests for the same name.
            // Xray skips FakeDNS for real-address lookups (including bypass).
            put("enableParallelQuery", !fakeDnsEnabled)
            // Keep an expired answer briefly while Xray refreshes it in the
            // background. This prevents a short DoH outage from hanging every
            // browser lookup, while bounding stale data to ten minutes.
            put("serveStale", true)
            put("serveExpiredTTL", 600)
            put("tag", DNS_INBOUND_TAG)
        }
    }

    private fun buildTunInbound(fakeDnsEnabled: Boolean, ipv4Only: Boolean, domainBypassEnabled: Boolean = false): JSONObject {
        return JSONObject().apply {
            put("tag", "tun-in")
            put("port", 0)
            put("protocol", "tun")
            put("settings", JSONObject().apply {
                put("name", "g2ray0")
                put("MTU", VPN_TUN_MTU)
                put("gateway", JSONArray().apply {
                    put("198.18.0.1/15")
                    if (!ipv4Only) {
                        put("fc00::1/64")
                    }
                })
                put("dns", JSONArray(tunDnsServers(fakeDnsEnabled)))
            })
            put("sniffing", buildSniffing(fakeDnsEnabled, domainBypassEnabled))
        }
    }

    private fun buildSocksInbound(
        port: Int,
        tag: String,
        udp: Boolean,
        sniffTraffic: Boolean = false,
        fakeDnsEnabled: Boolean = false,
        domainBypassEnabled: Boolean = false
    ): JSONObject {
        return JSONObject().apply {
            put("tag", tag)
            put("port", port)
            put("listen", "127.0.0.1")
            put("protocol", "socks")
            put("settings", JSONObject().apply {
                put("udp", udp)
            })
            if (sniffTraffic) {
                put("sniffing", buildSniffing(fakeDnsEnabled, domainBypassEnabled))
            }
        }
    }

    private fun buildSniffing(fakeDnsEnabled: Boolean, domainBypassEnabled: Boolean = false): JSONObject {
        return JSONObject().apply {
            put("enabled", fakeDnsEnabled || domainBypassEnabled)
            put("destOverride", JSONArray().apply {
                if (fakeDnsEnabled) {
                    put("fakedns")
                }
                if (domainBypassEnabled) { put("http"); put("tls") }
            })
            // Fake-IP metadata is recovered without reading application content.
            // The pinned core still replaces FakeDNS destinations in route-only mode.
            put("routeOnly", true)
            put("metadataOnly", !domainBypassEnabled)
        }
    }

    private fun buildVlessOutbound(
        profile: G2RayProfile,
        dpiCompatibilityEnabled: Boolean = false
    ): JSONObject {
        return JSONObject().apply {
            put("protocol", "vless")
            put("settings", JSONObject().apply {
                put("vnext", JSONArray().put(JSONObject().apply {
                    put("address", profile.address)
                    put("port", profile.port)
                    put("users", JSONArray().put(JSONObject().apply {
                        put("id", profile.uuid)
                        put("encryption", "none")
                    }))
                }))
            })

            val streamSettings = JSONObject().apply {
                put("network", if (profile.transport == Transport.XHTTP) "xhttp" else "ws")
                put("security", "tls")
                // Preserve the mobile-to-edge NAT mapping across short carrier
                // idle windows. tcpUserTimeout still bounds a
                // genuinely black-holed path; this is not a bandwidth boost.
                put("sockopt", JSONObject().apply {
                    put("tcpKeepAliveIdle", OUTER_TCP_KEEPALIVE_IDLE_SECONDS)
                    put("tcpKeepAliveInterval", OUTER_TCP_KEEPALIVE_INTERVAL_SECONDS)
                    put("tcpUserTimeout", 30_000)
                })

                val tlsSettings = JSONObject().apply {
                    put("serverName", profile.sni)
                    put("allowInsecure", false)
                    val fingerprint = if (dpiCompatibilityEnabled) {
                        "unsafe"
                    } else {
                        profile.fingerprint?.takeIf { it.isNotEmpty() } ?: "chrome"
                    }
                    put("fingerprint", fingerprint)
                    profile.cipherSuites
                        ?.takeIf { it.isNotBlank() && fingerprint == "unsafe" }
                        ?.let { put("cipherSuites", it) }
                    val alpnValues = if (profile.transport == Transport.XHTTP) {
                        listOf("h2")
                    } else {
                        profile.alpn
                    }
                    if (alpnValues.isNotEmpty()) {
                        put("alpn", JSONArray().apply {
                            alpnValues.forEach { put(it) }
                        })
                    }
                }
                put("tlsSettings", tlsSettings)

                val finalMask = profile.finalMaskJson
                    ?.takeIf { it.isNotBlank() }
                    ?: DPI_COMPATIBILITY_FINAL_MASK.takeIf { dpiCompatibilityEnabled }
                finalMask?.let { put("finalmask", JSONObject(it)) }

                if (profile.transport == Transport.XHTTP) {
                    put("xhttpSettings", JSONObject().apply {
                        put("host", profile.hostHeader)
                        put("path", profile.path)
                        put("mode", profile.mode?.takeIf { it.isNotBlank() } ?: "packet-up")
                        (profile.xhttpExtraJson ?: CODESPACE_XHTTP_EXTRA.takeIf { usesCodespaceTuning(profile) })
                            ?.let { put("extra", JSONObject(it)) }
                    })
                } else if (profile.transport == Transport.WS) {
                    put("wsSettings", JSONObject().apply {
                        put("path", profile.path)
                        put("headers", JSONObject().apply {
                            put("Host", profile.hostHeader)
                        })
                    })
                }
            }
            put("streamSettings", streamSettings)
        }
    }
}
