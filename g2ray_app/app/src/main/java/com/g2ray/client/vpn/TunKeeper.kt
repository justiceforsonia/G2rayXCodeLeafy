package com.g2ray.client.vpn

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Holds a second handle on the VPN interface in a small process of its own.
 *
 * Android removes the interface when its last handle closes, and from then on every app uses the
 * phone's real address. The death of our main process used to do exactly that. Android also did not
 * restart the service then: it drops a VPN service whose interface is gone before it plans restarts
 * (measured on Android 16). With this second handle the interface outlives the main process, so
 * traffic waits inside it until the service is back.
 */
internal class TunKeeper(context: Context) {
    private val app = context.applicationContext ?: context
    private val owner = Binder()
    private val lock = Any()
    private var remote: IBinder? = null
    private var bound = false
    private var closing = false

    /** False until the first [hold]. A restarted service must not let go of what an earlier process left here. */
    private var told = false
    private var tun: ParcelFileDescriptor? = null
    private var shape = ""
    private val connected = CompletableDeferred<Unit>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = synchronized(lock) {
            remote = service
            if (told) send()
            if (closing) unbind()
            connected.complete(Unit)
            Unit
        }

        // Android starts the keeper again because of the binding, and then onServiceConnected repeats the handle.
        override fun onServiceDisconnected(name: ComponentName?) = synchronized(lock) { remote = null }
    }

    /**
     * Call before the previous interface is closed. Null means that the VPN really ends.
     * [currentShape] names the settings this interface was opened with.
     */
    fun hold(current: ParcelFileDescriptor?, currentShape: String) = synchronized(lock) {
        if (closing) return@synchronized
        told = true
        tun = current
        shape = currentShape
        bind()
        send()
    }

    /**
     * The interface that a dead process of ours left open, if it was opened with [wantedShape] and
     * Android still routes through it. Opening a new one instead lets traffic out for about a quarter
     * of a second, because Android announces the new interface before its routes.
     */
    suspend fun takeBack(wantedShape: String): ParcelFileDescriptor? {
        synchronized(lock) { if (closing) return null else bind() }
        withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connected.await() } ?: return null
        val left = synchronized(lock) { remote?.let(::ask) } ?: return null
        val name = left.second.takeIf { left.first == wantedShape }?.let(::interfaceName)
        if (name != null && routedByAndroid(name)) return left.second
        runCatching { left.second.close() }
        return null
    }

    private fun bind() {
        if (!bound) bound = runCatching {
            app.bindService(Intent(app, TunKeeperService::class.java), connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
    }

    private fun ask(target: IBinder): Pair<String, ParcelFileDescriptor>? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(TunKeeperService.TOKEN)
            data.writeStrongBinder(owner)
            target.transact(TunKeeperService.TAKE, data, reply, 0)
            reply.readException()
            val left = reply.readString().orEmpty()
            reply.readTypedObject(ParcelFileDescriptor.CREATOR)?.let { left to it }
        } catch (error: Exception) {
            Log.w("G2RayTunKeeper", "nothing taken back: ${error.javaClass.simpleName}")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** The user may have ended the VPN in Android's settings meanwhile. Then the handle is a dead end. */
    @Suppress("DEPRECATION")
    private fun routedByAndroid(name: String): Boolean = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.any {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                cm.getLinkProperties(it)?.interfaceName == name
        }
    }.getOrDefault(false)

    fun close() = synchronized(lock) {
        if (closing) return@synchronized
        tun = null
        send()
        closing = true
        if (remote != null || !told) unbind()
    }

    private fun send() {
        val target = remote ?: return
        val handle = tun?.takeIf { it.fileDescriptor.valid() }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(TunKeeperService.TOKEN)
            data.writeStrongBinder(owner)
            data.writeString(shape)
            data.writeTypedObject(handle, 0)
            target.transact(TunKeeperService.HOLD, data, reply, 0)
            reply.readException()
        } catch (error: Exception) {
            // The keeper process is gone, and its handle with it.
            Log.w("G2RayTunKeeper", "keeper unavailable: ${error.javaClass.simpleName}")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun unbind() {
        if (bound) runCatching { app.unbindService(connection) }
        bound = false
        remote = null
    }

    internal companion object {
        private const val CONNECT_TIMEOUT_MS = 1_500L

        private fun interfaceName(tun: ParcelFileDescriptor): String? =
            runCatching { parseInterfaceName(File("/proc/self/fdinfo/${tun.fd}").readText()) }.getOrNull()

        /** The kernel writes the interface of a tunnel handle there as "iff:" and its name. */
        internal fun parseInterfaceName(fdinfo: String): String? = fdinfo.lineSequence()
            .firstOrNull { it.startsWith("iff:") }?.substringAfter(':')?.trim()?.takeIf(String::isNotEmpty)
    }
}

/** Runs in ":keeper". It only stores the handle and starts the VPN service again; it reads no saved data. */
class TunKeeperService : Service() {
    private val main = Handler(Looper.getMainLooper())

    private val handle = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != HOLD && code != TAKE) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(TOKEN)
            if (getCallingUid() != Process.myUid()) throw SecurityException("Only G2Ray itself")
            val from = data.readStrongBinder()
            if (code == HOLD) {
                hold(from, data.readString().orEmpty(), data.readTypedObject(ParcelFileDescriptor.CREATOR))
                reply?.writeNoException()
            } else synchronized(TunKeeperService) {
                val left = take(from)
                reply?.writeNoException()
                reply?.writeString(heldShape)
                reply?.writeTypedObject(left, 0)
            }
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder = handle

    /** What a dead process left, for its successor. The keeper keeps its own handle until the next [hold]. */
    internal fun take(from: IBinder): ParcelFileDescriptor? = synchronized(TunKeeperService) {
        if (held == null || owner?.isBinderAlive == true) return@synchronized null
        owner = from
        watch(from)
        held
    }

    internal fun hold(from: IBinder, shape: String, tun: ParcelFileDescriptor?) = synchronized(TunKeeperService) {
        // A late goodbye of an old service must not take the interface of the running one.
        if (tun == null && owner !== from && owner?.isBinderAlive == true) return@synchronized
        val previous = held
        val newOwner = tun != null && owner !== from
        held = tun
        heldShape = shape
        owner = from.takeIf { tun != null }
        runCatching { previous?.close() }
        if (newOwner) watch(from)
    }

    private fun watch(from: IBinder) = try {
        from.linkToDeath({ main.post { ownerDied(from) } }, 0)
    } catch (_: android.os.RemoteException) {
        main.post { ownerDied(from) }
        Unit
    }

    private fun ownerDied(from: IBinder) {
        val restart = synchronized(TunKeeperService) {
            if (held == null || owner !== from) return
            nextRestart(SystemClock.elapsedRealtime(), restarts)
        }
        // After too many deaths in a row the interface stays closed to traffic until the user opens the app.
        if (!restart) return
        Log.w("G2RayTunKeeper", "VPN process died; traffic waits while it starts again")
        try {
            ContextCompat.startForegroundService(applicationContext,
                Intent(applicationContext, G2RayVpnService::class.java).setAction(G2RayVpnService.ACTION_RESTORE))
        } catch (error: Exception) {
            Log.w("G2RayTunKeeper", "restart refused: ${error.javaClass.simpleName}")
        }
    }

    companion object {
        internal const val TOKEN = "com.g2ray.client.vpn.TunKeeper"
        internal const val HOLD = IBinder.FIRST_CALL_TRANSACTION
        internal const val TAKE = IBinder.FIRST_CALL_TRANSACTION + 1
        private const val MAX_RESTARTS = 5
        private const val RESTART_WINDOW_MS = 10 * 60_000L

        private var held: ParcelFileDescriptor? = null
        private var heldShape = ""
        private var owner: IBinder? = null
        private val restarts = ArrayDeque<Long>()

        internal fun nextRestart(now: Long, earlier: ArrayDeque<Long>): Boolean {
            while (earlier.isNotEmpty() && now - earlier.first() > RESTART_WINDOW_MS) earlier.removeFirst()
            if (earlier.size >= MAX_RESTARTS) return false
            earlier.addLast(now)
            return true
        }
    }
}
