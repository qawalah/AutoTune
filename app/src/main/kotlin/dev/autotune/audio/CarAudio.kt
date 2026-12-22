package dev.autotune.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.audiofx.AudioEffect
import android.net.Uri
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * Android Auto and the players' own audio sessions (3.0).
 *
 * The EQ normally sits on the phone's output mix (session 0). Android places that effect on the outputs of the phone's
 * ordinary media devices only. Android Auto takes the music through an audio policy of its own, on another output, so
 * the effect never touched it. An effect on a player's session goes wherever that player's sound goes. While Android
 * Auto is connected the EQ therefore moves to the sessions known here, and off the output mix ([dev.autotune.eqTargets]).
 *
 * A session is known when the player announces it (most music apps do), or, with the DUMP permission given once from a
 * computer, from the audio service's own list. AutoTune's test sounds are added by [own].
 */
object CarAudio {
    data class Live(val connected: Boolean = false, val players: Int = 0, val names: List<String> = emptyList(), val sees: Boolean = false)
    val live = kotlinx.coroutines.flow.MutableStateFlow(Live())

    private const val AUTHORITY = "androidx.car.app.connection"
    private const val ACTION_CHANGED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
    private const val STATE = "CarConnectionState"
    private const val PROJECTION = 2

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "autotune-car").apply { isDaemon = true } }
    /** Sessions players announced, with the player's package. */
    private val announced = LinkedHashMap<Int, String>()
    private var listed: Set<Int> = emptySet()
    private val owned = LinkedHashSet<Int>()
    private var connected = false

    fun canSeeAll(ctx: Context): Boolean = ctx.checkSelfPermission(android.Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED

    /** AutoTune's own sound is starting: what is measured gets the EQ the same way the music does. */
    fun own(session: Int) { synchronized(this) { owned += session }; push() }
    fun ownDone(session: Int) { synchronized(this) { owned -= session }; push() }

    @Synchronized
    private fun push() {
        SystemEq.setSessions(connected, announced.keys + listed + owned)
    }

    private fun publish(ctx: Context) {
        push()
        val (players, pkgs) = synchronized(this) { (announced.keys + listed).size to announced.values.toSet() }
        val pm = ctx.packageManager
        val names = pkgs.mapNotNull { p -> runCatching { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() }.getOrNull() }
        live.value = Live(connected, players, names, canSeeAll(ctx))
    }

    /** Asks Android Auto whether it is connected (off the main thread; the answer comes from another app). */
    private fun projecting(ctx: Context): Boolean = runCatching {
        ctx.contentResolver.query(Uri.Builder().scheme("content").authority(AUTHORITY).build(), arrayOf(STATE), null, null, null)?.use { c ->
            val i = c.getColumnIndex(STATE)
            i >= 0 && c.moveToNext() && c.getInt(i) == PROJECTION
        }
    }.getOrNull() ?: LoudEq.carMode(ctx)

    /** Looks again at the car and, with the permission, at who is playing. [reason] goes to the diagnostics. */
    fun refresh(ctx: Context, reason: String) {
        val app = ctx.applicationContext
        io.execute {
            val now = projecting(app)
            val seen = if (now && canSeeAll(app)) runCatching {
                val p = ProcessBuilder("dumpsys", "audio").redirectErrorStream(true).start()
                p.inputStream.bufferedReader().use { r -> dev.autotune.playingSessions(r.lineSequence(), android.os.Process.myUid()) }
            }.getOrDefault(emptySet()) else emptySet()
            val changed = synchronized(this) {
                val c = connected != now || listed != seen
                connected = now; listed = seen; c
            }
            publish(app)
            if (changed) dev.autotune.Diag.log(app, "android_auto", mapOf("reason" to reason, "connected" to now, "announced" to synchronized(this) { announced.values.toSet().sorted() }, "listed" to seen.size))
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            when (i.action) {
                ACTION_CHANGED -> { refresh(ctx, "car"); return }
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION, AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    val id = i.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0)
                    if (id <= 0) return
                    synchronized(this@CarAudio) {
                        if (i.action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) announced[id] = i.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME).orEmpty()
                        else announced.remove(id)
                    }
                    publish(ctx)
                }
            }
        }
    }
    private var watching = false

    /** While the EQ's service runs: the car coming and going, and players opening and closing their sessions. */
    fun start(ctx: Context) {
        if (watching) return
        watching = true
        ContextCompat.registerReceiver(
            ctx.applicationContext, receiver,
            IntentFilter(ACTION_CHANGED).apply {
                addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        refresh(ctx, "start")
    }
}
