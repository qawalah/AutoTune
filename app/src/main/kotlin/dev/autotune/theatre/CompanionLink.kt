package dev.autotune.theatre

import android.content.Context
import android.os.Build
import dev.autotune.audio.AutoTuneWidgets
import dev.autotune.link.LinkMsg
import dev.autotune.link.Msg
import dev.autotune.Companion
import dev.autotune.CompanionMatch
import dev.autotune.companionMatch
import dev.autotune.companionsFrom
import dev.autotune.companionsText
import dev.autotune.migrateCompanions
import dev.autotune.reconnectDelayMs
import dev.autotune.withCompanion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The phone's link to AutoTune on a TV or PC, for the whole app (2.25; owner: "the app disconnects quickly from the
 * companion, I want it persistent"). Before, the link lived and died with the home-theatre page's view model, sent
 * nothing while idle, and once the phone slept or the Wi-Fi blinked it stayed down until paired again.
 *
 * Now: one link outlives every screen; a keep-alive goes out every [PING_MS] (TCP keep-alive too), so a dead link is
 * noticed; the TV or PC, its address and its code are remembered, and a link that drops (not by Disconnect) is tried
 * again by itself ([reconnectDelayMs]); the page and the widget reconnect on demand ([reach]).
 *
 * 3.0: every TV and PC is remembered on its own, and every try names the one it is for: the phone never looks for,
 * connects to, or sends an EQ meant for, another.
 */
object CompanionLink {
    private const val PING_MS = dev.autotune.link.PING_SECONDS * 1000L
    /** One connect at a time (2.31): the page, the retry loop and the widget each connect, and a connect closes the link first. */
    private val connecting = Mutex()
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var link: LinkClient
        private set

    /** The paired TV's or PC's name and its welcome, the latest pairing first; null while none is paired. */
    private val _welcome = MutableStateFlow<Pair<String, LinkMsg>?>(null)
    val welcome: StateFlow<Pair<String, LinkMsg>?> = _welcome
    private val _reconnecting = MutableStateFlow(false)
    /** True while a dropped link is being tried again. */
    val reconnecting: StateFlow<Boolean> = _reconnecting

    private val _known = MutableStateFlow<List<Companion>>(emptyList())
    /** Every TV and PC paired with this phone, the last paired first (3.0; one was remembered before). */
    val known: StateFlow<List<Companion>> = _known
    private val _notice = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Why a link ended or stopped being tried, in words for the page. */
    val notice: SharedFlow<String> = _notice

    /** The one whose dropped link is tried again; null after Disconnect or while another is being connected. */
    @Volatile private var wanted: String? = null
    /** Disconnect was pressed: opening the page does not connect by itself until something is connected again. */
    @Volatile var stayOff = false; private set
    private var pinger: Job? = null
    private var retry: Job? = null

    private val prefs get() = prefs(app)
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("autotune_prefs", Context.MODE_PRIVATE)

    @Synchronized
    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        _known.value = companions(app)
        link = LinkClient(app, scope)
        scope.launch {
            link.open.collect { open ->
                pinger?.cancel()
                if (open) pinger = scope.launch { while (true) { delay(PING_MS); link.send(Msg.ping()) } }
                else if (!link.open.value) {
                    val was = _welcome.value?.first
                    _welcome.value = null
                    if (link.replaced) {
                        // two phones each reconnecting would throw the other off for ever
                        wanted = null
                        _notice.tryEmit("Another phone connected to ${was ?: "it"}.")
                    } else wanted?.let(::retryLater)
                }
                AutoTuneWidgets.update(app)
            }
        }
        // the TV's EQ state, kept for the widget (it shows it with the app closed)
        scope.launch {
            link.incoming.collect { m ->
                if (m.type == Msg.EQ_STATE) _welcome.value?.first?.let { n -> update(n) { it.copy(eqOn = m["on"] == "1") } }
            }
        }
    }

    val open: Boolean get() = ::link.isInitialized && link.open.value

    // ---- what is remembered of each

    /** The companions from the settings; a phone from before 3.0 has its one, and the codes of others, brought over. */
    @Synchronized
    fun companions(ctx: Context): List<Companion> {
        val p = prefs(ctx)
        p.getString(PREF_ALL, null)?.let { return companionsFrom(it) }
        val last = p.getString("companionName", null)?.let { n ->
            Companion(
                n, p.getString("companionCode", null).orEmpty(), p.getString("companionKind", null)?.let { it == Msg.KIND_PC }, p.getString("companionHost", null),
                p.getInt("companionPort", 0), null, p.getBoolean("companionEqOn", false), p.getString("companionBase", null),
                p.getString("companionSpeakers", null), p.getString("companionBaseTest", null)?.ifBlank { null },
            )
        }
        val codes = p.all.filterKeys { it.startsWith("tvCode_") }.mapNotNull { (k, v) -> (v as? String)?.let { k.removePrefix("tvCode_") to it } }.toMap()
        return migrateCompanions(last, codes).also { p.edit().putString(PREF_ALL, companionsText(it)).apply() }
    }

    /** The last paired: the one the widget plays to. */
    fun last(ctx: Context): Companion? = companions(ctx).firstOrNull()

    fun find(name: String?): Companion? = _known.value.firstOrNull { it.isNamed(name) }

    @Synchronized
    private fun store(all: List<Companion>) {
        prefs.edit().putString(PREF_ALL, companionsText(all)).apply()
        _known.value = all
        AutoTuneWidgets.update(app)
    }

    /** Changes what is remembered of [name]; nothing when it is not known. */
    @Synchronized
    fun update(name: String, change: (Companion) -> Companion) {
        val all = _known.value
        val now = all.map { if (it.isNamed(name)) change(it) else it }
        if (now != all) store(now)
    }

    /** Forgets [name]: its code and EQ go, and it is no longer looked for. Its home theatres stay. */
    fun forget(name: String) {
        if (_welcome.value?.first.equals(name, true) || wanted.equals(name, true)) disconnect()
        store(_known.value.filter { !it.isNamed(name) })
    }

    // ---- connecting

    private fun phoneName() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    /** Pairs with a TV or PC found on the Wi-Fi; remembers it. Anything being tried by itself gives way. */
    suspend fun connect(tv: FoundTv, code: String): LinkMsg {
        stopTrying()
        return connecting.withLock { paired(opened { link.connect(tv, code, phoneName()) }, tv.name, tv.name, code, null) }
    }

    /** Pairs with a TV or PC by its address; remembers it. */
    suspend fun connect(host: String, port: Int, code: String): LinkMsg {
        stopTrying()
        return connecting.withLock { paired(opened { link.connect(host, port, code, phoneName()) }, host, null, code, null) }
    }

    /** Opens a link; given up half way, it is closed again, never left open with nobody knowing. */
    private suspend fun opened(how: suspend () -> LinkMsg): LinkMsg =
        try { how() } catch (e: CancellationException) { link.close(); throw e }

    private fun paired(w: LinkMsg, name: String, service: String?, code: String, expected: Companion?): LinkMsg {
        val tvName = w["name"]?.takeIf { it.isNotBlank() } ?: expected?.name ?: name
        val pc = w["kind"] == Msg.KIND_PC
        val match = expected?.let { companionMatch(it, tvName, pc, _known.value) }
        if (match == CompanionMatch.OTHER) { link.close(); error("Another device answered.") }
        val was = find(tvName) ?: expected
        // renamed on the TV or PC: its home theatres follow
        if (match == CompanionMatch.RENAMED) runCatching {
            TheatreTests.list(app.filesDir).filter { it.owner.equals(expected.name, true) }.forEach { TheatreTests.save(app.filesDir, it.forDevice(tvName)) }
        }
        store(withCompanion(
            _known.value,
            (was ?: Companion(tvName)).copy(
                name = tvName, code = code, pc = pc, host = link.lastHost, port = link.lastPort,
                service = service ?: was?.service.takeIf { match != CompanionMatch.RENAMED }, eqOn = w["eq"] == "1",
            ),
            expected?.name,
        ))
        wanted = tvName
        stayOff = false
        retry?.cancel(); _reconnecting.value = false
        _welcome.value = tvName to w
        AutoTuneWidgets.update(app)
        return w
    }

    /** How a try to reach a remembered one ended. */
    enum class Reach { OK, NOT_FOUND, DENIED, UNKNOWN }

    /**
     * Connects to the remembered [name], and to no other: at its last address, else by its name on the Wi-Fi (its address
     * may have changed). A link to another one is closed for it.
     */
    suspend fun reach(name: String): Reach = connecting.withLock {
        val c = find(name) ?: return@withLock Reach.UNKNOWN
        if (open) {
            if (c.isNamed(_welcome.value?.first)) return@withLock Reach.OK
            // the other one's drop must not bring it back
            wanted = null
        }
        if (c.code.isEmpty()) return@withLock Reach.DENIED
        if (c.host != null) try {
            paired(opened { link.connect(c.host, c.port.takeIf { it > 0 } ?: dev.autotune.link.LINK_PORT, c.code, phoneName()) }, c.name, null, c.code, c)
            return@withLock Reach.OK
        } catch (e: CancellationException) {
            throw e
        } catch (_: DeniedException) {
            // another device may have the address now: do not send it this code again
            update(c.name) { it.copy(host = null) }
        } catch (_: Exception) {
        }
        // not there any more: look for it by name for a few seconds
        link.discover()
        try {
            val tv = withTimeoutOrNull(6_000) { link.found.first { l -> l.any { c.isFoundAs(it.name) } } }?.firstOrNull { c.isFoundAs(it.name) } ?: return@withLock Reach.NOT_FOUND
            paired(opened { link.connect(tv, c.code, phoneName()) }, tv.name, tv.name, c.code, c)
            Reach.OK
        } catch (e: CancellationException) {
            throw e
        } catch (_: DeniedException) {
            // sending the same code again only uses up its guesses: it is asked for once
            update(c.name) { it.copy(code = "") }
            Reach.DENIED
        } catch (_: Exception) {
            Reach.NOT_FOUND
        } finally { link.stopDiscovery() }
    }

    private fun retryLater(name: String) {
        if (retry?.isActive == true) return
        retry = scope.launch {
            _reconnecting.value = true
            val start = System.currentTimeMillis()
            var attempt = 0
            try {
                while (wanted == name && !open) {
                    val wait = reconnectDelayMs(attempt, System.currentTimeMillis() - start) ?: break
                    delay(wait)
                    if (wanted != name) break
                    when (reach(name)) {
                        Reach.NOT_FOUND -> attempt++
                        Reach.DENIED -> { wanted = null; _notice.tryEmit(codeChanged(name)) }
                        else -> break
                    }
                }
            } finally { _reconnecting.value = false }
        }
    }

    fun codeChanged(name: String) = "$name has a new code: enter the one on its screen."

    /** Stops whatever is being tried, by itself or for the page. */
    fun stopTrying() {
        wanted = null
        retry?.cancel()
        _reconnecting.value = false
        if (::link.isInitialized) link.abort()
    }

    /** Closes the link to make way for another TV or PC. */
    fun release() {
        stopTrying()
        if (::link.isInitialized) link.close()
        _welcome.value = null
    }

    /** Disconnect: closes the link and stops trying again. The TV or PC stays remembered for the widget. */
    fun disconnect() {
        release()
        stayOff = true
        AutoTuneWidgets.update(app)
    }

    private const val PREF_ALL = "companions"
    /** The flavour, the same on every TV and PC. */
    const val PREF_FLAVOUR = "companionFlavour"
}
