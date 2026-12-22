@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.autotune.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.autotune.BuildConfig
import dev.autotune.Source
import dev.autotune.ThemeMode
import dev.autotune.TuneViewModel
import dev.autotune.UiState

// ------------------------------------------------------------------ setup

/** The Settings tab: how much the app shows, the mic, defaults, the EQ, files, AI, diagnostics and the look. */
private const val ABOUT_TV_HERE =
    "Opens the screen AutoTune shows on a TV, so a tablet or a second phone can stand in for the TV. It shows a code; " +
        "on the other phone, open Tune, pick Home theatre or soundbar, say AutoTune is installed, and enter it.\n\n" +
        "It plays the test sounds on this device's own speakers, so left and right only (with a USB-C to HDMI adapter into a " +
        "receiver it may offer 5.1 or 7.1). \"Use the EQ on the TV\" sets the EQ on this device's sound. Back returns here."

@Composable
fun SettingsTab(s: UiState, ai: dev.autotune.AiUi, vm: TuneViewModel, pick: Pickers, go: (Tab) -> Unit = {}) {
    run {
        ScreenTitle("Settings")
        Group("Mode", divider = false, info = "Simple keeps each screen to the essentials and the main choices. Advanced adds the explanations, extra checks and every option. The switch at the top of each screen changes the same setting.") {
            DropSelect(
                // the deck is titled Mode; the drop-down needs no second "Mode" (2.32)
                listOf("Simple", "Advanced"), if (s.advanced) 1 else 0, { vm.setAdvanced(it == 1) },
                details = listOf("Less text, the main choices (default)", "Every option and explanation"),
            )
        }
        Group("Microphone", divider = false, info = "The calibration file removes the microphone's own frequency response from the measurement. For a UMIK-1 use the file for your serial number from miniDSP (a .txt file). Without it, results include the mic's own response (small for a UMIK-1, but not zero).") {
            StatusLine(true, if (s.phoneMic) "Phone microphone (plug in a USB mic for better accuracy)" else "USB microphone: ${s.micName}")
            StatusLine(s.hasPermission, if (s.hasPermission) "Microphone access allowed" else "Microphone access needed")
            // the phone's own mic has no file to load: no warning for it (2.32)
            dev.autotune.calibrationLine(s.phoneMic, s.calibrationName, s.calibrationInfo)?.let { (ok, line) -> StatusLine(ok, line) }
            Actions {
                if (!s.hasPermission) TextAction("Allow microphone", pick.permission, icon = Ic.MIC)
                TextAction(if (s.calibrationName == null) "Import calibration" else "Replace calibration", pick.calibration, icon = Ic.FILE)
                if (s.calibrationName != null) TextAction("Remove", vm::removeCalibration, danger = true, icon = Ic.TRASH)
            }
        }

        Group("EQ files", info = "Save or share an EQ as files for other equipment: ParametricEQ.txt for Poweramp and Equalizer APO, GraphicEQ.txt for Wavelet, and the test's report and measurements. In Advanced you can also choose the folder Save uses; Share always goes through the share sheet.") {
            Actions { TextAction("Export EQ files", { go(Tab.EXPORT) }, icon = Ic.EXPORT, opens = true) }
            if (isAdvanced()) {
                StatusLine(true, "Saved to " + (s.exportFolder ?: "Downloads/AutoTune"))
                Actions {
                    TextAction(if (s.exportFolder == null) "Choose a folder" else "Choose another folder", pick.exportFolder, icon = Ic.FILE)
                    if (s.exportFolder != null) TextAction("Use Downloads", { vm.setExportFolder(null) }, icon = Ic.UNDO)
                }
            }
        }

        if (isAdvanced()) Group("Defaults for new tests", info = "What the Set up step starts with. You can still change each one there, and the target and taste later on any result.") {
            val targets = dev.autotune.dsp.Target.ALL
            // unset is its own entry: Set up then follows the equipment (3.0: it showed "Car")
            val tIdx = targets.indexOfFirst { it.name == s.defTarget } + 1
            val spots = listOf(0, 1, 3, 5)
            val gates = listOf(0, 80, 200, 400, 600)
            fun set(t: String? = s.defTarget, b: Double = s.defBassDb, tr: Double = s.defTrebleDb, sp: Int = s.defSpots, g: Int = s.defGateMs) = vm.setDefaults(t, b, tr, sp, g)
            DropSelect(
                listOf("By equipment") + targets.map { it.name }, tIdx, { set(t = targets.getOrNull(it - 1)?.name) }, label = "Target curve",
                icons = listOf(Ic.TUNE) + targets.map { kindIcon(dev.autotune.targetKind(it)) },
                details = listOf("Harman-style in a car, the room curve elsewhere") + targets.map { targetDetail(it) },
            )
            DropSelect(BASS_STEPS.map(::db), BASS_STEPS.indexOf(s.defBassDb).let { if (it < 0) 1 else it }, { set(b = BASS_STEPS[it]) }, label = "Bass to taste", icon = Ic.BASS)
            DropSelect(TREBLE_STEPS.map(::db), TREBLE_STEPS.indexOf(s.defTrebleDb).let { if (it < 0) 3 else it }, { set(tr = TREBLE_STEPS[it]) }, label = "Treble to taste", icon = Ic.TREBLE)
            DropSelect(
                listOf("Automatic (3 in a car, 1 in a room)", "1 spot", "3 spots", "5 spots"), spots.indexOf(s.defSpots).coerceAtLeast(0),
                { set(sp = spots[it]) }, label = "Mic spots per reading", icon = Ic.MIC,
            )
            DropSelect(
                listOf("Automatic (80 ms in a car, 400 ms in a room)", "80 ms", "200 ms", "400 ms", "600 ms"), gates.indexOf(s.defGateMs).coerceAtLeast(0),
                { set(g = gates[it]) }, label = "Analysis window",
            )
        }

        if (isAdvanced()) Group(
            "AutoTune EQ", info = "What Android allows, and what AutoTune does about it:\n\n" +
                "• Range: about -30 to +15 dB per band. Not a real limit.\n" +
                "• Bands: Android's effect works on fixed bands. 31 bands (1/3 octave) is the default; 61 bands (1/6 octave) follows narrow cuts more closely but asks more of the phone. The suggestion is fitted to what the bands can do.\n" +
                "• Headroom: digital audio cannot go above full scale, so boosts need a preamp. Choose how on the EQ tab.\n" +
                "• Reach: the EQ works on what this phone plays. on Android Auto it goes on each music app by itself (see the EQ tab). Some apps with their own audio path and some car systems can still take the sound past it; the EQ check tells you.\n" +
                "• Samsung: apps cannot switch Samsung's own Equalizer, Adapt Sound or Dolby Atmos. Turn those off so they do not stack.",
        ) {
            DropSelect(
                listOf("31 bands (1/3 octave)", "61 bands (1/6 octave)"), if (s.systemEqFine) 1 else 0, { vm.setSystemEqFine(it == 1) },
                label = "Band resolution", icon = Ic.EQ,
                details = listOf("Tested; light on the phone", "Finer narrow cuts; more work for the phone. Measure again after switching"),
            )
        }

        // in both modes, so the AI review on a test's results can be set up from Simple too (2.32)
        Group("AI assistant", info = "Claude (Anthropic) or Gemini (Google) reviews a test on request: what limits the result, what to check, what to do next, and optional EQ changes that the app holds to its own limits. It needs your own API key for the one you pick; each review costs a few cents on that key's account. ${aiPrivacy(ai.provider)}") {
            AiKeySetup(ai, vm)
        }

        // Send is in both modes, so a Simple user with a problem can send it; Advanced adds the rest (2.32)
        Group("Diagnostics", info = "A record of every measurement (levels, the EQ in effect, how it was applied, warnings), every EQ change and every failure, plus the last recordings. Send it when something sounds wrong, so the cause can be found. It stays on this phone until you share it.") {
            var askClear by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
            if (isAdvanced()) SwitchRow("Keep the last 12 recordings", s.keepRecordings, vm::setKeepRecordings)
            Actions {
                if (isAdvanced()) TextAction("Save diagnostics", vm::saveDiagnostics, icon = Ic.SAVE)
                TextAction("Send diagnostics", vm::shareDiagnostics, icon = Ic.DIAG)
                if (isAdvanced()) TextAction("Clear", { askClear = true }, danger = true, icon = Ic.TRASH)
            }
            if (askClear) androidx.compose.material3.AlertDialog(
                onDismissRequest = { askClear = false },
                title = { Text("Clear the diagnostics?") },
                text = { Text("The record of measurements and the last recordings are deleted. Your tests and EQs stay.") },
                confirmButton = { DialogKey("Clear", { askClear = false; vm.clearDiagnostics() }, danger = true) },
                dismissButton = { DialogKey("Keep", { askClear = false }) },
            )
            s.diagSaved?.let { Muted(it) }
        }

        // the TV's screen on a phone or tablet, to try the home-theatre link without a TV
        if (isAdvanced()) Group("TV screen", info = ABOUT_TV_HERE) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Actions {
                TextAction("Use this device as the TV", { ctx.startActivity(android.content.Intent(ctx, dev.autotune.tv.TvActivity::class.java)) }, icon = Ic.HOME, opens = true)
            }
        }

        Group("Appearance", info = "Keep the interface quiet and readable. Every look is after Braun: warm neutrals, graphite controls and one restrained accent.") {
            DropSelect(
                Look.entries.map { it.title }, Look.entries.indexOf(s.look), { vm.setLook(Look.entries[it]) }, label = "Look",
                details = Look.entries.map { it.detail }, icon = Ic.EQ,
            )
            val accents = dev.autotune.Accent.entries
            DropSelect(
                accents.map { it.title }, accents.indexOf(s.accent), { vm.setAccent(accents[it]) }, label = "Accent", icon = Ic.POWER,
                details = accents.map { if (it == dev.autotune.Accent.LOOK) "The look's own colour" else null },
                info = "The accent marks what is live or what you act on: the Tune record, the needle, the pilot light and the EQ.",
            )
            DropSelect(ThemeMode.entries.map { it.title }, ThemeMode.entries.indexOf(s.themeMode), { vm.setThemeMode(ThemeMode.entries[it]) }, label = "Light or dark")
        }

        if (isAdvanced()) PaletteEditor(s.palette, s.look.palette, vm, paletteInkNote(s.look, isNight(s.themeMode), s.palette))

        if (isAdvanced()) Group("Target curves", info = "A curve file is a text or CSV file with one “frequency, dB” pair per line, covering about 20 Hz to 20 kHz, for example a house curve you like. You can also tune a system until it sounds right and use “Keep this sound as a target” on the test's results.") {
            Actions { TextAction("Import a curve file", pick.curve, icon = Ic.FILE) }
            if (s.customTargets.isEmpty()) Muted("No saved curves yet.")
            s.customTargets.forEach { n ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(n, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    TextAction("Delete", { vm.deleteTarget(n) }, danger = true, icon = Ic.TRASH)
                }
            }
            s.status?.let { Muted(it) }
        }

        Group("About", info = "Measure, correct and re-measure car and home audio with a USB microphone. Nothing here is verified on every phone: the AutoTune EQ in particular depends on the phone and Android version, and Samsung's own sound settings can't be controlled by apps.") {
            Text("AutoTune ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleSmall, fontFamily = AtFigures)
            Muted("Type set in Inter, licensed under the SIL Open Font License 1.1.")
            Actions { TextAction("Replay the tutorial", vm::replayTutorial, icon = Ic.AGAIN) }
        }
    }
}

/**
 * The palette: body, deck, ink, accent and hairline, each a drop-down of Braun's colours, the look's own, or a hex
 * colour typed in. [p] is the palette in effect, so Gradient edge's default colours show by name. Changes show at once;
 * Reset palette goes back to the look's [start] palette (Gradient edge's own colours; the look's own for the others).
 */
@Composable
private fun PaletteEditor(p: dev.autotune.Palette, start: dev.autotune.Palette, vm: TuneViewModel, inkNote: String? = null) {
    var custom by androidx.compose.runtime.remember { mutableStateOf<dev.autotune.PaletteSlot?>(null) }
    Group(
        "Palette",
        info = "Your own colours over the look. Body is the page, Deck the plates that hold each section, Ink the text, " +
            "Accent what is live or acted on, Hairline the edges and rules. “As the look” keeps the look's own. " +
            "An ink that would not read on the look's surfaces brings their light (or dark) versions with it, by day and by night, so it shows; on colours you set yourself it falls back to an ink that does. " +
            "The accent set here wins over the Accent above, until an Accent is picked there again. " +
            "Gradient edge starts from its own colours (Warm white, White, Slate, Braun red, Aluminium); Reset palette goes back to the look's start.",
    ) {
        dev.autotune.PaletteSlot.entries.forEach { slot ->
            // the look's own, the presets, the stored colour when it is none of them, and a way to type one; the field
            // always shows the colour that was stored (paletteMenu)
            val m = dev.autotune.paletteMenu(slot, p[slot])
            DropSelect(
                m.names, m.selected, { i ->
                    if (i == m.customIdx) custom = slot else vm.setPaletteColour(slot, m.colourAt(i))
                },
                label = slot.title, details = m.details, swatches = m.colours.map { it?.let { c -> androidx.compose.ui.graphics.Color(c) } },
            )
            // what the ink did, in one line: brought light or dark surfaces, reads only in places, or looks the same
            if (slot == dev.autotune.PaletteSlot.INK && inkNote != null) Muted(inkNote)
        }
        Actions { TextAction("Reset palette", vm::resetPalette, enabled = p != start, icon = Ic.UNDO) }
    }
    custom?.let { slot -> HexColourDialog(slot.title, p[slot], { vm.setPaletteColour(slot, it); custom = null }, { custom = null }) }
}

/** Type a colour as #RGB or #RRGGBB; Use only lights up for a colour that parses. */
@Composable
private fun HexColourDialog(title: String, start: Long?, onUse: (Long) -> Unit, onDismiss: () -> Unit) {
    var text by androidx.compose.runtime.remember { mutableStateOf(start?.let { dev.autotune.hexColour(it) } ?: "#") }
    val parsed = dev.autotune.parseHexColour(text)
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("$title colour") },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = text, onValueChange = { text = it.take(9) }, singleLine = true, modifier = Modifier.weight(1f),
                    isError = parsed == null && text.length > 1,
                    supportingText = { Text(if (parsed == null) "#RGB or #RRGGBB" else dev.autotune.hexColour(parsed)) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), colors = atFieldColors(), shape = atFieldShape(),
                )
                Swatch(parsed?.let { androidx.compose.ui.graphics.Color(it) } ?: At.c.panelHigh, 40.dp)
            }
        },
        confirmButton = { DialogKey("Use", { parsed?.let(onUse) }, enabled = parsed != null) },
        dismissButton = { DialogKey("Cancel", onDismiss) },
    )
}
