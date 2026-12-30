package com.g2ray.client.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val HELLO = "G2RAY-SEND-1"
private const val SAME_PHONE = "code"
private const val OTHER_PHONE = "scan"
private const val CODE_DIGITS = 6

/** An open offer. [code] is for another G2Ray on this phone, [link] is the QR text for another phone. */
internal data class TransferOffer(val code: String, val link: String?, val sent: Int = 0)

/**
 * Hands the whole setup directly to another G2Ray, without a file. The data itself is the encrypted
 * backup of [PhoneTransfer]. A program on this phone gets its key for the short code, another phone
 * gets the key only from the QR code and never over the network.
 */
internal class DirectSender(
    private val scope: CoroutineScope,
    private val isThisPhone: (InetAddress) -> Boolean = DirectTransfer::isThisPhone,
    private val addresses: () -> List<String> = DirectTransfer::lanAddresses
) {
    private val _offer = MutableStateFlow<TransferOffer?>(null)
    val offer = _offer.asStateFlow()
    private var server: ServerSocket? = null
    private var job: Job? = null

    @Synchronized
    fun open(setup: PortableSetup): TransferOffer {
        close()
        val data = ByteArrayOutputStream()
        val key = PhoneTransfer.write(setup, data)
        val socket = DirectTransfer.PORTS.firstNotNullOfOrNull { port ->
            val candidate = ServerSocket()
            try {
                candidate.reuseAddress = true
                candidate.bind(InetSocketAddress(port), 4)
                candidate
            } catch (_: IOException) {
                candidate.close()
                null
            }
        } ?: throw IOException("All transfer ports are in use")
        val code = SecureRandom().nextInt(1_000_000).toString().padStart(CODE_DIGITS, '0')
        val link = addresses().takeIf { it.isNotEmpty() }
            ?.let { "$HELLO ${it.joinToString(",")} ${socket.localPort} $key" }
        val opened = TransferOffer(code, link)
        server = socket
        _offer.value = opened
        job = scope.launch {
            try {
                serve(socket, code, key, data.toByteArray())
            } finally {
                closeIfCurrent(socket)
            }
        }
        return opened
    }

    @Synchronized
    fun close() {
        server?.close()
        server = null
        job?.cancel()
        job = null
        _offer.value = null
    }

    @Synchronized
    private fun closeIfCurrent(socket: ServerSocket) {
        socket.close()
        if (server === socket) close()
    }

    private fun serve(server: ServerSocket, code: String, key: String, data: ByteArray) {
        var wrong = 0
        val end = System.nanoTime() + OPEN_MS * 1_000_000L
        while (wrong < WRONG_CODES) {
            val left = (end - System.nanoTime()) / 1_000_000L
            if (left <= 0) return
            val client = try {
                server.soTimeout = left.toInt()
                server.accept()
            } catch (_: IOException) {
                return // closed, or nobody came in time
            }
            try {
                client.use {
                    it.soTimeout = 5_000
                    val words = DirectTransfer.readLine(it.getInputStream()).split(' ')
                    if (words.firstOrNull() != HELLO) return@use
                    val fromHere = isThisPhone(it.inetAddress)
                    val answer = when (words.getOrNull(1)) {
                        OTHER_PHONE -> "-"
                        SAME_PHONE -> if (fromHere && sameText(words.getOrNull(2), code)) key else null
                        else -> null
                    }
                    // Nobody else gets the key, so others in the same network cannot use up the tries.
                    if (answer == null && fromHere) wrong++
                    val out = it.getOutputStream()
                    out.write("$HELLO ${answer ?: "wrong"}\n".toByteArray())
                    if (answer != null) out.write(data)
                    out.flush()
                    it.shutdownOutput()
                    if (answer != null) _offer.update { current -> current?.copy(sent = current.sent + 1) }
                }
            } catch (_: IOException) {
                // The other side can simply try again.
            }
        }
    }

    private fun sameText(typed: String?, code: String) =
        typed != null && MessageDigest.isEqual(typed.toByteArray(), code.toByteArray())

    private companion object {
        const val OPEN_MS = 10 * 60_000L
        const val WRONG_CODES = 5
    }
}

internal object DirectTransfer {
    // Fixed, so that the other G2Ray on this phone finds it. The next ones are for a taken port.
    val PORTS = 27441..27444

    class WrongCode : IOException("Wrong code")
    class NothingFound : IOException("No G2Ray is sending")

    fun receiveOnThisPhone(code: String, ports: Iterable<Int> = PORTS): PortableSetup {
        val digits = code.filter(Char::isDigit)
        require(digits.length == CODE_DIGITS)
        // The addresses of this phone are a second way for Android versions that separate 127.0.0.1 by profile.
        for (host in listOf("127.0.0.1") + ownAddresses()) for (port in ports) {
            fetch(host, port, 800, "$SAME_PHONE $digits") { Socket() }?.let { return it }
        }
        throw NothingFound()
    }

    /** @param sockets makes sockets for this phone's usable networks, the most likely first */
    fun receiveFromLink(link: String, sockets: List<() -> Socket> = listOf { Socket() }): PortableSetup {
        val (hosts, port, key) = parseLink(link) ?: throw IllegalArgumentException("Not a transfer code")
        for (socket in sockets) for (host in hosts) {
            fetch(host, port, 3_000, OTHER_PHONE, key, socket)?.let { return it }
        }
        throw NothingFound()
    }

    fun parseLink(link: String): Triple<List<String>, Int, String>? {
        val words = link.trim().split(' ')
        if (words.size != 4 || words[0] != HELLO) return null
        val hosts = words[1].split(',')
        val port = words[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        // Only private addresses: a QR code must not send this phone anywhere else.
        if (hosts.size !in 1..MAX_ADDRESSES || hosts.any { !isPrivateIpv4(it) }) return null
        return Triple(hosts, port, words[3])
    }

    private fun fetch(
        host: String, port: Int, timeoutMs: Int, request: String, linkKey: String? = null, socket: () -> Socket
    ): PortableSetup? = try {
        socket().use {
            it.connect(InetSocketAddress(InetAddress.getByName(host), port), timeoutMs)
            it.soTimeout = 15_000
            it.getOutputStream().apply { write("$HELLO $request\n".toByteArray()); flush() }
            val input = it.getInputStream().buffered()
            val answer = readLine(input).split(' ')
            if (answer.size != 2 || answer[0] != HELLO) return null
            if (answer[1] == "wrong") throw WrongCode()
            PhoneTransfer.read(input, linkKey ?: answer[1])
        }
    } catch (wrong: WrongCode) {
        throw wrong
    } catch (_: IOException) {
        null
    }

    internal fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length < 200) {
            val next = input.read()
            if (next < 0 || next == '\n'.code) break
            line.append(next.toChar())
        }
        return line.toString()
    }

    fun isThisPhone(address: InetAddress): Boolean =
        address.isLoopbackAddress || runCatching { NetworkInterface.getByInetAddress(address) != null }.getOrDefault(false)

    private fun isPrivateIpv4(text: String): Boolean {
        val parts = text.split('.').map { it.toIntOrNull()?.takeIf { part -> part in 0..255 } ?: return false }
        return parts.size == 4 && (parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 192 && parts[1] == 168))
    }

    private fun addresses(accept: (NetworkInterface) -> Boolean): List<String> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).filter { it.isUp && !it.isLoopback && accept(it) }
            .flatMap { Collections.list(it.inetAddresses) }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun ownAddresses() = addresses { true }

    /** Addresses at which a phone in the same Wi-Fi or hotspot can reach this one. */
    fun lanAddresses(): List<String> = addresses { network ->
        listOf("rmnet", "ccmni", "tun", "ppp", "pdp", "v4-", "dummy", "ipsec").none(network.name::startsWith)
    }.filter(::isPrivateIpv4).take(MAX_ADDRESSES)

    private const val MAX_ADDRESSES = 4
}
