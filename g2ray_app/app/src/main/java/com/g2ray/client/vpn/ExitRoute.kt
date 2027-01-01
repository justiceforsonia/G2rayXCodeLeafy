package com.g2ray.client.vpn

import android.content.Context
import android.net.ConnectivityManager
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.network.NetworkDnsResolver
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.update.CodespaceRemote
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient

/** Whose address websites see. The way to the server is the same for both. */
internal enum class ExitRoute(val storageValue: String, val label: String) {
    Codespace("codespace", "Codespace"),
    Cloudflare("cloudflare", "Cloudflare");

    companion object {
        fun fromStorage(value: String?) = entries.firstOrNull { it.storageValue == value } ?: Codespace
    }
}

internal object CloudflareExit {
    private val USER_ID = Regex("([0-9a-fA-F]{8}-[0-9a-fA-F]{4})-[0-9a-fA-F]{4}-([0-9a-fA-F]{4}-[0-9a-fA-F]{12})")

    /**
     * Xray leaves the third group out when it checks a user and offers it to the server's
     * routing rules (`vlessRoute`). The server sends the value 1 through Cloudflare.
     */
    fun mark(profile: G2RayProfile): G2RayProfile =
        USER_ID.matchEntire(profile.uuid)?.let { profile.copy(uuid = "${it.groupValues[1]}-0001-${it.groupValues[2]}") } ?: profile

    /** Only for servers that were set up for it: an old Xray would refuse the changed ID. */
    fun markIfReady(profile: G2RayProfile, readyCodespaces: Set<String>): G2RayProfile =
        if (readyCodespaces.any { CodespaceProfileIdentity.matches(profile, it) }) mark(profile) else profile
}

internal data class ExitTarget(val codespace: String, val token: String)

internal data class ExitStatus(
    val route: ExitRoute,
    val seen: SeenAddress? = null,
    val busy: Boolean = false,
    val message: String = "",
    /** The last address that was known. It outlives a lost answer, so that a new address is recognised after it. */
    val lastIp: String? = null
) {
    fun sees(now: SeenAddress?) = copy(seen = now, lastIp = now?.ip ?: lastIp)
}

internal enum class MetaAiAnswer { Accepted, Refused, Unclear, NoVpn }

/** Changes the address that websites see, and says what they really see afterwards. */
internal class ExitManager(
    private val preferences: VpnEnginePreferences,
    private val target: () -> ExitTarget?,
    private val remote: CodespaceRemote,
    private val stopServer: suspend (codespace: String, token: String) -> Boolean,
    private val readAddress: suspend () -> SeenAddress?,
    private val askMetaAi: suspend () -> MetaAiAnswer,
    private val connected: Flow<Boolean>,
    /** False if no VPN is running, so there is nothing to reconnect. */
    private val reconnect: () -> Boolean,
    private val scope: CoroutineScope,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val newId: () -> String = { UUID.randomUUID().toString().take(8) }
) {
    private val _state = MutableStateFlow(ExitStatus(savedRoute()))
    val state: StateFlow<ExitStatus> = _state.asStateFlow()
    private var job: Job? = null
    private var looks = 0

    private class Refused(message: String) : Exception(message)

    private fun savedRoute() = runCatching { preferences.getExitRoute() }.getOrDefault(ExitRoute.Codespace)

    private fun say(message: String) = _state.update { it.copy(message = message) }

    /** Whom a question on the screen is about. Until it is answered, another Codespace can have become active. */
    fun activeServer(): String? = target()?.codespace

    fun needsSetup(): Boolean = target()?.codespace?.lowercase()?.let { it !in preferences.getCloudflareReady() } ?: true

    /** The choice counts for every account, but not every account's server is set up for Cloudflare. */
    fun newAddressRestartsServer(): Boolean = savedRoute() != ExitRoute.Cloudflare || needsSetup()

    @Synchronized
    private fun run(work: suspend () -> Unit) {
        // A cancelled one still has to end.
        if (job?.isCompleted == false) return
        looks++
        _state.update { it.copy(busy = true, message = "") }
        job = scope.launch {
            try {
                work()
            } catch (cancelled: CancellationException) {
                say("Cancelled.")
                throw cancelled
            } catch (refused: Refused) {
                say(refused.message.orEmpty())
            } catch (error: Exception) {
                say("Failed: ${error.message ?: error.javaClass.simpleName}")
            }
        }.apply {
            // Also if it was cancelled before its first step.
            invokeOnCompletion { _state.update { it.copy(busy = false, route = savedRoute()) } }
        }
    }

    @Synchronized
    fun cancel() { job?.cancel() }

    /** Only looks, so the last result stays on the screen while it is still about the same address. */
    @Synchronized
    fun refresh() {
        val look = ++looks
        scope.launch {
            val seen = readAddress()
            // One lost answer says nothing, but without a VPN there is no address that Meta could have judged.
            val ended = seen == null && !connected.first()
            synchronized(this@ExitManager) {
                // A slow answer must not replace a newer one.
                if (look != looks) return@launch
                _state.update {
                    val moved = seen != null && it.lastIp != null && seen.ip != it.lastIp
                    if (it.busy) it else it.sees(seen).copy(route = savedRoute(),
                        message = if (moved || ended && it.message in VERDICTS) "" else it.message)
                }
            }
        }
    }

    fun choose(route: ExitRoute, server: String? = activeServer()) = run {
        // Another one may be active by now, also one that has Cloudflare already. Nobody asked to cut its connection.
        if (route == ExitRoute.Cloudflare && activeServer() != server) throw Refused(OTHER_SERVER)
        if (route == ExitRoute.Cloudflare && needsSetup()) {
            val approved = requireTarget(server)
            // Without the VPN this would leave from the phone's own address.
            if (!connected.first()) throw Refused(NOT_CONNECTED)
            say("Setting up Cloudflare on the server. This takes about a minute")
            command(approved, "enable")
            preferences.addCloudflareReady(approved.codespace)
            // The one that is active now may not have Cloudflare, and nobody asked for its connection to be cut.
            if (activeServer() != server) throw Refused("Cloudflare is set up, but another Codespace is active now. " +
                "Choose Cloudflare again to use it there as well.")
        }
        preferences.setExitRoute(route)
        _state.update { it.copy(route = route) }
        if (!reconnect()) return@run say("Saved for the next connection.")
        say("Reconnecting")
        // A start that is refused at once has nothing to wait for.
        withTimeoutOrNull(5_000L) { connected.first { !it } }
        val seen = waitForAddress()
        say(when {
            seen == null -> "Saved. The VPN is not connected yet."
            seen.cloudflare == (route == ExitRoute.Cloudflare) -> "All websites now see ${describe(seen)}."
            route == ExitRoute.Cloudflare -> withoutCloudflare(seen)
            else -> "Websites still see ${describe(seen)}."
        })
    }

    fun checkMetaAi() = run {
        say("Opening meta.ai")
        val asked = activeServer()
        sayVerdict(askMetaAi(), asked)
    }

    /** An answer counts only for the server that was [asked], and only as long as the VPN is on. */
    private suspend fun sayVerdict(answer: MetaAiAnswer, asked: String?) {
        val seen = readAddress()
        val on = connected.first()
        _state.update { it.sees(seen ?: it.seen.takeIf { on }) }
        say(if (on && activeServer() != asked) "Another Codespace is active now. Check again."
            else describe(if (on) answer else MetaAiAnswer.NoVpn))
    }

    fun newAddress(server: String? = activeServer()) = run { changeAddress(server) }

    /** Restarts are slow and count as activity on the GitHub account, so there are only a few of them. */
    fun findForMetaAi(server: String? = activeServer()) = run {
        var cloudflare = false
        for (attempt in 0..MAX_CHANGES) {
            say("Opening meta.ai")
            val asked = activeServer()
            val answer = askMetaAi()
            if (answer != MetaAiAnswer.Refused) return@run sayVerdict(answer, asked)
            if (attempt == MAX_CHANGES) break
            if (attempt == 0) {
                say("Meta AI refuses this address. Asking the server")
                cloudflare = opensMetaAiThroughCloudflare(requireTarget(server))
            }
            changeAddress(server,
                "Meta AI refuses this address. New address ${attempt + 1} of $MAX_CHANGES: ", cloudflare)
        }
        say("Meta AI refused $MAX_CHANGES new addresses as well. " +
            if (cloudflare) "Try again later." else "Set up Cloudflare instead: it does not depend on luck.")
    }

    /**
     * Once it is set up, also by another device, the server does so whatever is chosen here. A restart would not
     * help then, also not while Cloudflare is "unreachable" or still "waiting" for the engine: asking for a new
     * registration settles both or says why not.
     */
    private suspend fun opensMetaAiThroughCloudflare(server: ExitTarget): Boolean {
        val reply = remote.run(server.token, server.codespace, serverScript("status", newId()), COMMAND_LIMIT_SECONDS) {}
        // Without an end it is not the whole answer.
        val answer = reply.values["warp"].takeIf { reply.exitCode != null } ?: return when {
            server.codespace.lowercase() in preferences.getCloudflareReady() -> true
            reply.exitCode == TOO_OLD -> false
            // Two minutes without Internet need a better reason than a lost answer.
            else -> throw Refused(reply.values["error"]?.let { "$it." } ?: reply.error ?: "The server did not answer.")
        }
        when (answer) {
            "ready" -> preferences.addCloudflareReady(server.codespace)
            "off" -> preferences.removeCloudflareReady(server.codespace)
        }
        return answer != "off"
    }

    private suspend fun changeAddress(
        approved: String?,
        prefix: String = "",
        cloudflare: Boolean = !newAddressRestartsServer()
    ) {
        requireTarget(approved)
        val before = readAddress()
        // All this took time. Nobody agreed to a change of another server, and without a VPN nobody starts this one again.
        val server = requireTarget(approved)
        if (!connected.first()) throw Refused(NOT_CONNECTED)
        if (cloudflare) {
            say("${prefix}asking Cloudflare".replaceFirstChar(Char::uppercase))
            command(server, "renew")
        } else {
            say("${prefix}restarting the server. This takes about two minutes".replaceFirstChar(Char::uppercase))
            if (!stopServer(server.codespace, server.token)) throw Refused("GitHub did not accept the restart. Try again later.")
            // The VPN notices the stopped server by itself, starts it and connects again.
            if (withTimeoutOrNull(STOP_LIMIT_MS) { connected.first { !it } } == null) {
                // Nobody knows what became of the restart, so the search must not ask for the next one.
                val now = readAddress()
                _state.update { it.sees(now ?: it.seen) }
                throw Refused(if (now != null && before != null && now.ip != before.ip) "New address: ${describe(now)}."
                    else "GitHub accepted the restart, but the server still runs. Look again in a few minutes.")
            }
        }
        val after = waitForAddress() ?: throw Refused("The server is not back yet. The VPN keeps trying.")
        say(when {
            savedRoute() == ExitRoute.Cloudflare && !after.cloudflare -> withoutCloudflare(after)
            before != null && before.ip == after.ip -> "The address stayed ${describe(after)}."
            else -> "New address: ${describe(after)}."
        })
    }

    private suspend fun waitForAddress(): SeenAddress? {
        withTimeoutOrNull(RETURN_LIMIT_MS) { connected.first { it } } ?: return null
        var seen: SeenAddress? = null
        for (attempt in 1..5) {
            seen = readAddress()
            if (seen != null) break
            pause(2_000L)
        }
        _state.update { it.sees(seen) }
        return seen
    }

    /** Also takes the newest token, if the saved one was changed meanwhile. */
    private fun requireTarget(approved: String?): ExitTarget {
        val now = target() ?: throw Refused("This needs a GitHub token for the active Codespace. Add it in Settings.")
        if (now.codespace != approved) throw Refused(OTHER_SERVER)
        return now
    }

    private suspend fun command(server: ExitTarget, action: String) {
        val script = serverScript(action, newId())
        var error = "The server did not answer."
        // The server says "restarting" and then restarts its Xray, through which this connection may run.
        // Asking again only reads the result, also after a lost answer.
        for (attempt in 1..5) {
            val result = remote.run(server.token, server.codespace, script, COMMAND_LIMIT_SECONDS) {}
            result.values["error"]?.let { throw Refused("$it.") }
            // Anything but a clean end is asked again.
            if (result.values["warp"] == "ready" && result.exitCode == 0) return
            if (result.values["restarting"] == "yes" && "code" !in result.values) {
                error = UNCONFIRMED
                pause(RESTART_MS)
                continue
            }
            if (result.exitCode == TOO_OLD) throw Refused("The server is too old for this. Update it first: Settings, Update all Codespaces.")
            if (error != UNCONFIRMED) error = result.error ?: error
            if (result.httpCode in 400..499) break
            pause(attempt * 3_000L)
        }
        throw Refused(error)
    }

    companion object {
        const val MAX_CHANGES = 3
        private const val RETURN_LIMIT_MS = 240_000L
        private const val RESTART_MS = 8_000L
        // GitHub needs 40-50 s to stop a server, and the VPN up to a minute more to be sure of it.
        private const val STOP_LIMIT_MS = 150_000L
        private const val OTHER_SERVER = "Another Codespace is active now, so nothing was changed."
        private const val NOT_CONNECTED = "The VPN is not connected, so nothing was changed."
        private const val UNCONFIRMED = "The server restarts, but has not confirmed it yet. Try again in a minute."
        private val VERDICTS by lazy { setOf(describe(MetaAiAnswer.Accepted), describe(MetaAiAnswer.Refused)) }
        private const val TOO_OLD = 2
        // Connecting takes about 20 seconds, the command itself less than 10.
        private const val COMMAND_LIMIT_SECONDS = 60

        private fun withoutCloudflare(seen: SeenAddress) =
            "Cloudflare does not answer, so the server uses its own address: ${describe(seen)}."

        internal fun describe(seen: SeenAddress) =
            "${seen.ip} (${listOfNotNull(seen.country, if (seen.cloudflare) "Cloudflare" else "Codespace").joinToString(", ")})"

        internal fun describe(answer: MetaAiAnswer) = when (answer) {
            MetaAiAnswer.Accepted -> "Meta AI opens."
            MetaAiAnswer.Refused -> "Meta AI refuses this address."
            MetaAiAnswer.Unclear -> "Meta AI gave no clear answer. Try again."
            MetaAiAnswer.NoVpn -> "The VPN stopped, so the check stopped as well. Meta AI must not see your own address."
        }

        /** Runs once per [id], detached, so a lost connection neither stops nor repeats it. */
        internal fun serverScript(action: String, id: String): String {
            require(action in setOf("enable", "renew", "status") && id.matches(Regex("[0-9a-f]{8}")))
            return """
                cd "/workspaces/${'$'}(basename "${'$'}{GITHUB_REPOSITORY:-G2rayXCodeLeafy}")" || { echo "error=This Codespace does not contain the G2Ray project"; exit 1; }
                # An older version would open its menu instead.
                grep -q -- '"--warp"' g2ray.sh || exit 2
                out=data/warp-command.$id
                if [ ! -e "${'$'}out" ] && [ ! -e "${'$'}out.done" ]; then
                    umask 077
                    # Newer ones can belong to another device.
                    find data -maxdepth 1 -name 'warp-command.*' -mmin +10 -delete
                    : > "${'$'}out"
                    setsid nohup bash -c 'bash g2ray.sh --warp $action > "${'$'}1" 2>/dev/null </dev/null; echo "code=${'$'}?" >> "${'$'}1"; mv "${'$'}1" "${'$'}1.done"' _ "${'$'}out" >/dev/null 2>&1 </dev/null &
                    first=1
                fi
                for i in ${'$'}(seq 1 45); do
                    [ -e "${'$'}out.done" ] && break
                    # Said at once the first time, before the line goes dead. Whoever asks again waits for the end.
                    [ -n "${'$'}{first:-}" ] && grep -qs '^restarting=yes' "${'$'}out" && { echo "restarting=yes"; exit 0; }
                    sleep 1
                done
                [ -e "${'$'}out.done" ] || { echo "error=The server is still working on it. Try again in a minute"; exit 1; }
                cat "${'$'}out.done"
                exit "${'$'}(sed -n 's/^code=//p' "${'$'}out.done")"
            """.trimIndent() + "\n"
        }

        /** Tied to the VPN: without it, Android would let this app ask with the phone's real address. */
        suspend fun readAddress(context: Context): SeenAddress? = withContext(Dispatchers.IO) {
            val vpn = context.getSystemService(ConnectivityManager::class.java)?.activeVpn() ?: return@withContext null
            val resolver = NetworkDnsResolver(timeoutMs = 2_500)
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
                .socketFactory(vpn.socketFactory)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = resolver.lookup(vpn, hostname)
                })
                .callTimeout(8, TimeUnit.SECONDS).connectTimeout(4, TimeUnit.SECONDS).build()
            try {
                LeakCheck.trace(client)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }
}
