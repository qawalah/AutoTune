package dev.autotune.theatre

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import dev.autotune.Companion
import dev.autotune.Flavour
import dev.autotune.audio.AutoTuneWidgets
import dev.autotune.companionChain
import dev.autotune.dsp.Speaker
import dev.autotune.filtersFrom
import dev.autotune.link.Msg
import dev.autotune.nextFlavour
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Companion widget's keys (2.25; owner: "companion options should be in a widget for quick access"), run in the
 * background without opening the app: the EQ on the TV or PC on or off, and the next flavour. Each connects to the
 * last paired TV or PC first when needed ([CompanionLink.reach]); the EQ sent is the last one sent to that
 * device, never another's, with the flavour on top.
 */
object CompanionActions {
    const val ACTION_EQ = "dev.autotune.action.COMPANION_EQ"
    const val ACTION_FLAVOUR = "dev.autotune.action.COMPANION_FLAVOUR"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun handles(action: String?) = action == ACTION_EQ || action == ACTION_FLAVOUR

    fun handle(ctx: Context, intent: Intent, done: BroadcastReceiver.PendingResult) {
        val app = ctx.applicationContext
        CompanionLink.init(app)
        val prefs = app.getSharedPreferences("autotune_prefs", Context.MODE_PRIVATE)
        scope.launch {
            val c = CompanionLink.last(app)
            val msg = if (c == null) "Connect to a TV or PC in AutoTune first" else try {
                when (intent.action) {
                    ACTION_FLAVOUR -> {
                        val f = nextFlavour(Flavour.of(prefs.getString(CompanionLink.PREF_FLAVOUR, null)))
                        prefs.edit().putString(CompanionLink.PREF_FLAVOUR, f.name).apply()
                        // while the EQ plays there, the new flavour goes at once
                        if (c.eqOn) send(c, f)
                        f.title
                    }
                    else -> if (c.eqOn) {
                        if (reach(c) && CompanionLink.link.send(Msg.eqOff())) { CompanionLink.update(c.name) { it.copy(eqOn = false) }; "EQ off" }
                        else unreachable(c)
                    } else send(c, Flavour.of(prefs.getString(CompanionLink.PREF_FLAVOUR, null)))
                }
            } catch (e: Exception) {
                e.message ?: "Could not reach it"
            }
            AutoTuneWidgets.update(app)
            withContext(Dispatchers.Main) { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show() }
            done.finish()
        }
    }

    private suspend fun reach(c: Companion) = CompanionLink.reach(c.name) == CompanionLink.Reach.OK

    /** Sends [c]'s own EQ with [flavour] on top; the message for the toast. */
    private suspend fun send(c: Companion, flavour: Flavour): String {
        val base = filtersFrom(c.base)
        if (base.isEmpty()) return "No EQ for ${c.name} yet: test the EQ in AutoTune first"
        val speakers = c.speakers.orEmpty().split(',').mapNotNull { Speaker.of(it) }.ifEmpty { listOf(Speaker.FL, Speaker.FR) }
        if (!reach(c)) return unreachable(c)
        val chain = companionChain(base, flavour)
        if (!CompanionLink.link.send(Msg.eq(speakers.associateWith { chain }))) return unreachable(c)
        CompanionLink.update(c.name) { it.copy(eqOn = true) }
        return "EQ on" + if (flavour != Flavour.NONE) " · ${flavour.title}" else ""
    }

    /**
     * Why it did not answer, plainly. A TV is reachable only while AutoTune is open on its screen (its link lives in the
     * TV screen, not in a background service); a PC stays reachable from its tray.
     */
    private fun unreachable(c: Companion): String =
        if (c.pc == true) "${c.name} did not answer: open AutoTune on the PC"
        else "${c.name} did not answer: AutoTune must be open on the TV"
}
