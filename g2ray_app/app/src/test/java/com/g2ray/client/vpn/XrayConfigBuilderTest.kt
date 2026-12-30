package com.g2ray.client.vpn

import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.ActiveVpnEngine
import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.model.Transport
import com.g2ray.client.parser.VlessUriParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class XrayConfigBuilderTest {
    @Test
    fun pairedStandbyIsNeverSelectedByOrdinaryBalancingOrHealthProbes() {
        val primary = testXhttpProfile().copy(address = "203.0.113.1")
        val standby = primary.copy(address = "203.0.113.2", sni = "standby.example.com")
        for (engine in ActiveVpnEngine.entries) for (balanced in listOf(false, true)) {
            val config = JSONObject(XrayConfigBuilder.buildVpnConfig(
                primary, engine = engine, standbyProfile = standby,
                fallbackProfiles = if (balanced) listOf(primary.copy(address = "203.0.113.3")) else emptyList(),
                routingPolicy = RoutingPolicy(false, listOf("cloudflare.com"))
            ))
            val outbounds = config.getJSONArray("outbounds")
            val system = config.getJSONObject("policy").getJSONObject("system")
            assertTrue(config.has("stats") && system.getBoolean("statsOutboundUplink"))
            assertTrue(system.getBoolean("statsOutboundDownlink"))
            val single = JSONObject(XrayConfigBuilder.buildVpnConfig(primary, engine = engine))
            assertTrue("answers are counted without a standby too", single.has("stats") &&
                single.getJSONObject("policy").getJSONObject("system").getBoolean("statsOutboundDownlink"))
            assertFalse(single.getJSONObject("policy").getJSONObject("system").has("statsOutboundUplink"))
            val peer = outbounds.getJSONObject(if (balanced) 2 else 1)
            assertEquals("g2ray-standby", peer.getString("tag"))
            assertFalse(peer.getJSONObject("mux").getBoolean("enabled"))
            assertEquals("proxy-0", outbounds.getJSONObject(0).getString("tag"))
            val routing = config.getJSONObject("routing")
            val balancer = routing.getJSONArray("balancers").getJSONObject(0)
            assertEquals("proxy-balancer", balancer.getString("tag"))
            assertEquals("""["proxy-"]""", balancer.getJSONArray("selector").toString())
            assertEquals(if (balanced) "leastPing" else "random", balancer.getJSONObject("strategy").getString("type"))
            assertEquals(balanced, balancer.has("fallbackTag"))
            assertEquals(balanced, config.has("observatory"))
            if (balanced) assertEquals("""["proxy-"]""", config.getJSONObject("observatory")
                .getJSONArray("subjectSelector").toString())
            val rules = routing.getJSONArray("rules")
            assertEquals("dns-out", rules.getJSONObject(0).getString("outboundTag"))
            assertEquals("bypass", rules.getJSONObject(4).getString("outboundTag"))
            assertEquals("block", rules.getJSONObject(5).getString("outboundTag"))
            for (i in listOf(1, 2, 3) + (6 until rules.length())) {
                assertEquals("proxy-balancer", rules.getJSONObject(i).getString("balancerTag"))
            }
        }
    }

    @Test
    fun theLocalProxyIsAbsentByDefaultAndFollowsTheRulesOfTheVpn() {
        val profile = testXhttpProfile()
        for (engine in ActiveVpnEngine.entries) for (fakeDns in listOf(false, true)) {
            fun build(port: Int?) = JSONObject(XrayConfigBuilder.buildVpnConfig(profile, engine = engine,
                healthSocksPort = 10808, fakeDnsEnabled = fakeDns, localProxyPort = port,
                routingPolicy = RoutingPolicy(true, listOf("example.net"))))
            val plain = build(null)
            assertFalse(plain.toString().contains("local-proxy"))
            val config = build(27431)
            val inbounds = config.getJSONArray("inbounds")
            assertEquals(plain.getJSONArray("inbounds").length() + 1, inbounds.length())
            val proxy = inbounds.getJSONObject(inbounds.length() - 1)
            assertEquals("local-proxy", proxy.getString("tag"))
            assertEquals("socks", proxy.getString("protocol"))
            assertEquals("127.0.0.1", proxy.getString("listen"))
            assertEquals(27431, proxy.getInt("port"))
            assertTrue(proxy.getJSONObject("settings").getBoolean("udp"))
            val sniffed = proxy.getJSONObject("sniffing").getJSONArray("destOverride").toString()
            assertEquals("made-up addresses must be turned back into names", fakeDns, sniffed.contains("fakedns"))
            // Wherever the rules name the VPN's own entrance they name this one too, so DNS and
            // bypass rules cannot differ. Without it the configuration is exactly the old one.
            val rules = config.getJSONObject("routing").getJSONArray("rules")
            val old = plain.getJSONObject("routing").getJSONArray("rules")
            assertEquals(old.length(), rules.length())
            val local = if (engine == ActiveVpnEngine.XrayNative) "health-socks" else "tun-socks"
            var named = 0
            for (i in 0 until rules.length()) {
                val tags = rules.getJSONObject(i).optJSONArray("inboundTag")?.let { list -> List(list.length()) { list.getString(it) } }
                val before = old.getJSONObject(i).optJSONArray("inboundTag")?.let { list -> List(list.length()) { list.getString(it) } }
                assertEquals(before, tags?.minus("local-proxy"))
                if (tags != null && local in tags) { assertTrue("local-proxy" in tags); named++ }
            }
            assertTrue(named > 0)
        }
    }

    @Test
    fun standbyAlternativesAreBoundedNumericAndUseOnlyTheSameVerifiedTransport() {
        val primary = testXhttpProfile()
        val backup = primary.copy(sni = "other.example.com", address = "8.8.8.8")
        val first = backup.copy(address = "1.1.1.1")
        val second = backup.copy(address = "8.8.4.4")
        val candidates = listOf(
            primary, backup, first.copy(address = "192.168.1.1"), first.copy(address = "host.example.com"),
            first.copy(allowInsecure = true), first.copy(uuid = "different"), first.copy(hostHeader = primary.sni + ".invalid"),
            first.copy(path = "/other"), first, first, second, first.copy(address = "1.0.0.1")
        )
        assertEquals(listOf(backup, first, second), XrayConfigBuilder.standbyRoutes(backup, candidates))
        for (engine in ActiveVpnEngine.entries) {
            val root = JSONObject(XrayConfigBuilder.buildVpnConfig(
                primary, engine = engine, standbyProfile = backup, standbyAlternatives = candidates
            ))
            val outbounds = root.getJSONArray("outbounds")
            assertEquals(
                listOf("proxy-0", "g2ray-standby", "g2ray-alt-1", "g2ray-alt-2", "block", "dns-out"),
                (0 until outbounds.length()).map { outbounds.getJSONObject(it).getString("tag") }
            )
            assertFalse(root.has("observatory"))
            assertEquals("""["proxy-"]""", root.getJSONObject("routing").getJSONArray("balancers")
                .getJSONObject(0).getJSONArray("selector").toString())
            val unpaired = XrayConfigBuilder.buildVpnConfig(primary, engine = engine, standbyAlternatives = candidates)
            assertFalse(unpaired.contains("g2ray-alt-"))
        }
    }

    @Test
    fun activeStandbyEdgeCanOnlyBeChosenFromTheStillSavedPeerProfiles() {
        val primary = testXhttpProfile()
        val backup = primary.copy(address = "8.8.8.8")
        val edge = backup.copy(address = "1.1.1.1", rawUri = "alternate")
        val pair = LoadedStandbyPair("p", primary, CodespaceStandby("b", "backup", "B", backup), listOf(edge))
        val stored = StoredG2RayProfile("id", "b", "alternate", edge.rawUri, edge.transport, edge.address, edge.port,
            edge.sni.orEmpty(), edge.hostHeader.orEmpty(), edge.path, false, 0L, 0L)
        assertTrue(pair.hasAlternatives)
        assertTrue(pair.selectEdge(1, listOf(stored)))
        assertEquals(1, pair.standbyEdge)
        assertEquals(false, pair.direction("b", backup, "p", primary))
        assertEquals(1, pair.standbyEdge)
        assertFalse(pair.selectEdge(1, listOf(stored.copy(accountId = "p"))))
        assertEquals(0, pair.standbyEdge)
        assertFalse(pair.selectEdge(1, emptyList()))
        assertFalse(pair.selectEdge(null, listOf(stored)))
        assertFalse(pair.selectEdge(2, listOf(stored)))
        assertTrue(pair.selectEdge(0, emptyList()))
    }

    @Test
    fun loadedRoutePairRequiresBothOriginalAccountsAndExactProfilesInEitherDirection() {
        val primary = testXhttpProfile()
        val backup = primary.copy(address = "203.0.113.2", sni = "backup.example.com")
        val pair = LoadedStandbyPair("p", primary, CodespaceStandby("b", "backup", "B", backup))
        assertEquals(true, pair.direction("p", primary, "b", backup))
        assertEquals(false, pair.direction("b", backup, "p", primary))
        assertEquals(null, pair.direction("q", primary, "b", backup))
        assertEquals(null, pair.direction("p", primary, "c", backup))
        assertEquals(null, pair.direction("p", primary, "b", backup.copy(path = "/new")))
        assertEquals(null, pair.direction("b", backup, "p", primary.copy(uuid = "changed")))
    }

    @Test
    fun overlappingDomainBypassesNeverCertifyADirectHealthReply() {
        val selected = testXhttpProfile().copy(address = "203.0.113.1")
        for (engine in ActiveVpnEngine.entries) for (balanced in listOf(false, true)) {
            val root = JSONObject(XrayConfigBuilder.buildVpnConfig(
                selected, engine = engine,
                fallbackProfiles = if (balanced) listOf(selected.copy(address = "203.0.113.2")) else emptyList(),
                routingPolicy = RoutingPolicy(false, listOf("cloudflare.com", "www.gstatic.com", "notapple.com"))
            ))
            val rules = root.getJSONObject("routing").getJSONArray("rules")
            val health = rules.getJSONObject(2)
            assertEquals("tcp", health.getString("network"))
            assertEquals("443", health.getString("port"))
            assertEquals("""["full:cp.cloudflare.com","full:www.gstatic.com"]""", health.getJSONArray("domain").toString())
            assertTrue(health.getJSONArray("inboundTag").toString().contains(
                if (engine == ActiveVpnEngine.Hev) "tun-socks" else "tun-in"
            ))
            assertTrue(if (balanced) health.has("balancerTag") else health.getString("outboundTag") == "proxy")
            assertEquals("853", rules.getJSONObject(3).getString("port"))
            assertEquals("bypass", rules.getJSONObject(4).getString("outboundTag"))
        }
    }

    /** With such a resolver in Android's "Private DNS", every website name would leave outside the tunnel. */
    @Test
    fun encryptedLookupsNeverFollowABypass() {
        val rules = listOf(
            RoutingRule(RoutingAction.Block, domains = listOf("domain:blocked.ir")),
            RoutingRule(RoutingAction.Direct, domains = listOf("geosite:category-ir")),
            RoutingRule(RoutingAction.Direct, ip = listOf("geoip:ir"), port = "80,443"),
            RoutingRule(RoutingAction.Direct, domains = listOf("domain:my-dns.ir"), port = "853"))
        for (engine in ActiveVpnEngine.entries) for (balanced in listOf(false, true)) {
            val profile = testXhttpProfile().copy(address = "203.0.113.1")
            val built = JSONObject(XrayConfigBuilder.buildVpnConfig(profile, engine = engine, fakeDnsEnabled = true,
                fallbackProfiles = if (balanced) listOf(profile.copy(address = "203.0.113.2")) else emptyList(),
                routingPolicy = RoutingPolicy(true, listOf("example.com"), emptySet(), true, rules))).getJSONObject("routing").getJSONArray("rules")
            val all = (0 until built.length()).map(built::getJSONObject)
            fun JSONObject.throughTunnel() = if (balanced) has("balancerTag") else optString("outboundTag") == "proxy"
            fun lookups(domain: String) = all.first { it.optString("port") == "853" && domain in it.optJSONArray("domain")?.toString().orEmpty() }
            val direct = all.filter { it.optString("outboundTag") == "bypass" }
            assertEquals(4, direct.size)
            for (open in direct.filterNot { it.has("port") }) {
                val guard = all[all.indexOf(open) - 1]
                assertEquals("853", guard.getString("port"))
                assertTrue(guard.throughTunnel())
                assertEquals(open.getJSONArray("domain").toString(), guard.getJSONArray("domain").toString())
                assertEquals(open.getJSONArray("inboundTag").toString(), guard.getJSONArray("inboundTag").toString())
            }
            assertTrue(lookups("domain:ir").throughTunnel())
            // What the user wrote about this port itself stays as it is, and so does the order of the rules.
            assertEquals("bypass", lookups("my-dns.ir").getString("outboundTag"))
            assertTrue(all.indexOfFirst { "blocked.ir" in it.toString() } < all.indexOf(lookups("geosite:category-ir")))
        }
    }

    @Test
    fun explicitDomainBypassIsScopedAndKeepsDnsProxiedAcrossEngines() {
        for (engine in ActiveVpnEngine.entries) for (fakeDns in listOf(false, true)) for (balanced in listOf(false, true)) {
            val profile = testXhttpProfile().copy(address = "203.0.113.1")
            val root = JSONObject(XrayConfigBuilder.buildVpnConfig(profile, engine = engine, fakeDnsEnabled = fakeDns,
                fallbackProfiles = if (balanced) listOf(profile.copy(address = "203.0.113.2")) else emptyList(),
                routingPolicy = RoutingPolicy(true, listOf("example.ir"))))
            val rules = root.getJSONObject("routing").getJSONArray("rules")
            assertEquals("dns-out", rules.getJSONObject(0).getString("outboundTag"))
            assertFalse(rules.getJSONObject(1).optString("outboundTag") == "bypass")
            if (fakeDns) {
                val local = rules.getJSONObject(2)
                assertEquals("block", local.getString("outboundTag"))
                val addresses = local.getJSONArray("ip")
                assertEquals(1, addresses.length())
                assertEquals("198.18.0.2/32", addresses.getString(0))
                assertEquals(rules.getJSONObject(0).getJSONArray("inboundTag").toString(),
                    local.getJSONArray("inboundTag").toString())
            }
            val bypassIndex = if (fakeDns) 4 else 3
            val bypass = rules.getJSONObject(bypassIndex)
            assertEquals("bypass", bypass.getString("outboundTag"))
            assertEquals(listOf("domain:ir", "domain:example.ir"), (0 until bypass.getJSONArray("domain").length()).map { bypass.getJSONArray("domain").getString(it) })
            assertTrue(bypass.has("inboundTag"))
            assertEquals("block", rules.getJSONObject(bypassIndex + 1).getString("outboundTag"))
            val inbounds = root.getJSONArray("inbounds")
            for (i in 0 until inbounds.length()) {
                val inbound = inbounds.getJSONObject(i)
                if (inbound.getString("tag") == "health-socks") continue
                val sniffing = inbound.getJSONObject("sniffing")
                assertTrue(sniffing.getBoolean("enabled"))
                assertTrue(sniffing.getBoolean("routeOnly"))
                assertFalse(sniffing.getBoolean("metadataOnly"))
                assertTrue(sniffing.getJSONArray("destOverride").toString().contains("tls"))
            }
            System.getProperty("g2ray.configFixtureDir")?.let { directory ->
                java.io.File(directory, "bypass-$engine-fake$fakeDns-balanced$balanced.json").apply {
                    parentFile?.mkdirs(); writeText(root.toString(2))
                }
            }
        }
    }

    @Test
    fun vpnIngressAndDnsHaveNoDirectOutboundAcrossEngineAndRoutingModes() {
        val selected = testXhttpProfile().copy(address = "203.0.113.1")
        for (transport in Transport.entries) for (engine in ActiveVpnEngine.entries) for (fakeDns in listOf(false, true))
            for (ipv4Only in listOf(false, true)) for (balanced in listOf(false, true)) {
                val profile = selected.copy(transport = transport,
                    mode = if (transport == Transport.XHTTP) "packet-up" else null,
                    alpn = if (transport == Transport.XHTTP) listOf("h2") else listOf("http/1.1"))
                val root = JSONObject(XrayConfigBuilder.buildVpnConfig(profile, engine = engine,
                    fakeDnsEnabled = fakeDns, ipv4Only = ipv4Only,
                    fallbackProfiles = if (balanced) listOf(profile.copy(address = "203.0.113.2")) else emptyList()))
                val outbounds = root.getJSONArray("outbounds")
                for (i in 0 until outbounds.length()) {
                    assertTrue(outbounds.getJSONObject(i).getString("protocol") in setOf("vless", "dns", "blackhole"))
                }
                val rules = root.getJSONObject("routing").getJSONArray("rules")
                for (i in 0 until rules.length()) assertFalse(rules.getJSONObject(i).optString("outboundTag") == "direct")
                assertEquals("https://1.1.1.1/dns-query", root.getJSONObject("dns").getJSONArray("servers")
                    .getJSONObject(if (fakeDns) 1 else 0).getString("address"))
                assertEquals("proxy", outbounds.getJSONObject(0).getString("tag").substringBefore('-'))
                // Optional handoff to the real pinned-core config validator;
                // never exports user configuration or performs network IO.
                System.getProperty("g2ray.configFixtureDir")?.let { directory ->
                    val file = java.io.File(directory,
                        "$transport-$engine-fake$fakeDns-v4$ipv4Only-balanced$balanced.json")
                    file.parentFile?.mkdirs()
                    file.writeText(root.toString(2))
                }
            }
    }


    @Test
    fun buildConfigs_wsEarlyData_preservesSupportedPathSyntaxAcrossEngines() {
        val path = "/ws?ed=2560&token=a%2Bb"
        val profile = testXhttpProfile().copy(
            transport = Transport.WS, path = path, mode = null, alpn = listOf("http/1.1")
        )
        val configs = listOf(
            XrayConfigBuilder.buildConfig(profile),
            XrayConfigBuilder.buildDelayTestConfig(profile, socksPort = 19090),
            XrayConfigBuilder.buildVpnConfig(profile, engine = ActiveVpnEngine.Hev),
            XrayConfigBuilder.buildVpnConfig(profile, engine = ActiveVpnEngine.XrayNative)
        )
        configs.forEach { config ->
            val stream = JSONObject(config).getJSONArray("outbounds")
                .getJSONObject(0).getJSONObject("streamSettings")
            val ws = stream.getJSONObject("wsSettings")
            assertEquals(path, ws.getString("path"))
            assertEquals(profile.hostHeader, ws.getJSONObject("headers").getString("Host"))
            assertEquals(profile.sni, stream.getJSONObject("tlsSettings").getString("serverName"))
            assertFalse(stream.getJSONObject("tlsSettings").getBoolean("allowInsecure"))
            assertFalse(ws.has("maxEarlyData"))
            assertFalse(ws.has("earlyDataHeaderName"))
        }
    }

    @Test
    fun buildConfig_xhttpProfile_correctConfig() {
        val profile = G2RayProfile(
            rawUri = "vless://00000000-0000-0000-0000-000000000000@example.com:443?encryption=none&security=tls&sni=example.com&type=xhttp&host=example.com&path=%2F&mode=packet-up&alpn=h2#test",
            uuid = "00000000-0000-0000-0000-000000000000",
            address = "example.com",
            port = 443,
            security = "tls",
            sni = "example.com",
            transport = Transport.XHTTP,
            hostHeader = "example.com",
            alpn = listOf("h2"),
            path = "/",
            fingerprint = "chrome",
            mode = "packet-up",
            allowInsecure = false,
            name = "test"
        )

        val jsonString = XrayConfigBuilder.buildConfig(profile, socksPort = 19090)
        val root = JSONObject(jsonString)

        val policy = root.getJSONObject("policy").getJSONObject("levels").getJSONObject("0")
        assertEquals(512, policy.getInt("bufferSize"))
        assertEquals(900, policy.getInt("connIdle"))
        assertEquals(10, policy.getInt("downlinkOnly"))
        assertEquals(0, policy.getInt("uplinkOnly"))
        assertFalse(policy.has("handshake"))

        val outbounds = root.getJSONArray("outbounds")
        val inbounds = root.getJSONArray("inbounds")
        assertEquals(19090, inbounds.getJSONObject(0).getInt("port"))
        assertEquals("proxy", outbounds.getJSONObject(0).getString("tag"))
        val streamSettings = outbounds.getJSONObject(0).getJSONObject("streamSettings")

        assertEquals("xhttp", streamSettings.getString("network"))
        assertEquals("tls", streamSettings.getString("security"))

        val tlsSettings = streamSettings.getJSONObject("tlsSettings")
        assertEquals("example.com", tlsSettings.getString("serverName"))
        assertFalse(tlsSettings.getBoolean("allowInsecure"))
        assertEquals("h2", tlsSettings.getJSONArray("alpn").getString(0))

        val xhttpSettings = streamSettings.getJSONObject("xhttpSettings")
        assertFalse(streamSettings.has("wsSettings"))
        assertFalse(xhttpSettings.has("heartbeatPeriod"))
        assertEquals("packet-up", xhttpSettings.getString("mode"))
        assertEquals("example.com", xhttpSettings.getString("host"))
        assertEquals("/", xhttpSettings.getString("path"))

        val users = outbounds.getJSONObject(0).getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getJSONArray("users")
        assertEquals("00000000-0000-0000-0000-000000000000", users.getJSONObject(0).getString("id"))
        val dns = root.getJSONObject("dns")
        assertEquals("UseIPv4", dns.getString("queryStrategy"))
        assertEquals("https://1.1.1.1/dns-query", dns.getJSONArray("servers").getJSONObject(0).getString("address"))
        assertTrue(dns.getBoolean("enableParallelQuery"))
        assertTrue(dns.getBoolean("serveStale"))
        assertEquals(600, dns.getInt("serveExpiredTTL"))
    }

    @Test
    fun buildConfig_xhttpProfile_preservesConfiguredMode() {
        val profile = G2RayProfile(
            rawUri = "vless://00000000-0000-0000-0000-000000000000@example.com:443?encryption=none&security=tls&sni=example.com&type=xhttp&host=example.com&path=%2F&mode=stream-up&alpn=h2#test",
            uuid = "00000000-0000-0000-0000-000000000000",
            address = "example.com",
            port = 443,
            security = "tls",
            sni = "example.com",
            transport = Transport.XHTTP,
            hostHeader = "example.com",
            alpn = listOf("h2"),
            path = "/",
            fingerprint = "chrome",
            mode = "stream-up",
            allowInsecure = false,
            name = "test"
        )

        val jsonString = XrayConfigBuilder.buildConfig(profile, socksPort = 19090)
        val root = JSONObject(jsonString)
        val xhttpSettings = root.getJSONArray("outbounds")
            .getJSONObject(0)
            .getJSONObject("streamSettings")
            .getJSONObject("xhttpSettings")

        assertEquals("stream-up", xhttpSettings.getString("mode"))
    }

    @Test
    fun buildConfig_wsProfile_correctConfig() {
        val profile = G2RayProfile(
            rawUri = "vless://00000000-0000-0000-0000-000000000000@example.com:443?encryption=none&security=tls&sni=example.com&type=ws&host=example.com&path=%2F#test",
            uuid = "00000000-0000-0000-0000-000000000000",
            address = "example.com",
            port = 443,
            security = "tls",
            sni = "example.com",
            transport = Transport.WS,
            hostHeader = "example.com",
            alpn = emptyList(),
            path = "/",
            fingerprint = null,
            mode = null,
            allowInsecure = false,
            name = "test"
        )

        val jsonString = XrayConfigBuilder.buildConfig(profile)
        val root = JSONObject(jsonString)

        val outbounds = root.getJSONArray("outbounds")
        val streamSettings = outbounds.getJSONObject(0).getJSONObject("streamSettings")

        assertEquals("ws", streamSettings.getString("network"))

        val wsSettings = streamSettings.getJSONObject("wsSettings")
        assertFalse(wsSettings.has("heartbeatPeriod"))
        assertEquals("/", wsSettings.getString("path"))
        assertEquals("example.com", wsSettings.getJSONObject("headers").getString("Host"))

        val tlsSettings = streamSettings.getJSONObject("tlsSettings")
        assertEquals("chrome", tlsSettings.getString("fingerprint"))
        assertFalse(tlsSettings.getBoolean("allowInsecure"))
    }

    @Test
    fun buildDelayTestConfig_wsProfile_preservesForcedAlpn() {
        val profile = G2RayProfile(
            rawUri = "vless://00000000-0000-0000-0000-000000000000@example.com:443?encryption=none&security=tls&sni=example.com&type=ws&host=example.com&path=%2Fws&alpn=http%2F1.1#test",
            uuid = "00000000-0000-0000-0000-000000000000",
            address = "example.com",
            port = 443,
            security = "tls",
            sni = "example.com",
            transport = Transport.WS,
            hostHeader = "example.com",
            alpn = listOf("http/1.1"),
            path = "/ws",
            fingerprint = "chrome",
            mode = null,
            allowInsecure = false,
            name = "test"
        )

        val jsonString = XrayConfigBuilder.buildDelayTestConfig(profile, socksPort = 19090)
        val root = JSONObject(jsonString)
        val streamSettings = root.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        val tlsSettings = streamSettings.getJSONObject("tlsSettings")

        assertEquals("ws", streamSettings.getString("network"))
        assertEquals("http/1.1", tlsSettings.getJSONArray("alpn").getString(0))
        assertEquals("/ws", streamSettings.getJSONObject("wsSettings").getString("path"))
    }

    @Test
    fun answeredNameQuestionsAreForgottenSoonButIdleAppsAreNot() {
        val profile = VlessUriParser.parse(
            "vless://00000000-0000-0000-0000-000000000000@example.com:443?encryption=none&security=tls&sni=example.com" +
                "&type=xhttp&host=example.com&path=%2F&mode=packet-up&alpn=h2#test"
        ).getOrThrow()
        for (engine in ActiveVpnEngine.entries) for (fastDns in listOf(true, false)) {
            val root = JSONObject(XrayConfigBuilder.buildVpnConfig(profile, engine = engine, fakeDnsEnabled = fastDns))
            val outbounds = root.getJSONArray("outbounds")
            val dns = (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.getString("protocol") == "dns" }
            val levels = root.getJSONObject("policy").getJSONObject("levels")
            // Every question has a port of its own: 15 minutes for each filled the memory and
            // kept the port from calls. Shorter than two DoH servers need would lose answers.
            assertEquals(10, levels.getJSONObject(dns.getJSONObject("settings").getInt("userLevel").toString()).getInt("connIdle"))
            assertEquals(900, levels.getJSONObject("0").getInt("connIdle"))
            for (index in 0 until outbounds.length()) {
                val outbound = outbounds.getJSONObject(index)
                if (outbound.getString("protocol") != "dns") {
                    assertFalse(outbound.toString().contains("userLevel"))
                }
            }
        }
    }

    @Test
    fun buildVpnConfig_xhttpProfile_usesTunInboundAndVlessOutbound() {
        val profile = G2RayProfile(
            rawUri = "vless://00000000-0000-0000-0000-000000000000@example.com:443?encryption=none&security=tls&sni=example.com&type=xhttp&host=example.com&path=%2F&mode=packet-up&alpn=h2#test",
            uuid = "00000000-0000-0000-0000-000000000000",
            address = "example.com",
            port = 443,
            security = "tls",
            sni = "example.com",
            transport = Transport.XHTTP,
            hostHeader = "example.com",
            alpn = listOf("h2"),
            path = "/",
            fingerprint = "chrome",
            mode = "packet-up",
            allowInsecure = false,
            name = "test"
        )

        val jsonString = XrayConfigBuilder.buildVpnConfig(profile, healthSocksPort = 19090)
        val root = JSONObject(jsonString)

        val policy = root.getJSONObject("policy").getJSONObject("levels").getJSONObject("0")
        assertEquals(512, policy.getInt("bufferSize"))
        assertEquals(900, policy.getInt("connIdle"))
        assertEquals(10, policy.getInt("downlinkOnly"))
        assertEquals(0, policy.getInt("uplinkOnly"))
        assertFalse(policy.has("handshake"))

        val inbounds = root.getJSONArray("inbounds")
        assertEquals(2, inbounds.length())
        val tunInbound = inbounds.getJSONObject(0)
        assertEquals("tun-in", tunInbound.getString("tag"))
        assertEquals("tun", tunInbound.getString("protocol"))
        assertEquals(0, tunInbound.getInt("port"))

        val tunSettings = tunInbound.getJSONObject("settings")
        assertEquals("g2ray0", tunSettings.getString("name"))
        assertEquals(1500, tunSettings.getInt("MTU"))
        assertEquals("fc00::1/64", tunSettings.getJSONArray("gateway").getString(1))
        assertEquals(2, tunSettings.getJSONArray("dns").length())

        val dns = root.getJSONObject("dns")
        val dnsServers = dns.getJSONArray("servers")
        assertEquals(2, dnsServers.length())
        assertEquals("https://1.1.1.1/dns-query", dnsServers.getJSONObject(0).getString("address"))
        assertEquals("https://8.8.8.8/dns-query", dnsServers.getJSONObject(1).getString("address"))
        assertEquals("UseIPv4", dns.getString("queryStrategy"))
        assertTrue(dns.getBoolean("enableParallelQuery"))
        assertTrue(dns.getBoolean("serveStale"))
        assertEquals(600, dns.getInt("serveExpiredTTL"))
        assertEquals("dns-inbound", dns.getString("tag"))

        val routing = root.getJSONObject("routing")
        assertEquals("AsIs", routing.getString("domainStrategy"))
        val rules = routing.getJSONArray("rules")
        assertEquals("tun-in", rules.getJSONObject(0).getJSONArray("inboundTag").getString(0))
        assertEquals("health-socks", rules.getJSONObject(0).getJSONArray("inboundTag").getString(1))
        assertEquals("53", rules.getJSONObject(0).getString("port"))
        assertEquals("dns-out", rules.getJSONObject(0).getString("outboundTag"))
        assertEquals("dns-inbound", rules.getJSONObject(1).getJSONArray("inboundTag").getString(0))
        assertEquals("proxy", rules.getJSONObject(1).getString("outboundTag"))
        assertEquals("udp", rules.getJSONObject(2).getString("network"))
        assertEquals("443", rules.getJSONObject(2).getString("port"))
        assertEquals("block", rules.getJSONObject(2).getString("outboundTag"))
        assertEquals("health-socks", rules.getJSONObject(3).getJSONArray("inboundTag").getString(0))
        assertEquals("proxy", rules.getJSONObject(3).getString("outboundTag"))
        assertEquals("tun-in", rules.getJSONObject(4).getJSONArray("inboundTag").getString(0))
        assertEquals("proxy", rules.getJSONObject(4).getString("outboundTag"))

        val sniffingOverrides = tunInbound.getJSONObject("sniffing").getJSONArray("destOverride")
        assertEquals(0, sniffingOverrides.length())
        assertFalse(tunInbound.getJSONObject("sniffing").getBoolean("enabled"))

        val healthInbound = inbounds.getJSONObject(1)
        assertEquals("health-socks", healthInbound.getString("tag"))
        assertEquals("socks", healthInbound.getString("protocol"))
        assertEquals("127.0.0.1", healthInbound.getString("listen"))
        assertEquals(19090, healthInbound.getInt("port"))

        val outbounds = root.getJSONArray("outbounds")
        assertEquals("proxy", outbounds.getJSONObject(0).getString("tag"))
        assertEquals("vless", outbounds.getJSONObject(0).getString("protocol"))
        assertEquals(3, outbounds.length())
        assertEquals("block", outbounds.getJSONObject(1).getString("tag"))
        assertEquals("blackhole", outbounds.getJSONObject(1).getString("protocol"))
        assertEquals("dns-out", outbounds.getJSONObject(2).getString("tag"))
        assertEquals("dns", outbounds.getJSONObject(2).getString("protocol"))

        val socketSettings = outbounds.getJSONObject(0)
            .getJSONObject("streamSettings")
            .getJSONObject("sockopt")
        assertEquals(25, socketSettings.getInt("tcpKeepAliveIdle"))
        assertEquals(15, socketSettings.getInt("tcpKeepAliveInterval"))
        assertEquals(30_000, socketSettings.getInt("tcpUserTimeout"))
    }

    @Test
    fun buildVpnConfig_hevProfileUsesLoopbackSocksInsteadOfNativeTun() {
        val profile = G2RayProfile(
            rawUri = "vless://00000000-0000-0000-0000-000000000000@example.com:443?encryption=none&security=tls&sni=example.com&type=xhttp&host=example.com&path=%2F&mode=packet-up&alpn=h2#test",
            uuid = "00000000-0000-0000-0000-000000000000",
            address = "example.com",
            port = 443,
            security = "tls",
            sni = "example.com",
            transport = Transport.XHTTP,
            hostHeader = "example.com",
            alpn = listOf("h2"),
            path = "/",
            fingerprint = "chrome",
            mode = "packet-up",
            allowInsecure = false,
            name = "test"
        )

        val root = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = profile,
                healthSocksPort = 19090,
                engine = ActiveVpnEngine.Hev
            )
        )

        val inbounds = root.getJSONArray("inbounds")
        assertEquals(1, inbounds.length())
        val socks = inbounds.getJSONObject(0)
        assertEquals("tun-socks", socks.getString("tag"))
        assertEquals("socks", socks.getString("protocol"))
        assertEquals("127.0.0.1", socks.getString("listen"))
        assertEquals(19090, socks.getInt("port"))
        assertTrue(socks.getJSONObject("settings").getBoolean("udp"))
        val sniffingOverrides = socks.getJSONObject("sniffing").getJSONArray("destOverride")
        assertEquals(0, sniffingOverrides.length())
        assertFalse(socks.getJSONObject("sniffing").getBoolean("enabled"))

        val rules = root.getJSONObject("routing").getJSONArray("rules")
        assertEquals("tun-socks", rules.getJSONObject(0).getJSONArray("inboundTag").getString(0))
        assertEquals("53", rules.getJSONObject(0).getString("port"))
        assertEquals("dns-out", rules.getJSONObject(0).getString("outboundTag"))
        assertEquals("tun-socks", rules.getJSONObject(3).getJSONArray("inboundTag").getString(0))
        assertEquals("proxy", rules.getJSONObject(3).getString("outboundTag"))
    }

    @Test
    fun buildVpnConfig_fastDnsAddsBoundedPoolAndSniffingToBothEngines() {
        listOf(ActiveVpnEngine.XrayNative, ActiveVpnEngine.Hev).forEach { engine ->
            val root = JSONObject(
                XrayConfigBuilder.buildVpnConfig(
                    profile = testXhttpProfile(),
                    healthSocksPort = 19090,
                    engine = engine,
                    fakeDnsEnabled = true
                )
            )

            val fakeDns = root.getJSONObject("fakeDns")
            assertEquals("240.0.0.0/12", fakeDns.getString("ipPool"))
            assertEquals(65_535, fakeDns.getInt("poolSize"))
            assertFalse(root.has("fakedns"))
            assertEquals("fakedns", root.getJSONObject("dns").getJSONArray("servers").getString(0))
            assertFalse(root.getJSONObject("dns").getBoolean("enableParallelQuery"))

            val dataInbound = root.getJSONArray("inbounds").getJSONObject(0)
            if (engine == ActiveVpnEngine.XrayNative) {
                val servers = dataInbound.getJSONObject("settings").getJSONArray("dns")
                assertEquals(1, servers.length())
                assertEquals("198.18.0.2", servers.getString(0))
            }
            val overrides = dataInbound.getJSONObject("sniffing").getJSONArray("destOverride")
            assertEquals("fakedns", overrides.getString(0))
            assertEquals(1, overrides.length())
            assertTrue(dataInbound.getJSONObject("sniffing").getBoolean("routeOnly"))
            assertTrue(dataInbound.getJSONObject("sniffing").getBoolean("metadataOnly"))
        }
    }

    @Test
    fun buildVpnConfig_defaultDnsDoesNotCreateFakeAddresses() {
        val root = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = testXhttpProfile(),
                healthSocksPort = 19090,
                engine = ActiveVpnEngine.Hev
            )
        )

        assertFalse(root.has("fakeDns"))
        assertFalse(root.has("fakedns"))
        assertEquals(
            "https://1.1.1.1/dns-query",
            root.getJSONObject("dns").getJSONArray("servers").getJSONObject(0).getString("address")
        )
        val overrides = root.getJSONArray("inbounds")
            .getJSONObject(0)
            .getJSONObject("sniffing")
            .getJSONArray("destOverride")
        assertEquals(0, overrides.length())
    }

    @Test
    fun buildVpnConfig_ipv4OnlyRemovesNativeTunIpv6Gateway() {
        val root = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = testXhttpProfile(),
                healthSocksPort = 19090,
                engine = ActiveVpnEngine.XrayNative,
                ipv4Only = true
            )
        )

        val gateway = root.getJSONArray("inbounds")
            .getJSONObject(0)
            .getJSONObject("settings")
            .getJSONArray("gateway")
        assertEquals(1, gateway.length())
        assertEquals("198.18.0.1/15", gateway.getString(0))
    }

    @Test
    fun buildVpnConfig_placesNativeTunFdInRootEnvironmentOnlyWhenProvided() {
        val native = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = testXhttpProfile(),
                healthSocksPort = 19090,
                engine = ActiveVpnEngine.XrayNative,
                tunFd = 42
            )
        )
        val tunFd = native.getJSONObject("env").get("xray.tun.fd")
        assertTrue(tunFd is String)
        assertEquals("42", tunFd)

        val hev = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = testXhttpProfile(),
                healthSocksPort = 19090,
                engine = ActiveVpnEngine.Hev,
                tunFd = null
            )
        )
        assertFalse(hev.has("env"))
    }

    @Test
    fun buildVpnConfig_dpiCompatibilityAddsFragmentMaskAndNativeGoTlsOnlyWhenEnabled() {
        val normal = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = testXhttpProfile(),
                healthSocksPort = 19090
            )
        ).getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        assertFalse(normal.has("finalmask"))
        assertEquals("chrome", normal.getJSONObject("tlsSettings").getString("fingerprint"))

        val compatibility = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = testXhttpProfile(),
                healthSocksPort = 19090,
                dpiCompatibilityEnabled = true
            )
        ).getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        assertEquals("unsafe", compatibility.getJSONObject("tlsSettings").getString("fingerprint"))
        val masks = compatibility.getJSONObject("finalmask").getJSONArray("tcp")
        assertEquals(2, masks.length())
        assertEquals("tlshello", masks.getJSONObject(0).getJSONObject("settings").getString("packets"))
        assertEquals("1-1", masks.getJSONObject(1).getJSONObject("settings").getString("packets"))
        assertEquals("1", masks.getJSONObject(1).getJSONObject("settings").getJSONArray("delays").getString(0))
    }

    @Test
    fun buildDelayTestConfig_dpiCompatibilityUsesTheSameTlsAndFragmentPath() {
        val streamSettings = JSONObject(
            XrayConfigBuilder.buildDelayTestConfig(
                profile = testXhttpProfile(),
                socksPort = 19090,
                dpiCompatibilityEnabled = true
            )
        ).getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")

        assertEquals("unsafe", streamSettings.getJSONObject("tlsSettings").getString("fingerprint"))
        val masks = streamSettings.getJSONObject("finalmask").getJSONArray("tcp")
        assertEquals(2, masks.length())
        assertEquals("tlshello", masks.getJSONObject(0).getJSONObject("settings").getString("packets"))
        assertEquals("1-1", masks.getJSONObject(1).getJSONObject("settings").getString("packets"))
    }

    @Test
    fun buildConfig_importedFinalMaskAndUnsafeCipherSuitesArePreserved() {
        val finalMask = """{"tcp":[{"type":"fragment","settings":{"packets":"tlshello","lengths":["20"],"delays":["0"],"maxSplit":"2"}}]}"""
        val cipherSuites = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"
        val profile = testXhttpProfile().copy(
            fingerprint = "unsafe",
            finalMaskJson = finalMask,
            cipherSuites = cipherSuites
        )

        val streamSettings = JSONObject(XrayConfigBuilder.buildConfig(profile))
            .getJSONArray("outbounds")
            .getJSONObject(0)
            .getJSONObject("streamSettings")

        assertEquals(finalMask, streamSettings.getJSONObject("finalmask").toString())
        assertEquals(cipherSuites, streamSettings.getJSONObject("tlsSettings").getString("cipherSuites"))
    }

    @Test
    fun buildConfig_importedXhttpExtraIsUsedByDelayAndBothVpnEngines() {
        val extra = """{"scMaxEachPostBytes":60000,"xmux":{"maxConnections":3,"hKeepAlivePeriod":20}}"""
        val profile = testXhttpProfile().copy(xhttpExtraJson = extra)
        val configs = listOf(
            XrayConfigBuilder.buildDelayTestConfig(profile, socksPort = 19090),
            XrayConfigBuilder.buildVpnConfig(profile, engine = ActiveVpnEngine.Hev),
            XrayConfigBuilder.buildVpnConfig(profile, engine = ActiveVpnEngine.XrayNative)
        )

        configs.forEach { config ->
            val settings = JSONObject(config).getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("streamSettings").getJSONObject("xhttpSettings")
            assertEquals(extra, settings.getJSONObject("extra").toString())
        }
    }

    @Test
    fun buildVpnConfig_onlyUntunedCodespaceLinksGainMeasuredUploadSettings() {
        fun settings(profile: G2RayProfile) = JSONObject(XrayConfigBuilder.buildVpnConfig(profile))
            .getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        val codespace = testXhttpProfile().copy(
            sni = "example-space-443.app.github.dev", hostHeader = "example-space-443.app.github.dev"
        )

        val extra = settings(codespace).getJSONObject("extra")
        assertEquals(60_000, extra.getInt("scMaxEachPostBytes"))
        assertEquals(10, extra.getInt("scMinPostsIntervalMs"))
        assertEquals(3, extra.getJSONObject("xmux").getInt("maxConnections"))
        val chosen = """{"scMaxEachPostBytes":500000}"""
        assertEquals(chosen, settings(codespace.copy(xhttpExtraJson = chosen)).getJSONObject("extra").toString())
        assertFalse(settings(codespace.copy(sni = "vpn.example.com", hostHeader = "vpn.example.com")).has("extra"))
    }

    @Test
    fun buildVpnConfig_rejectsQuicAtTheTunUnlessARuleAsksForIt() {
        fun flag(policy: RoutingPolicy) = JSONObject(XrayConfigBuilder.buildVpnConfig(
            testXhttpProfile(), tunFd = 42, routingPolicy = policy
        )).getJSONObject("env").getString("xray.tun.reject.quic")

        assertEquals("1", flag(RoutingPolicy()))
        assertEquals("1", flag(RoutingPolicy(bypassIranianDomains = true)))
        assertEquals("1", flag(RoutingPolicy(bypassDomains = listOf("example.com"))))
        fun rule(action: RoutingAction = RoutingAction.Direct, network: String? = null, port: String? = null,
                 protocols: List<String> = emptyList()) = flag(RoutingPolicy(customRulesEnabled = true, customRules = listOf(
            RoutingRule(action, domains = listOf("domain:example.com"), network = network, port = port, protocols = protocols))))
        assertEquals("1", rule())
        assertEquals("1", rule(network = "tcp", port = "443"))
        assertEquals("1", rule(network = "udp", port = "80,1000-2000"))
        assertEquals("1", rule(RoutingAction.Block, "udp", "443"))
        assertEquals("0", rule(network = "udp"))
        assertEquals("0", rule(network = "tcp,udp", port = "80,400-500"))
        assertEquals("0", rule(RoutingAction.Proxy, port = "443"))
        assertEquals("0", rule(protocols = listOf("quic")))
    }

    @Test
    fun buildVpnConfig_differentXhttpTuningCannotEnterTheSameBalancer() {
        val selected = testXhttpProfile().copy(
            address = "20.0.0.1",
            xhttpExtraJson = """{"xmux":{"maxConnections":3}}"""
        )
        val incompatible = selected.copy(address = "20.0.0.2", xhttpExtraJson = null)
        val compatible = selected.copy(address = "20.0.0.3")
        val root = JSONObject(XrayConfigBuilder.buildVpnConfig(
            selected,
            fallbackProfiles = listOf(incompatible, compatible)
        ))
        val outbounds = root.getJSONArray("outbounds")
        val proxyOutbounds = (0 until outbounds.length()).map(outbounds::getJSONObject)
            .filter { it.getString("protocol") == "vless" }

        assertEquals(2, proxyOutbounds.size)
        assertEquals(listOf("20.0.0.1", "20.0.0.3"), proxyOutbounds.map {
            it.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address")
        })
        proxyOutbounds.forEach {
            assertEquals(selected.xhttpExtraJson,
                it.getJSONObject("streamSettings").getJSONObject("xhttpSettings")
                    .getJSONObject("extra").toString())
        }
    }

    @Test
    fun buildVpnConfig_compatibleFallbacksUseLeastPingWithSelectedRouteAsFallback() {
        val selected = testXhttpProfile().copy(address = "20.0.0.1", name = "selected")
        val fallbackA = selected.copy(address = "20.0.0.2", name = "fallback-a")
        val fallbackB = selected.copy(address = "20.0.0.3", name = "fallback-b")

        val root = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = selected,
                fallbackProfiles = listOf(fallbackA, fallbackB),
                healthSocksPort = 19090
            )
        )

        val outbounds = root.getJSONArray("outbounds")
        assertEquals(listOf("proxy-0", "proxy-1", "proxy-2"), (0..2).map {
            outbounds.getJSONObject(it).getString("tag")
        })
        assertEquals("20.0.0.1", outbounds.getJSONObject(0).getJSONObject("settings")
            .getJSONArray("vnext").getJSONObject(0).getString("address"))

        val observatory = root.getJSONObject("observatory")
        assertEquals("proxy-", observatory.getJSONArray("subjectSelector").getString(0))
        assertEquals("20s", observatory.getString("probeInterval"))
        assertTrue(observatory.getBoolean("enableConcurrency"))

        val routing = root.getJSONObject("routing")
        val balancer = routing.getJSONArray("balancers").getJSONObject(0)
        assertEquals("proxy-balancer", balancer.getString("tag"))
        assertEquals("proxy-", balancer.getJSONArray("selector").getString(0))
        assertEquals("leastPing", balancer.getJSONObject("strategy").getString("type"))
        assertEquals("proxy-0", balancer.getString("fallbackTag"))

        val rules = routing.getJSONArray("rules")
        listOf(1, 3, 4).forEach { index ->
            assertEquals("proxy-balancer", rules.getJSONObject(index).getString("balancerTag"))
            assertFalse(rules.getJSONObject(index).has("outboundTag"))
        }
    }

    @Test
    fun buildVpnConfig_singleRouteKeepsSimpleOutboundWithoutProbeTraffic() {
        val root = JSONObject(
            XrayConfigBuilder.buildVpnConfig(
                profile = testXhttpProfile(),
                fallbackProfiles = emptyList(),
                healthSocksPort = 19090
            )
        )

        assertFalse(root.has("observatory"))
        assertFalse(root.getJSONObject("routing").has("balancers"))
        assertEquals("proxy", root.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        assertEquals(
            "proxy",
            root.getJSONObject("routing").getJSONArray("rules").getJSONObject(1).getString("outboundTag")
        )
    }

    private fun testXhttpProfile(): G2RayProfile {
        return G2RayProfile(
            rawUri = "vless://00000000-0000-0000-0000-000000000000@example.com:443?encryption=none&security=tls&sni=example.com&type=xhttp&host=example.com&path=%2F&mode=packet-up&alpn=h2#test",
            uuid = "00000000-0000-0000-0000-000000000000",
            address = "example.com",
            port = 443,
            security = "tls",
            sni = "example.com",
            transport = Transport.XHTTP,
            hostHeader = "example.com",
            alpn = listOf("h2"),
            path = "/",
            fingerprint = "chrome",
            mode = "packet-up",
            allowInsecure = false,
            name = "test"
        )
    }
}
