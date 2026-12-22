package dev.autotune.theatre

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dev.autotune.link.LINK_PORT
import dev.autotune.link.LinkMsg
import dev.autotune.link.Msg
import dev.autotune.link.NSD_TYPE
import dev.autotune.link.PING_SECONDS
import dev.autotune.link.silenceTimeoutMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.resume

/** A TV or PC found on the Wi-Fi. */
class FoundTv(val name: String, internal val info: NsdServiceInfo)

/** The TV or PC answered and refused the code. */
class DeniedException(message: String) : Exception(message)

/** The phone's end of the link: finds TVs and PCs running AutoTune, connects with the code on their screen, sends and receives lines. */
class LinkClient(private val ctx: Context, private val scope: CoroutineScope) {
    private val nsd: NsdManager? = ctx.getSystemService(NsdManager::class.java)
    private val _found = MutableStateFlow<List<FoundTv>>(emptyList())
    val found: StateFlow<List<FoundTv>> = _found
    private val _incoming = MutableSharedFlow<LinkMsg>(extraBufferCapacity = 64)
    val incoming: SharedFlow<LinkMsg> = _incoming
    private val _open = MutableStateFlow(false)
    /** True while connected and paired. */
    val open: StateFlow<Boolean> = _open
    /** The paired TV or PC answers pings (2.31), so a silent link is taken as gone. */
    @Volatile var answersPings: Boolean = false; private set

    private var socket: Socket? = null
    private var out: PrintWriter? = null
    /** Where the last pairing reached it, so it can be found again without searching (2.25). */
    @Volatile var lastHost: String? = null; private set
    @Volatile var lastPort: Int = LINK_PORT; private set
    private var discovery: NsdManager.DiscoveryListener? = null
    /** Who is looking: the page and a reconnect may both be; the search stops with the last of them (3.0). */
    private var lookers = 0
    /** The connection being opened, so it can be given up at once ([abort]). */
    @Volatile private var opening: Socket? = null
    /** The TV or PC ended the last link itself: another phone paired with it (3.0). */
    @Volatile var replaced: Boolean = false; private set

    /** Looks for TVs and PCs until [stopDiscovery]; every call needs one. */
    @Synchronized
    fun discover() {
        lookers++
        if (discovery != null || nsd == null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) { if (discovery === this) discovery = null }
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
            override fun onServiceFound(i: NsdServiceInfo) {
                if (discovery !== this) return
                val name = i.serviceName.removePrefix("AutoTune on ")
                _found.update { list -> list.filter { it.info.serviceName != i.serviceName } + FoundTv(name, i) }
            }
            override fun onServiceLost(i: NsdServiceInfo) {
                _found.update { list -> list.filter { it.info.serviceName != i.serviceName } }
            }
        }
        discovery = l
        if (runCatching { nsd!!.discoverServices(NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }.isFailure) discovery = null
    }

    @Synchronized
    fun stopDiscovery() {
        if (lookers > 0) lookers--
        if (lookers > 0) return
        discovery?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        discovery = null
        // what was found is only true while looking: a TV switched off since would still be offered
        _found.value = emptyList()
    }

    /** Gives up the connection being opened, if any. */
    fun abort() { opening?.let { runCatching { it.close() } } }

    @Suppress("DEPRECATION")
    private suspend fun resolve(tv: FoundTv): Pair<String, Int> = withTimeoutOrNull(8000) {
        suspendCancellableCoroutine { cont ->
            nsd?.resolveService(tv.info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) { if (cont.isActive) cont.resume("" to 0) }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    if (cont.isActive) cont.resume((i.host?.hostAddress ?: "") to i.port)
                }
            }) ?: cont.resume("" to 0)
        }
    } ?: ("" to 0)

    /** Connects to [tv] and pairs with [code]. Returns its welcome; throws with the reason in words. */
    suspend fun connect(tv: FoundTv, code: String, phone: String): LinkMsg {
        val (host, port) = resolve(tv)
        if (host.isEmpty()) error("It did not answer. Check it is on the same Wi-Fi.")
        return connect(host, port, code, phone)
    }

    suspend fun connect(host: String, port: Int = LINK_PORT, code: String, phone: String): LinkMsg = withContext(Dispatchers.IO) {
        close()
        replaced = false
        val s = Socket()
        opening = s
        var reached = false
        try {
            s.connect(InetSocketAddress(host, port), 5000)
            reached = true
            s.keepAlive = true
            s.soTimeout = 0
            val w = PrintWriter(s.getOutputStream().bufferedWriter(), true)
            val r = BufferedReader(InputStreamReader(s.getInputStream()))
            // the hello says how often this phone pings, so a TV or PC from 2.31 can drop it once it falls silent
            w.println(Msg.hello(code, phone, PING_SECONDS).encode())
            s.soTimeout = 6000
            val first = LinkMsg.parse(r.readLine() ?: error("It closed the connection.")) ?: error("It sent something unexpected.")
            s.soTimeout = 0
            if (first.type == Msg.DENIED) throw DeniedException(first["reason"] ?: "It refused the code.")
            if (first.type != Msg.WELCOME) error("It sent something unexpected.")
            // one that answers pings hears from us every PING_SECONDS: nothing for a few of them means it has gone
            // (an older TV or PC never answers, so silence there means nothing)
            val pongs = Msg.CAP_PONG in Msg.caps(first)
            answersPings = pongs
            if (pongs) s.soTimeout = silenceTimeoutMs(PING_SECONDS)
            socket = s; out = w
            lastHost = host; lastPort = port
            _open.value = true
            scope.launch(Dispatchers.IO) {
                try {
                    while (true) {
                        val line = r.readLine() ?: break
                        // the TV or PC says goodbye only when another phone takes over
                        if (LinkMsg.parse(line)?.type == Msg.BYE) { if (socket === s) replaced = true; break }
                        LinkMsg.parse(line)?.takeIf { it.type != Msg.PONG }?.let { _incoming.emit(it) }
                    }
                } catch (_: Exception) {
                } finally {
                    if (socket === s) { _open.value = false; socket = null; out = null }
                    runCatching { s.close() }
                }
            }
            first
        } catch (e: Exception) {
            runCatching { s.close() }
            if (e is java.net.SocketTimeoutException) error(if (reached) "It is slow to answer. Wait a minute, then try again." else "It did not answer.")
            if (e is java.io.IOException) error("Could not reach it (${e.message ?: "no answer"}).")
            throw e
        } finally {
            if (opening === s) opening = null
        }
    }

    /** One background writer, so messages go out in order and never from the main thread. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Queues [m]; false when no link is open (nothing is sent). A line that then fails to go out closes the link. */
    fun send(m: LinkMsg): Boolean {
        val w = out ?: return false
        val s = socket
        writer.execute {
            runCatching { w.println(m.encode()) }
            // a line that could not go out means the link has gone: closing ends the reader, which says so
            if (w.checkError()) runCatching { s?.close() }
        }
        return true
    }

    fun close() {
        val s = socket; val w = out
        socket = null; out = null
        _open.value = false
        if (s != null) writer.execute { runCatching { w?.println(Msg.bye().encode()) }; runCatching { s.close() } }
    }
}
