package com.g2ray.client.vpn

import com.g2ray.client.data.AccountRepositoryTest.InMemorySecureStore
import com.g2ray.client.model.ActiveVpnEngine
import com.g2ray.client.parser.VlessUriParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class RoutingRulesTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun prepareGeoData(filesDir: File, policy: RoutingPolicy, openAsset: (String) -> InputStream): String =
        RoutingGeoData.prepare(filesDir, policy, { staged, target ->
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }, openAsset)

    private val input = """
        [
          {"domain":["geosite:private"],"outboundTag":"direct","remarks":"Direct LAN domains","id":"from-other-app","locked":false},
          {"ip":["geoip:private","192.0.2.0/24"],"outboundTag":"direct"},
          {"domain":["domain:ir","geosite:category-ir"],"outboundTag":"direct"},
          {"domain":["*\\*.IRAN.EXAMPLE","keyword:sample","full:login.example"],"outboundTag":"proxy"},
          {"ip":["geoip:ir","2001:db8::/32"],"outboundTag":"direct"},
          {"protocol":["bittorrent"],"outboundTag":"direct","enabled":false},
          {"domain":["geosite:category-ads-all"],"outboundTag":"block","enabled":false},
          {"network":"udp","port":443,"outboundTag":"block"}
        ]
    """.trimIndent()

    @Test fun importedRulesNormalizeWithoutEnablingOrDroppingRows() {
        val rules = RoutingRules.parse(input)
        assertEquals(8, rules.size)
        assertEquals(listOf("domain:iran.example", "keyword:sample", "full:login.example"), rules[3].domains)
        assertEquals(listOf("geoip:ir", "2001:db8::/32"), rules[4].ip)
        assertEquals("443", rules.last().port)
        assertFalse(rules[5].enabled)
        assertFalse(rules[6].enabled)
        assertEquals(rules, RoutingRules.parse(RoutingRules.format(rules)))
        assertEquals(listOf("iran.example"), RoutingPolicy.parseDomains("*.Iran.Example. **.iran.example *\\*.iran.example"))
        assertTrue(RoutingPolicy(customRules = rules).activeRules.isEmpty())
    }

    @Test fun everyRuleThatLeavesTheTunnelIsPointedOut() {
        val direct = RoutingRules.parse("""[{"domain":["example.com"],"outboundTag":"direct"}]""")
        val blocked = RoutingRules.parse("""[{"domain":["example.com"],"outboundTag":"block"}]""")
        for (policy in listOf(RoutingPolicy(bypassIranianDomains = true), RoutingPolicy(bypassDomains = listOf("example.com")),
            RoutingPolicy(excludedPackages = setOf("com.example")), RoutingPolicy(customRulesEnabled = true, customRules = direct))
        ) assertTrue(policy.toString(), policy.showsOwnAddress)
        for (policy in listOf(RoutingPolicy(), RoutingPolicy(customRules = direct),
            RoutingPolicy(customRulesEnabled = true, customRules = blocked))
        ) assertFalse(policy.toString(), policy.showsOwnAddress)
    }

    @Test fun invalidDraftsDoNotBecomeBroadOrPartialRules() {
        val invalid = listOf(
            "[] []",
            """[{"outboundTag":"direct"}]""",
            """[{"outboundTag":"direct","domain":["*"]}]""",
            """[{"outboundTag":"direct","domain":["full:*.example.com"]}]""",
            """[{"outboundTag":"direct","domain":["https://example.com/foo"]}]""",
            """[{"outboundTag":"direct","domain":["geosite:misspelled"]}]""",
            """[{"outboundTag":"block","port":"443-80"}]""",
            """[{"outboundTag":"direct","ip":["example.com:443"]}]""",
            """[{"outboundTag":"direct","ip":["192.0.2.4/33"]}]""",
            """[{"outboundTag":"block","network":"udp","port":"443","inboundTag":["untrusted"]}]""",
            """[{"outboundTag":"direct","ip":["geoip:ir"],"enabled":"false"}]""",
            """[{"outboundTag":"block","port":"443"}, {"outboundTag":"direct"}]"""
        )
        invalid.forEach { text -> assertTrue(text, runCatching { RoutingRules.parse(text) }.isFailure) }
        assertTrue(runCatching { RoutingRules.parse(" ".repeat(RoutingRules.MAX_TEXT_CHARS + 1)) }.isFailure)
    }

    @Test fun savePersistsExplicitOptInAndPreservesLegacySettings() {
        val backing = InMemorySecureStore()
        val prefs = VpnEnginePreferences(backing)
        val legacy = RoutingPolicy(true, listOf("example.ir"), setOf("org.example.app"))
        prefs.setRoutingPolicy(legacy)
        assertEquals(legacy, VpnEnginePreferences(backing).getRoutingPolicy())
        val stored = legacy.copy(customRules = RoutingRules.parse(input), customRulesEnabled = true)
        prefs.setRoutingPolicy(stored)
        assertEquals(stored, VpnEnginePreferences(backing).getRoutingPolicy())
        prefs.setRoutingPolicy(stored.copy(customRulesEnabled = false))
        assertTrue(VpnEnginePreferences(backing).getRoutingPolicy().activeRules.isEmpty())
    }

    @Test fun customRulesStayBehindHealthAndDnsWithUnchangedDefaultsForBothEngines() {
        val profile = VlessUriParser.parse(
            "vless://00000000-0000-4000-8000-000000000001@primary.example:443?" +
                "encryption=none&security=tls&type=ws&host=primary.example&sni=primary.example&path=%2Fws"
        ).getOrThrow()
        val rules = RoutingRules.parse(input)
        for (engine in ActiveVpnEngine.entries) {
            val unchanged = XrayConfigBuilder.buildVpnConfig(profile, engine = engine)
            assertEquals(unchanged, XrayConfigBuilder.buildVpnConfig(
                profile, engine = engine, routingPolicy = RoutingPolicy(customRules = rules)
            ))
            val enabledRules = rules.map { it.copy(enabled = true) }
            val config = XrayConfigBuilder.buildVpnConfig(profile, engine = engine, routingPolicy = RoutingPolicy(
                customRulesEnabled = true, customRules = enabledRules
            ))
            val root = JSONObject(config)
            val routing = root.getJSONObject("routing")
            assertEquals("AsIs", routing.getString("domainStrategy"))
            val nativeRules = routing.getJSONArray("rules")
            assertEquals("dns-out", nativeRules.getJSONObject(0).getString("outboundTag"))
            assertEquals("dns-inbound", nativeRules.getJSONObject(1).getJSONArray("inboundTag").getString(0))
            assertTrue(nativeRules.getJSONObject(2).getJSONArray("domain").getString(0).startsWith("full:"))
            assertEquals("geosite:private", nativeRules.getJSONObject(3).getJSONArray("domain").getString(0))
            assertEquals("bypass", nativeRules.getJSONObject(3).getString("outboundTag"))
            // Encrypted lookups stay in the tunnel, except those to the home network.
            assertEquals("853", nativeRules.getJSONObject(4).getString("port"))
            assertEquals("proxy", nativeRules.getJSONObject(4).getString("outboundTag"))
            assertEquals("""["192.0.2.0\/24"]""", nativeRules.getJSONObject(4).getJSONArray("ip").toString())
            assertEquals("geoip:private", nativeRules.getJSONObject(5).getJSONArray("ip").getString(0))
            assertEquals("bypass", nativeRules.getJSONObject(5).getString("outboundTag"))
            assertEquals("sample", nativeRules.getJSONObject(8).getJSONArray("domain").getString(1))
            assertEquals("proxy", nativeRules.getJSONObject(8).getString("outboundTag"))
            assertEquals("bittorrent", nativeRules.getJSONObject(12).getJSONArray("protocol").getString(0))
            assertEquals("block", nativeRules.getJSONObject(13).getString("outboundTag"))
            assertEquals("443", nativeRules.getJSONObject(14).getString("port"))
            val runtime = JSONObject(XrayConfigBuilder.buildVpnConfig(
                profile, engine = engine, tunFd = 17, assetDirectory = "/app/private/routing"
            )).getJSONObject("env")
            assertEquals("17", runtime.getString("xray.tun.fd"))
            assertEquals("/app/private/routing", runtime.getString("xray.location.asset"))
            System.getProperty("g2ray.configFixtureDir")?.let {
                File(it, "routing").apply { mkdirs() }.resolve("custom-${engine.name.lowercase()}.json").writeText(config)
            }
        }
    }

    @Test fun packagedGeodataIsInstalledOnlyForEnabledGeoMatchers() {
        val filesDir = temporary.newFolder()
        val packaged = File("src/main/assets")
        val policy = RoutingPolicy(customRules = RoutingRules.parse(input))
        assertEquals(filesDir.absolutePath, prepareGeoData(filesDir, policy) { error("Unused asset") })
        val active = policy.copy(customRulesEnabled = true)
        assertFalse(RoutingGeoData.isRequired(policy))
        assertTrue(RoutingGeoData.isRequired(active))
        val target = File(prepareGeoData(filesDir, active) { packaged.resolve(it).inputStream() })
        assertEquals(44_274L, target.resolve("geoip.dat").length())
        assertEquals(37_555L, target.resolve("geosite.dat").length())
        assertEquals(target.absolutePath, prepareGeoData(filesDir, active) { error("Already installed") })
        assertThrows(IllegalStateException::class.java) {
            prepareGeoData(temporary.newFolder(), active) { ByteArrayInputStream(ByteArray(44_274)) }
        }
    }

    @Test fun sameLengthCorruptedGeodataIsReplacedFromVerifiedAssets() {
        val filesDir = temporary.newFolder()
        val assets = File("src/main/assets")
        val policy = RoutingPolicy(customRulesEnabled = true, customRules = RoutingRules.parse(input))
        val installed = File(prepareGeoData(filesDir, policy) { assets.resolve(it).inputStream() })
        val names = listOf("geoip.dat", "geosite.dat")
        val originals = names.associateWith { name -> installed.resolve(name).readBytes() }

        for ((name, bytes) in originals) {
            val damaged = bytes.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
            installed.resolve(name).writeBytes(damaged)
            assertEquals(bytes.size.toLong(), installed.resolve(name).length())
        }

        val reinstalled = mutableListOf<String>()
        assertEquals(installed.absolutePath, prepareGeoData(filesDir, policy) { asset ->
            reinstalled += asset.substringAfterLast('/')
            assets.resolve(asset).inputStream()
        })
        assertEquals(names, reinstalled)
        for ((name, bytes) in originals) assertArrayEquals(bytes, installed.resolve(name).readBytes())
        assertEquals(installed.absolutePath, prepareGeoData(filesDir, policy) { error("Verified cache was replaced") })
    }

    @Test
    fun aHomeNetworkRuleHasNoPublicPartHoweverOftenItNamesTheGroup() {
        val twice = listOf("geoip:private", "geoip:private")
        assertEquals(null, RoutingRule(RoutingAction.Direct, ip = twice).publicPartWithoutPort())
        assertEquals(listOf("1.1.1.1"), RoutingRule(RoutingAction.Direct, ip = twice + "1.1.1.1").publicPartWithoutPort()?.ip)
    }
}
