package com.g2ray.client.vpn

import android.content.Context
import android.icu.util.TimeZone
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.TelephonyManager
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** The address and country that a website sees. */
internal data class SeenAddress(val ip: String, val country: String?, val cloudflare: Boolean = false)

internal data class LeakFindings(
    val website: SeenAddress?,
    val ipv6: SeenAddress?,
    val callAddress: String?,
    /** Addresses of the phone's own network cards, without the VPN. */
    val ownAddresses: Set<String>,
    val blocking: Boolean?,
    val policy: RoutingPolicy,
    val timeZone: String,
    val timeZoneCountry: String?,
    val simCountries: Set<String>,
    val locationOn: Boolean?,
    /** Whether Android hands all of IPv6 to the VPN or refuses it, so that nothing of it goes past. */
    val vpnTakesIpv6: Boolean,
    /** Something answered over IPv6, whatever it said. */
    val ipv6Replied: Boolean = false
)

/** Shows what websites, calls and other apps can learn about this phone while the VPN is on. */
internal object LeakCheck {
    private const val TRACE = "https://www.cloudflare.com/cdn-cgi/trace"
    private const val TRACE_IPV6 = "https://[2606:4700:4700::1111]/cdn-cgi/trace"
    private const val STUN_HOST = "stun.cloudflare.com"
    private const val STUN_PORT = 3478
    private const val STUN_COOKIE = 0x2112A442

    suspend fun run(context: Context, policy: RoutingPolicy): String = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val vpn = cm?.activeNetwork
        val state = VpnStateRepository.state.value
        if (vpn == null || state.tunnelState != TunnelState.Connected || !state.tunnelVerified ||
            cm.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true
        ) return@withContext "Connect G2Ray before testing."
        // Like any other app: neither tied to the VPN nor let past it. A routing fault must show up here.
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY).followRedirects(false)
            .callTimeout(8, TimeUnit.SECONDS).connectTimeout(4, TimeUnit.SECONDS).build()
        try {
            coroutineScope {
                val website = async { trace(client, TRACE) }
                var ipv6Replied = false
                val ipv6 = async { trace(client, TRACE_IPV6) { ipv6Replied = true } }
                val call = async { answered { runInterruptible(block = ::stunAddress) } }
                val telephony = context.getSystemService(TelephonyManager::class.java)
                val answers = Triple(website.await(), ipv6.await(), call.await())
                val now = VpnStateRepository.state.value
                // Half of the answers would be about the old connection.
                if (cm.activeNetwork != vpn || !now.tunnelVerified || now.activeAccountId != state.activeAccountId ||
                    now.usingStandby != state.usingStandby) return@coroutineScope "The connection changed during the check. Try again."
                report(LeakFindings(
                    website = answers.first,
                    ipv6 = answers.second,
                    callAddress = answers.third,
                    ownAddresses = ownAddresses(cm.getLinkProperties(vpn)?.interfaceName),
                    blocking = now.blockConnectionsWithoutVpn,
                    policy = policy,
                    timeZone = java.util.TimeZone.getDefault().id,
                    timeZoneCountry = countryOf(java.util.TimeZone.getDefault().id),
                    simCountries = listOfNotNull(telephony?.simCountryIso, telephony?.networkCountryIso)
                        .filter { it.length == 2 }.map(String::uppercase).toSet(),
                    locationOn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                        context.getSystemService(LocationManager::class.java)?.isLocationEnabled else null,
                    vpnTakesIpv6 = cm.getLinkProperties(vpn)?.routes.orEmpty()
                        .any { it.destination.prefixLength == 0 && it.destination.address is Inet6Address },
                    ipv6Replied = ipv6Replied
                ))
            }
        } finally {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    internal fun report(found: LeakFindings): String = buildList {
        // The time zone can be set to the server's on purpose, so it counts only without a SIM card.
        val home = found.simCountries.ifEmpty { setOfNotNull(found.timeZoneCountry) }
        // The same IPv6 address can be written in several ways.
        fun own(ip: String) = ip in found.ownAddresses || ':' in ip && runCatching {
            InetAddress.getByName(ip).hostAddress.orEmpty() in found.ownAddresses
        }.getOrDefault(false)
        val site = found.website
        add(when {
            site == null -> "NOT TESTED  Websites: no answer."
            own(site.ip) -> "LEAK  Websites see this phone's own address."
            site.country in home -> "CHECK  Websites see ${short(site.ip)} in ${site.country}, the country of this phone. " +
                "If your server is elsewhere, this is a leak."
            site.country == null -> "CHECK  Websites see ${short(site.ip)}, but its country is unknown. Try again."
            home.isEmpty() -> "CHECK  Websites see ${short(site.ip)} in ${site.country}. Without a SIM card or a time zone " +
                "with a country, this phone's own country is unknown. If it is that one, this is a leak."
            else -> "OK  Websites see ${short(site.ip)} in ${site.country}, another country than this phone's."
        })
        add(when {
            found.ipv6 == null && site == null -> "NOT TESTED  IPv6: no answer."
            found.ipv6 == null && found.ipv6Replied -> "CHECK  IPv6: there was an answer, but without an address. Try again."
            found.ipv6 == null && !found.vpnTakesIpv6 -> "NOT TESTED  IPv6: no answer, but Android would let it past the VPN."
            found.ipv6 == null -> "OK  IPv6: no answer, and Android lets none of it past the VPN, so this phone's own IPv6 address stays hidden."
            own(found.ipv6.ip) -> "LEAK  Websites see this phone's own IPv6 address."
            found.ipv6.country in home -> "CHECK  IPv6 shows ${short(found.ipv6.ip)} in ${found.ipv6.country}, the country of this phone."
            found.ipv6.country == null -> "CHECK  IPv6 shows ${short(found.ipv6.ip)}, but its country is unknown. Try again."
            home.isEmpty() -> "CHECK  IPv6 shows ${short(found.ipv6.ip)} in ${found.ipv6.country}. This phone's own country is unknown."
            else -> "OK  IPv6 shows ${short(found.ipv6.ip)} in ${found.ipv6.country}, another country than this phone's."
        })
        add(when (found.callAddress) {
            null -> "NOT TESTED  Calls (WebRTC): no answer. Try again."
            site?.ip -> "OK  Calls (WebRTC) show the same server address."
            in found.ownAddresses -> "LEAK  Calls (WebRTC) show this phone's own address."
            else -> "CHECK  Calls (WebRTC) show another address, ${short(found.callAddress)}. A server " +
                "can have several. If this one is your own provider's, it is a leak."
        })
        add(when (found.blocking) {
            true -> "OK  Android blocks everything outside the VPN."
            false -> "OPEN  Android does not block connections outside the VPN. An app that avoids the VPN, or an app " +
                "update, can show your real address. Turn it on in Android's VPN settings."
            null -> "CHECK  See in Android's VPN settings whether connections without VPN are blocked."
        })
        if (found.policy.showsOwnAddress) add("OPEN  Your bypass rules are on: those apps and sites see your real address.")
        if (site?.country != null && found.timeZoneCountry != null && found.timeZoneCountry != site.country)
            add("NOTE  Websites can read the time zone ${found.timeZone}. It points to ${found.timeZoneCountry}, not to " +
                "${site.country}. The phone's language is visible too. Only Android's own settings change that.")
        if (found.simCountries.isNotEmpty()) add("NOTE  Apps can read the country of the SIM card and mobile network " +
            "(${found.simCountries.sorted().joinToString()}). No VPN hides that.")
        if (found.locationOn == true) add("NOTE  Location is on: apps and sites that you allowed to use it know where " +
            "you are. No VPN hides that.")
        add("This covers only this profile. A work profile needs its own VPN and its own check.")
    }.joinToString("\n\n")

    /** Enough to recognise an address, not enough to give it away in a copied report. */
    internal fun short(ip: String): String =
        if (':' in ip) ip.split(':').take(2).joinToString(":") + ":..." else ip.split('.').take(2).joinToString(".") + ".x.x"

    internal fun parseTrace(text: String): SeenAddress? {
        val fields = text.lineSequence().mapNotNull { line ->
            line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].trim() }
        }.toMap()
        return fields["ip"]?.takeIf(String::isNotEmpty)?.let { ip ->
            SeenAddress(ip, fields["loc"]?.takeIf { it.length == 2 && it != "XX" }, fields["warp"] in setOf("on", "plus"))
        }
    }

    internal fun stunRequest(id: ByteArray): ByteArray {
        require(id.size == 12)
        return byteArrayOf(0, 1, 0, 0, 0x21, 0x12, 0xA4.toByte(), 0x42) + id
    }

    /** The IPv4 address in a STUN answer to the question with this [id], or null. */
    internal fun parseStun(data: ByteArray, length: Int, id: ByteArray): String? {
        fun u16(at: Int) = (data[at].toInt() and 0xff shl 8) or (data[at + 1].toInt() and 0xff)
        if (length < 20 || length > data.size || u16(0) != 0x0101 || !data.copyOfRange(8, 20).contentEquals(id)) return null
        var at = 20
        while (at + 4 <= length) {
            val type = u16(at)
            val size = u16(at + 2)
            if (at + 4 + size > length) return null
            if ((type == 0x0020 || type == 0x0001) && size >= 8 && data[at + 5].toInt() == 1) {
                return (0 until 4).joinToString(".") { i ->
                    val mask = if (type == 0x0020) STUN_COOKIE ushr (24 - 8 * i) and 0xff else 0
                    ((data[at + 8 + i].toInt() and 0xff) xor mask).toString()
                }
            }
            at += 4 + (size + 3) / 4 * 4
        }
        return null
    }

    internal suspend fun trace(client: OkHttpClient, url: String = TRACE, onReply: () -> Unit = {}): SeenAddress? = answered {
        SocksRoutePerformanceProbe.executeCancellable(client.newCall(Request.Builder().url(url).build())) { response ->
            onReply()
            if (response.code != 200) null else response.body?.source()?.let { source ->
                source.request(4_096)
                parseTrace(source.buffer.snapshot(minOf(source.buffer.size, 4_096L).toInt()).utf8())
            }
        }
    }

    private suspend fun <T> answered(block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun stunAddress(): String? {
        val server = InetAddress.getAllByName(STUN_HOST).first { it is Inet4Address }
        val id = ByteArray(12).also(SecureRandom()::nextBytes)
        return DatagramSocket().use { socket ->
            socket.soTimeout = 1_500
            val request = stunRequest(id)
            repeat(3) {
                socket.send(DatagramPacket(request, request.size, server, STUN_PORT))
                val answer = DatagramPacket(ByteArray(1_024), 1_024)
                try {
                    socket.receive(answer)
                    parseStun(answer.data, answer.length, id)?.let { return it }
                } catch (_: java.net.SocketTimeoutException) {
                    // Ask again: a single packet may get lost.
                }
            }
            null
        }
    }

    private fun ownAddresses(vpnInterface: String?): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && it.name != vpnInterface }
            .flatMap { it.inetAddresses.toList() }
            .filterNot { it.isLinkLocalAddress }
            .mapNotNullTo(hashSetOf()) { it.hostAddress?.substringBefore('%') }
    }.getOrDefault(emptySet())

    private fun countryOf(zone: String): String? =
        runCatching { TimeZone.getRegion(zone) }.getOrNull()?.takeIf { it.length == 2 && it.all(Char::isLetter) }
}
