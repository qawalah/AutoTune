package dev.autotune

import dev.autotune.dsp.EqChain
import dev.autotune.dsp.EqFilter
import dev.autotune.dsp.Export
import dev.autotune.dsp.FitConfig
import kotlin.math.log10

/*
 * The bookkeeping of the tuning loop, kept free of Android so it can be unit tested.
 *
 * Rule: what a run records as "applied" is exactly the chain the user was shown (or that was really in effect), so the
 * next fit starts from the truth instead of from a guess.
 */

/** How finely AutoTune EQ (the phone's system effect) is built: 31 bands (1/3 octave) or 61 bands (1/6 octave). */
object SystemEqConfig {
    @Volatile var fine: Boolean = false
}

/** Fit limits for the system EQ: only bands it can realise (wider bands for 31 bands, narrower allowed with 61). */
val SYSTEM_EQ_FIT: FitConfig
    get() = if (SystemEqConfig.fine) FitConfig(maxCutQ = 4.0, maxBoostQ = 2.5) else FitConfig(maxCutQ = 2.0, maxBoostQ = 1.4)

/** True when every band of [filters] is wide enough for the 31-band system EQ to reproduce it. */
fun fitsSystemEq(filters: List<EqFilter>): Boolean =
    filters.all { it.q <= (if (it.gainDb < 0) SYSTEM_EQ_FIT.maxCutQ else SYSTEM_EQ_FIT.maxBoostQ) + 1e-6 }

/** The complete EQ AutoTune suggests after [run], exactly as shown, applied and exported (boost-capped, safe preamp). */
fun suggestedFor(run: SavedRun, cfg: FitConfig = FitConfig()): EqChain {
    // runs saved before 1.9.1 stored only the further tweaks on top of what was applied
    // the fitter adds bands one by one and can leave twins at one frequency: merge them so the list is readable
    val full = if (run.complete) Export.combine(run.filters, cfg) else Export.combine(run.applied + run.filters, cfg)
    return EqChain.withSafePreamp(EqChain.capBoost(full))
}

/**
 * The EQ in effect on the user's equipment for the next run: what they were shown after [prev] (or their own exact
 * bands) plus any slider changes, in the same form the EQ tab displays it.
 */
fun inEffectAfter(prev: SavedRun, ownBands: List<EqFilter>?, sliderLayer: List<EqFilter>): EqChain =
    EqChain.withSafePreamp((ownBands ?: suggestedFor(prev).filters) + sliderLayer)

/** What a run records as applied for each way the EQ can reach the mic. */
fun appliedFor(way: ApplyWay, prev: SavedRun, shown: EqChain, inApp: EqChain?, systemBands: List<EqFilter>?): List<EqFilter> = when {
    inApp != null -> inApp.filters
    systemBands != null -> systemBands
    way == ApplyWay.NONE -> prev.eq
    else -> shown.filters
}

/** The suggestion after a new run, a line for the log when it was not simply the fit of that run, and whether tuning has converged. */
class NextSuggestion(val filters: List<EqFilter>, val note: String?, val converged: Boolean = false)

/** RMS difference of two EQs' responses between 30 Hz and 12 kHz (dB). */
fun eqDistanceDb(a: List<EqFilter>, b: List<EqFilter>): Double {
    val g = dev.autotune.dsp.FreqGrid()
    var s = 0.0; var n = 0
    for (f in g.freqs) {
        if (f < 30 || f > 12000) continue
        val d = a.sumOf { it.magnitudeDb(f) } - b.sumOf { it.magnitudeDb(f) }
        s += d * d; n++
    }
    return kotlin.math.sqrt(s / n.coerceAtLeast(1))
}

/**
 * Keeps the best run as the base: when the new run is worse than the best earlier one by more than [margin] dB, the
 * suggestion goes back to the EQ that produced the best run instead of building on a worse one.
 * [halfStepFromStock] supplies a gentler first step when the best run was the stock one (nothing applied).
 */
fun nextSuggestion(
    prior: List<SavedRun>, newRms: Double, newLabel: String, fitted: List<EqFilter>,
    halfStepFromStock: () -> List<EqFilter>, margin: Double = 0.3, newEq: List<EqFilter> = emptyList(),
): NextSuggestion {
    val bestIdx = prior.indices.minByOrNull { prior[it].rmsDb } ?: return NextSuggestion(fitted, null)
    val best = prior[bestIdx]
    if (newRms <= best.rmsDb + margin) {
        // the new run is (about) the best. If its fit is an EQ that was already tried and measured worse, going there
        // again only repeats the swing: tuning has converged on what is in effect now
        val bestRms = minOf(newRms, best.rmsDb)
        val candidate = EqChain.capBoost(Export.combine(fitted))
        // what was tried in run j: its own parametric EQ, or for older runs (which kept only the 31 realised bands)
        // the suggestion made before it
        fun tried(j: Int): List<List<EqFilter>> = listOfNotNull(
            prior[j].eq.takeIf { it.isNotEmpty() },
            if (prior[j].appliedParam == null && j > 0) suggestedFor(prior[j - 1]).filters else null,
        )
        val triedWorse = (1 until prior.size).map { prior[it] to it }.firstOrNull { (r, j) ->
            r.rmsDb > bestRms + margin && tried(j).any { eqDistanceDb(it, candidate) < 1.0 }
        }?.first
        if (triedWorse != null && newEq.isNotEmpty()) {
            return NextSuggestion(
                newEq,
                "The next suggestion would be the EQ of ${triedWorse.label}, which measured worse (%.2f dB). Tuning has converged: keep this EQ.".format(triedWorse.rmsDb),
                converged = true,
            )
        }
        return NextSuggestion(fitted, null)
    }
    val text = "$newLabel (%.2f dB) is worse than ${best.label} (%.2f dB), so the suggestion goes back to ".format(newRms, best.rmsDb)
    // going back to the best EQ a second time means the alternatives have been tried: that is convergence
    val wentBackBefore = prior.any { it !== best && it.eq.isNotEmpty() && eqDistanceDb(it.eq, best.eq) < 0.5 }
    return if (best.eq.isNotEmpty()) NextSuggestion(best.eq, text + "the EQ from ${best.label}.", converged = wentBackBefore)
    else NextSuggestion(halfStepFromStock(), text + "a gentler first step.")
}

/** One word for the calibration of a run, shown in lists and reports. */
fun calibrationLabel(name: String?): String = name?.takeIf { it.isNotBlank() } ?: "none"

/** Runs of one test measured with different calibrations are not comparable; null when they all agree (or are unknown). */
fun mixedCalibrationWarning(runs: List<SavedRun>): String? {
    val known = runs.map { it.calibration }.filter { it != UNKNOWN_CAL }.distinct()
    return if (known.size > 1) "These runs used different microphone calibrations (${known.joinToString(", ")}). Differences between them may come from the calibration, not from the EQ." else null
}

/** Latest run's own measurement warnings, plus the test-wide ones; a plain fact ([isInfoNote]) is not a warning. */
fun resultWarnings(runs: List<SavedRun>, focus: Int): List<String> =
    (runs.getOrNull(focus)?.warnings.orEmpty().filter { !isInfoNote(it) } + listOfNotNull(mixedCalibrationWarning(runs))).distinct()

/** A note saved with a run that states a fact, not a problem ("Averaged 3 mic positions."): never shown as a warning (2.32). */
fun isInfoNote(w: String): Boolean = w.startsWith("Averaged ") && w.endsWith(" mic positions.")

/** [t] as a sentence: with its full stop. */
fun sentence(t: String): String = t.trim().let { if (it.isEmpty() || it.endsWith(".") || it.endsWith("!") || it.endsWith("?")) it else "$it." }

/**
 * The notes behind the stock reading's warning icon: the reading's warnings, then the findings worth a look. A finding
 * that repeats a warning ("Measurement") is left out, so each note shows once (2.32).
 */
fun stockNotes(warnings: List<String>, findings: List<Finding>): List<String> =
    (warnings + findings.filter { it.severity > 0 && !(it.title == "Measurement" && it.detail in warnings) }.map { "${it.title}: ${it.detail}" }).distinct()

/** In the 2–8 kHz band a run is 12 dB or more below the stock run: the system EQ (or something else) is eating the treble. */
fun trebleCollapsed(stockMag: DoubleArray, newMag: DoubleArray, freqs: DoubleArray, dropDb: Double = 12.0): Boolean {
    fun level(m: DoubleArray, lo: Double, hi: Double): Double {
        var s = 0.0; var n = 0
        for (i in freqs.indices) if (freqs[i] in lo..hi) { s += m[i]; n++ }
        return if (n == 0) 0.0 else s / n
    }
    // compare against the 250–2500 Hz level so a general volume change doesn't count as lost treble
    val stockRel = level(stockMag, 2000.0, 8000.0) - level(stockMag, 250.0, 1500.0)
    val newRel = level(newMag, 2000.0, 8000.0) - level(newMag, 250.0, 1500.0)
    return stockRel - newRel > dropDb
}

// ---------------------------------------------------------------- what the app says after a measurement

/** One finding after a reading. severity: 0 fine, 1 worth a look, 2 a problem. */
class Finding(val severity: Int, val title: String, val detail: String)

/** The stock run, analysed: how far from the target, what the EQ can do, what it cannot, and whether to trust it. */
class StockAnalysis(
    val rmsDb: Double,
    /** Predicted distance from the target with the suggested EQ, or null without one. */
    val predictedDb: Double?,
    val bands: Int,
    val verdict: String,
    /** The reading looks like a measuring problem: measure again before building an EQ on it. */
    val suspicious: Boolean,
    val findings: List<Finding>,
    /** The stock run's system score (0-100) from the report card already worked out for this analysis; null without one. */
    val score: Int? = null,
)

private fun regionWords(name: String, err: Double): Pair<String, String> {
    val db = "%.1f dB".format(kotlin.math.abs(err))
    val loud = err > 0
    return when (name) {
        "Bass" -> if (loud) "Boomy bass" to "The bass is $db above the target. EQ cuts it cleanly."
        else "Thin bass" to "The bass is $db below the target. EQ lifts it by 3 dB at most; more needs the sub level or a subwoofer."
        "Low mids" -> if (loud) "Muddy low mids" to "120-500 Hz is $db too loud, often a cabin or door resonance. EQ cuts it."
        else "Hollow low mids" to "120-500 Hz is $db too quiet. Often a cancellation between speakers; check polarity before boosting."
        "Mids" -> if (loud) "Forward mids" to "500 Hz-2 kHz is $db too loud: voices sound pushed and honky. EQ cuts it."
        else "Recessed mids" to "500 Hz-2 kHz is $db too quiet: voices sound distant."
        "Presence" -> if (loud) "Harsh presence" to "2-6 kHz is $db too loud: fatiguing at volume. Often tweeters aimed at you or dash reflections."
        else "Dull presence" to "2-6 kHz is $db too quiet: voices lack clarity."
        "Treble" -> if (loud) "Bright treble" to "6-12 kHz is $db too loud: sibilant and sharp."
        else "Dark treble" to "6-12 kHz is $db too quiet. A phone mic also rolls off up here; check with a USB mic before boosting."
        else -> "$name off" to "$name is $db ${if (loud) "too loud" else "too quiet"}."
    }
}

/**
 * Plain-language analysis of the stock reading, from the numbers the app already has: the distance from the target,
 * the five regions, resonances (with ring times), the report card's hardware limits and the measuring warnings.
 */
fun analyzeStock(
    rmsDb: Double, predictedDb: Double?, bands: Int,
    regions: List<dev.autotune.dsp.Region>, resonances: List<dev.autotune.dsp.Resonance>,
    warnings: List<String>, report: dev.autotune.dsp.SystemReport?,
): StockAnalysis {
    val out = ArrayList<Finding>()
    // the stock reading is every run's reference: a clipped one, or one whose timing moved, is measured again first (2.23)
    val badReading = warnings.any { "barely heard" in it || "far too quiet" in it || "clipped" in it || "timing moved" in it }
    val suspicious = rmsDb > 12.0 || badReading
    warnings.filter { !isInfoNote(it) }.forEach { w ->
        val bad = "barely heard" in w || "signal-to-noise" in w.lowercase() || "far too quiet" in w || "clipped" in w || "timing moved" in w
        out += Finding(if (bad) 2 else 1, "Measurement", w)
    }
    val off = regions.filter { kotlin.math.abs(it.errDb) >= 3.0 }.sortedByDescending { kotlin.math.abs(it.errDb) }
    off.forEach { r ->
        val (t, d) = regionWords(r.name, r.errDb)
        out += Finding(if (kotlin.math.abs(r.errDb) >= 6.0) 2 else 1, t, d)
    }
    if (regions.isNotEmpty() && off.isEmpty()) out += Finding(0, "Tonal balance", "Every region is within 3 dB of the target.")
    val strong = resonances.filter { it.prominenceDb >= 6.0 }.sortedByDescending { it.prominenceDb }
    if (strong.isNotEmpty()) {
        val list = strong.take(3).joinToString { "%.0f Hz (+%.0f dB)".format(it.freqHz, it.prominenceDb) }
        out += Finding(1, "${strong.size} strong peak${if (strong.size > 1) "s" else ""}", "$list. The EQ cuts these.")
    }
    resonances.filter { (it.t60Ms ?: 0.0) >= 300.0 }.sortedByDescending { it.t60Ms }.take(2).forEach { r ->
        out += Finding(
            1, "Ringing at %.0f Hz".format(r.freqHz),
            "It keeps sounding for about %.0f ms. EQ lowers its level but not the ring; moving the sub or adding damping does.".format(r.t60Ms),
        )
    }
    report?.categories?.filter { !it.eqFixable && it.score < 60 }?.forEach { c ->
        out += Finding(1, c.name, sentence(c.detail) + " EQ cannot add what the speakers do not play.")
    }
    val verdict = when {
        suspicious -> "Further off than a real system usually is, or the reading was too weak. This looks like a measuring problem, not something to EQ."
        rmsDb < 2.5 -> "Already close to the target. The EQ will only fine-tune it."
        rmsDb < 6.0 -> "Typical for an untuned system. The suggested EQ should take it a long way."
        else -> "Far from the target. The EQ will help a lot; the findings below say where."
    }
    return StockAnalysis(rmsDb, predictedDb, bands, verdict, suspicious, out.sortedByDescending { it.severity }, report?.overall)
}

/**
 * What to do after a run with the EQ: the one recommended move and why. New moves are appended (2.5.0): REPEAT after
 * an EQ check heard the EQ arrive, SET_ON_EQUIPMENT after one heard nothing, MEASURE_ON_PHONE_EQ before finishing a
 * tune that was only measured through the app's preview.
 */
enum class NextMove { CHECK_EQ, KEEP_LATEST, KEEP_BEST, REFINE, REPEAT, SET_ON_EQUIPMENT, MEASURE_ON_PHONE_EQ }

/** [keepIdx] is the run whose EQ a keep (or MEASURE_ON_PHONE_EQ) is about; null for the other moves. */
class Recommendation(val move: NextMove, val why: String, val bestIdx: Int, val keepIdx: Int? = null)

/**
 * The one move after a run. [eqCheckSeverity] is the verdict of an EQ check made after the latest run (see [EqCheck]),
 * or null when there was none. [phoneRoute] and [way] say how this test's EQ reaches the speakers, so a tune measured
 * only through the app's preview is measured once on the phone's EQ before it is kept there.
 */
fun recommendNext(
    runs: List<SavedRun>, eqMayNotBeApplied: Boolean, eqCheckSeverity: Int? = null,
    phoneRoute: Boolean = false, way: ApplyWay = ApplyWay.NONE,
): Recommendation {
    val base = baseRecommendation(runs, eqMayNotBeApplied, eqCheckSeverity)
    val keepIdx = when (base.move) {
        NextMove.KEEP_LATEST -> runs.lastIndex
        NextMove.KEEP_BEST -> base.bestIdx
        else -> return base
    }
    if (!needsPhoneEqRun(runs, keepIdx, phoneRoute, way)) return Recommendation(base.move, base.why, base.bestIdx, keepIdx)
    return Recommendation(
        NextMove.MEASURE_ON_PHONE_EQ,
        "${runs[keepIdx].label} was measured through the app's preview, which the phone's EQ plays differently. Measure it once on the phone's EQ before keeping it.",
        base.bestIdx, keepIdx,
    )
}

/**
 * Whether keeping run [keepIdx] needs one more run first: on the phone route with the app's preview as the way, the
 * kept EQ goes onto the phone's EQ (fixed bands, a different curve), so it is measured there unless a run on the
 * phone's EQ with the same EQ already exists.
 */
fun needsPhoneEqRun(runs: List<SavedRun>, keepIdx: Int, phoneRoute: Boolean, way: ApplyWay): Boolean {
    if (!phoneRoute || way != ApplyWay.IN_APP) return false
    val kept = runs.getOrNull(keepIdx) ?: return false
    if (kept.eq.isEmpty() || kept.appliedParam != null) return false
    return runs.none { it.appliedParam != null && eqDistanceDb(it.eq, kept.eq) < 0.5 }
}

/** The outputs the phone's EQ is known not to reach, after an EQ check on [output] with [severity] (see [EqCheck]). */
fun bypassAfterCheck(known: Set<String>, output: String?, severity: Int): Set<String> = when {
    output.isNullOrBlank() -> known
    severity == 2 -> known + output
    severity == 0 -> known - output
    else -> known
}

/**
 * The one line Set up adds before the stock reading when the phone's EQ may not reach [output]: an output an EQ check
 * already proved it misses ([knownBypass]), or Android Auto (by its name or the phone's car mode). Null otherwise.
 */
fun phoneEqReachWarning(output: String?, carMode: Boolean, knownBypass: Set<String>): String? = when {
    output != null && output in knownBypass ->
        "An EQ check found the phone's EQ does not reach $output. The EQ step starts with your equipment."
    carMode || output?.contains("Android Auto", ignoreCase = true) == true ->
        "Android Auto: the EQ goes on each music app by itself. If the first run comes out like the stock, the EQ check will tell."
    else -> null
}

/** The Bluetooth device the phone is playing through now (from the media route). */
data class BtRoute(val address: String, val name: String)

/**
 * Whether Done offers to switch the tuned EQ on whenever [route] connects: the EQ plays on this phone ([playsOnPhone]),
 * a tuned profile was saved, and no rule already does exactly that with automatic switching on.
 */
fun offerAutoSwitch(route: BtRoute?, playsOnPhone: Boolean, profileId: String?, rules: List<AutoRule>, automationOn: Boolean): Boolean {
    if (route == null || !playsOnPhone || profileId == null) return false
    val done = automationOn && rules.any { it.address.equals(route.address, ignoreCase = true) && it.profileId == profileId }
    return !done
}

private fun baseRecommendation(runs: List<SavedRun>, eqMayNotBeApplied: Boolean, eqCheckSeverity: Int?): Recommendation {
    val r = baseRecommendationRaw(runs, eqMayNotBeApplied, eqCheckSeverity)
    // Finishing keeps the closer run: the 0.3 dB margin only decides whether another round is worth it (2.30.1: 3.8 dB
    // in Run 1 and 4.0 in Run 2 finished on Run 2, which was worse in both dB and score)
    val latestIdx = runs.lastIndex
    val best = runs.getOrNull(r.bestIdx)
    if (r.move == NextMove.KEEP_LATEST && r.bestIdx in 1 until latestIdx && best != null && best.rmsDb < runs[latestIdx].rmsDb) {
        return Recommendation(
            NextMove.KEEP_BEST, "${best.label} measured better (%.1f dB against %.1f dB). Its EQ is the one to keep.".format(best.rmsDb, runs[latestIdx].rmsDb), r.bestIdx,
        )
    }
    return r
}

private fun baseRecommendationRaw(runs: List<SavedRun>, eqMayNotBeApplied: Boolean, eqCheckSeverity: Int?): Recommendation {
    val latestIdx = runs.lastIndex
    val withEq = (1..latestIdx).toList()
    val bestIdx = withEq.minByOrNull { runs[it].rmsDb } ?: latestIdx
    val latest = runs[latestIdx]
    val best = runs[bestIdx]
    val prev = runs[latestIdx - 1]
    val gain = prev.rmsDb - latest.rmsDb
    return when {
        // the EQ check answered the question: the EQ does not reach the speakers this way
        eqMayNotBeApplied && eqCheckSeverity == 2 -> Recommendation(
            NextMove.SET_ON_EQUIPMENT,
            "The EQ check heard no change with the phone's EQ on, so this output takes the sound past it. Set the EQ on your equipment instead.",
            bestIdx,
        )
        // it does reach them now: the run missed it, so measure again before fitting anything to that run
        eqMayNotBeApplied && (eqCheckSeverity == 0 || eqCheckSeverity == 1) -> Recommendation(
            NextMove.REPEAT,
            "The EQ check heard the EQ arrive, so ${latest.label} probably missed it. Measure again with nothing changed.",
            bestIdx,
        )
        eqMayNotBeApplied && eqCheckSeverity == null -> Recommendation(
            NextMove.CHECK_EQ,
            "${latest.label} is about the same as the stock reading, so the EQ probably never reached the speakers. Check it is on (or set on your equipment), then apply it again.",
            bestIdx,
        )
        latest.converged && bestIdx != latestIdx -> Recommendation(NextMove.KEEP_BEST, "Tuning has converged: the other suggestions measured worse than ${best.label}.", bestIdx)
        latest.converged -> Recommendation(NextMove.KEEP_LATEST, "Tuning has converged: more rounds won't improve it.", bestIdx)
        latest.rmsDb > best.rmsDb + 0.3 -> Recommendation(
            NextMove.KEEP_BEST, "${best.label} measured better (%.1f dB against %.1f dB). Its EQ is the one to keep.".format(best.rmsDb, latest.rmsDb), bestIdx,
        )
        latest.rmsDb <= 1.5 -> Recommendation(NextMove.KEEP_LATEST, "%.1f dB from the target is as close as tuning gets.".format(latest.rmsDb), bestIdx)
        latestIdx >= 4 && gain < 0.5 -> Recommendation(
            NextMove.KEEP_LATEST, "The last round gained only %.1f dB. More rounds won't add much.".format(gain.coerceAtLeast(0.0)), bestIdx,
        )
        latestIdx >= 2 && gain < 0.2 -> Recommendation(NextMove.KEEP_LATEST, "The last round barely changed it, so this is about as good as it gets.", bestIdx)
        else -> Recommendation(
            NextMove.REFINE,
            if (latestIdx == 1) "The EQ took it from %.1f to %.1f dB. One more round with the new suggested EQ usually closes most of the rest.".format(prev.rmsDb, latest.rmsDb)
            else "The last round gained %.1f dB. Another round with the new suggested EQ should help.".format(gain),
            bestIdx,
        )
    }
}

/**
 * Where Back goes inside the Tune workflow: the previous screen, never deleting anything. Since 1.29 the workflow is
 * five steps (Set up, Stock, EQ, Verify, Result): the fresh-start question is part of Tune itself and the stock review
 * is the top of the EQ step, so FRESH and STOCK_RESULT only survive as names for older saved places.
 */
fun previousStep(step: TuneStep, runCount: Int): TuneStep = when (step) {
    TuneStep.HOME, TuneStep.FRESH, TuneStep.SETUP, TuneStep.DONE -> TuneStep.HOME
    TuneStep.STOCK -> if (runCount > 0) TuneStep.APPLY else TuneStep.SETUP
    // one step back (2.36): Result goes to Refine, Refine to the Tune screen (the test is kept: Continue returns)
    TuneStep.STOCK_RESULT, TuneStep.APPLY -> TuneStep.HOME
    TuneStep.VERIFY -> TuneStep.APPLY
    TuneStep.RESULT -> if (runCount > 0) TuneStep.APPLY else TuneStep.HOME
}

/**
 * Whether moving to [step] keeps the place Continue remembers. Set up is a draft (2.5.0): the open test and the EQ stay
 * as they are until its key starts the stock reading, so Back from it still continues where the test was left.
 */
fun keepsResumePlace(step: TuneStep): Boolean = step == TuneStep.HOME || step == TuneStep.FRESH || step == TuneStep.SETUP

/**
 * Where a measurement that was closed, stopped or failed returns to (2.7.0: there is no Stock or Verify page any more):
 * the step it was started from when that still fits the test, else Set up for a test with no reading and the EQ
 * step otherwise.
 */
fun returnAfterMeasuring(from: TuneStep?, runCount: Int): TuneStep = when {
    from == TuneStep.SETUP || from == TuneStep.FRESH -> TuneStep.SETUP
    from == TuneStep.APPLY || from == TuneStep.STOCK_RESULT -> if (runCount >= 1) TuneStep.APPLY else TuneStep.SETUP
    from == TuneStep.RESULT && runCount >= 2 -> TuneStep.RESULT
    runCount == 0 -> TuneStep.SETUP
    else -> TuneStep.APPLY
}

/** Set up's choices, remembered per output (pref `setup_<output>`), so re-tuning the same system starts from them. */
data class SetupMemory(
    val targetIdx: Int, val sourceIdx: Int, val spots: Int,
    /** 0 = automatic. */
    val gateMs: Int,
    val bassDb: Double, val trebleDb: Double,
    /** What was tuned on this output (2.20+); null in memories saved before. */
    val equipment: Equipment? = null,
) {
    fun toText(): String = "1;$targetIdx;$sourceIdx;$spots;$gateMs;$bassDb;$trebleDb" + (equipment?.let { ";${it.name}" } ?: "")

    companion object {
        /** Null for anything this version cannot read. An eighth field names the equipment; older memories have none. */
        fun fromText(text: String?): SetupMemory? {
            val p = text?.split(';') ?: return null
            if (p.size < 7 || p[0] != "1") return null
            return runCatching {
                SetupMemory(p[1].toInt(), p[2].toInt(), p[3].toInt(), p[4].toInt(), p[5].toDouble(), p[6].toDouble(), Equipment.orNull(p.getOrNull(7)))
            }.getOrNull()?.takeIf { it.targetIdx >= 0 && it.sourceIdx >= 0 && it.spots in 1..9 && it.gateMs >= 0 }
        }
    }
}

// ------------------------------------------------------------------ Set up: equipment first (2.20)

/**
 * What is being tuned: Set up's first question. It decides whether there is a companion app to ask about
 * ([companion]: AutoTune on the TV or the PC plays every speaker and sets the EQ there), which targets are offered,
 * how the test sound can reach the speakers and where the EQ goes in the end.
 */
enum class Equipment(val title: String, val detail: String, val companion: String?) {
    CAR("Car", "Head unit, amp or DSP", null),
    HOME("Home theatre or soundbar", "Played by a TV or a receiver", "the TV"),
    PC("PC speakers", "Played by a Windows PC", "the PC"),
    OTHER("Other speakers", "A Bluetooth speaker or anything else", null);

    companion object {
        fun orNull(name: String?): Equipment? = entries.firstOrNull { it.name == name }
    }
}

/** The equipment of a test saved before 2.20, from its target: a car target is a car, a room target a home theatre. */
fun equipmentOf(saved: String?, kind: TargetKind): Equipment = Equipment.orNull(saved) ?: when (kind) {
    TargetKind.CAR -> Equipment.CAR
    TargetKind.HOME -> Equipment.HOME
    else -> Equipment.OTHER
}

/**
 * The equipment Set up starts with: what this output was last tuned as, else the last equipment picked, else a car
 * when the phone is in car mode, else what the default target is for.
 */
fun startEquipment(remembered: Equipment?, last: Equipment?, carMode: Boolean, defaultKind: TargetKind): Equipment =
    remembered ?: last ?: if (carMode) Equipment.CAR else equipmentOf(null, defaultKind)

/**
 * The targets offered for [e], as indices into [kinds] (the kind of every target, built-in first): a car gets the car
 * curves, a room the room curves, both keep Flat and the user's own curves; Other speakers get everything.
 */
fun equipmentTargets(e: Equipment, kinds: List<TargetKind>): List<Int> {
    val fits = kinds.indices.filter { i ->
        when (kinds[i]) {
            TargetKind.CAR -> e == Equipment.CAR || e == Equipment.OTHER
            TargetKind.HOME -> e != Equipment.CAR
            else -> true
        }
    }
    return fits.ifEmpty { kinds.indices.toList() }
}

/** The target Set up picks for [e]: the default from Settings when it fits, else the remembered one, else the first that fits. */
fun equipmentTarget(e: Equipment, kinds: List<TargetKind>, defaultIdx: Int, rememberedIdx: Int?): Int {
    val fits = equipmentTargets(e, kinds)
    return listOfNotNull(defaultIdx, rememberedIdx).firstOrNull { it in fits } ?: fits.first()
}

/**
 * How the test sound can reach [e]'s speakers without a companion app, best first. A PC plays our file itself; a car
 * or a soundbar is usually fed by the phone over Bluetooth.
 */
fun equipmentRoutes(e: Equipment): List<Source> = when (e) {
    Equipment.PC -> listOf(Source.COMBINED, Source.TEST_FILE, Source.YOUTUBE, Source.PHONE)
    else -> listOf(Source.PHONE, Source.COMBINED, Source.TEST_FILE, Source.YOUTUBE)
}

/** The route as one line, naming what plays it on [e]. */
fun routeLabel(e: Equipment, s: Source): String {
    val player = when (e) {
        Equipment.CAR -> "The head unit"
        Equipment.HOME -> "The TV"
        Equipment.PC -> "The PC"
        Equipment.OTHER -> "Another device"
    }
    return when (s) {
        Source.PHONE -> when (e) {
            Equipment.CAR -> "This phone plays it (Bluetooth, aux or USB)"
            Equipment.HOME -> "This phone plays it (Bluetooth to the soundbar)"
            Equipment.PC -> "This phone plays it (into the PC's speakers)"
            Equipment.OTHER -> "This phone plays it (Bluetooth, aux or USB)"
        }
        // plain words, no "best" beside a route that is not the default (2.32)
        Source.COMBINED -> "$player plays our test file"
        Source.TEST_FILE -> "$player plays our short test file"
        Source.YOUTUBE -> "$player plays noise from the web"
    }
}

/** The route Set up picks: the remembered one when [e] offers it, else [e]'s best. */
fun equipmentRoute(e: Equipment, remembered: Source?): Source =
    remembered?.takeIf { it in equipmentRoutes(e) } ?: equipmentRoutes(e).first()

/** What to check before the stock reading on [e], for the info bubble on Set up. */
fun stockChecklist(e: Equipment): String {
    val flat = when (e) {
        Equipment.CAR -> "Set the head unit or DSP EQ flat: every band at 0, bass boost and loudness off."
        Equipment.HOME -> "Set the TV's and the home theatre's sound flat: EQ at 0, sound modes, night mode and dialogue boost off."
        Equipment.PC -> "Set the PC's sound flat: Equalizer APO and any other sound effects off."
        Equipment.OTHER -> "Set the speaker's own EQ flat: every band at 0, bass boost off."
    }
    val mic = when (e) {
        Equipment.CAR -> "Mic at your head position, pointing up. Engine off, doors closed, normal listening volume."
        Equipment.PC -> "Mic where your head is at the desk, pointing up. Normal listening volume."
        else -> "Mic at your seat, at ear height, pointing up. Room quiet, normal listening volume."
    }
    return "The first reading is the reference every run is compared with, so measure the system with no EQ at all:\n\n" +
        "• AutoTune EQ is switched off for you.\n• $flat\n" +
        "• Phone sound effects off: Samsung Adapt Sound, Dolby Atmos, the phone's own equaliser.\n• $mic"
}

/** Where the EQ goes when it is set by hand on [e], as one lowercase label and its info bubble. */
fun equipmentEqWhere(e: Equipment): Pair<String, String> = when (e) {
    Equipment.CAR -> "set these bands on your equipment" to "Set these bands on your head unit, DSP or EQ app, with the preamp first."
    Equipment.HOME -> "set these bands on the home theatre" to
        "Set these bands in the home theatre's or the soundbar's EQ (or its app), with the preamp first. AutoTune on the TV can set an EQ on the TV for you: pick Home theatre on Set up and say it is installed."
    Equipment.PC -> "load these bands into equalizer apo" to
        "Save files gives ParametricEQ.txt: open it in Equalizer APO's Configuration Editor on the PC (or copy it into its config folder). AutoTune for Windows sets it for you: pick PC speakers on Set up and say it is installed."
    Equipment.OTHER -> "set these bands on your equipment" to "Set these bands on the speaker's EQ or its app, with the preamp first."
}

/** What the companion question says for [e]: its label, its two answers and the info bubble. Null when [e] has none. */
fun companionQuestion(e: Equipment): CompanionQuestion? {
    val on = e.companion ?: return null
    val where = if (e == Equipment.PC) "Windows: AutoTune for Windows, from DevStore on the PC or the MSI on the release page."
    else "Android TV or Google TV: the same AutoTune app, installed on the TV through Obtainium or DevStore."
    return CompanionQuestion(
        label = "AutoTune on $on",
        answers = listOf("Not installed: this phone only", "Installed: connect to it"),
        details = listOf("The phone measures what plays and you set the EQ there", "It plays each speaker and puts the EQ in use there"),
        info = "With AutoTune open on $on (on the same Wi-Fi), $on plays the test sound speaker by speaker, the phone listens at your " +
            "seat, and the EQ is put in use on $on for you." +
            (if (e == Equipment.HOME) " It also checks each speaker's level and distance." else "") + "\n\n$where\n\n" +
            "Without it, the phone measures what plays and gives you the bands to set by hand.",
    )
}

data class CompanionQuestion(val label: String, val answers: List<String>, val details: List<String>, val info: String)

/**
 * Set up's screens, one question each (owner, 2026-11-12: "separate in steps ... not to overwhelm the user"): what is
 * tuned; whether AutoTune is on it (a TV or a PC only); the names; then how the sound gets to the speakers, whose key
 * starts the stock reading. With AutoTune on the TV or PC the names screen is the last: its key connects and starts a
 * new home theatre with those names (2.24: the last one measured opened, which could be another system).
 */
enum class SetupPage(val title: String) {
    EQUIPMENT("What are you tuning?"),
    COMPANION("Is AutoTune on it?"),
    NAMES("Name it"),
    SOUND("Play the test sound"),
}

/**
 * The screens Set up shows for [e], in order: the companion question only where there can be one, and the sound
 * screen only when this phone measures alone ([viaCompanion] false).
 */
fun setupPages(e: Equipment, viaCompanion: Boolean = false, askNames: Boolean = true, askCompanion: Boolean = true): List<SetupPage> {
    val companion = e.companion != null
    return SetupPage.entries.filter {
        when (it) {
            // asked unless the TV or PC is remembered as having AutoTune (2.36)
            SetupPage.COMPANION -> companion && askCompanion
            SetupPage.SOUND -> !(companion && viaCompanion)
            SetupPage.NAMES -> askNames
            else -> true
        }
    }
}

/** The screen after [page] for [e]; null on the last. [askNames] false is Simple (2.32): the test is named after the equipment. */
fun nextSetupPage(e: Equipment, page: SetupPage, viaCompanion: Boolean = false, askNames: Boolean = true, askCompanion: Boolean = true): SetupPage? =
    setupPages(e, viaCompanion, askNames, askCompanion).let { p -> p.indexOf(page).takeIf { it >= 0 }?.let { p.getOrNull(it + 1) } }

/** The screen before [page] for [e]; null on the first (Back then leaves Set up). */
fun previousSetupPage(e: Equipment, page: SetupPage, viaCompanion: Boolean = false, askNames: Boolean = true, askCompanion: Boolean = true): SetupPage? =
    setupPages(e, viaCompanion, askNames, askCompanion).let { p -> p.indexOf(page).takeIf { it >= 0 }?.let { p.getOrNull(it - 1) } }

/** The screen Set up shows: [page], or the first one shown when [page] is not among them (the names in Simple). */
fun shownSetupPage(e: Equipment, page: SetupPage, viaCompanion: Boolean = false, askNames: Boolean = true, askCompanion: Boolean = true): SetupPage =
    setupPages(e, viaCompanion, askNames, askCompanion).let { p -> if (page in p) page else p.lastOrNull { it.ordinal < page.ordinal } ?: p.first() }

/**
 * Set up's answers kept while the Connect page is open over it (2.32), so Back returns to the screen it came from with
 * them: the screen, the equipment, whether AutoTune is on it, and the names typed.
 */
data class SetupDraft(val page: SetupPage, val equipment: Equipment, val viaCompanion: Boolean, val name: String, val equipName: String)

/**
 * The name of the new home theatre Set up starts on the companion's page: the equipment's name, with the test's after
 * it when both are given ("LG soundbar, sofa"); empty when neither is, and it is named after the TV or PC.
 */
fun companionTheatreName(equipName: String, testName: String): String =
    listOf(equipName.trim(), testName.trim()).filter { it.isNotEmpty() }.joinToString(", ")

/**
 * The target in Simple, where Set up does not ask (owner, 2026-11-12): Harman-style for a car, the room curve for
 * everything else. Advanced asks, starting from [equipmentTarget].
 */
fun simpleTarget(e: Equipment): dev.autotune.dsp.Target =
    if (e == Equipment.CAR) dev.autotune.dsp.Target.HARMAN_CAR else dev.autotune.dsp.Target.HOME_THEATER

/**
 * A new test's name: the one typed, else the equipment's name typed on Set up ("F-150"), else the equipment picked
 * ("Car"), numbered when another test has it ("Car 2"). Never the date or the target (2.32; saved tests keep their names).
 */
fun newTestName(typed: String, equipName: String, equipment: Equipment, taken: Set<String>): String {
    if (typed.isNotBlank()) return typed.trim()
    return numberedName(equipName.trim().ifEmpty { equipmentName(equipment) }, taken)
}

/** What a test is called when nothing is typed (2.32): the equipment picked, never a date or the target. */
fun equipmentName(e: Equipment): String = when (e) {
    Equipment.CAR -> "Car"
    Equipment.HOME -> "Home theatre"
    Equipment.PC -> "PC speakers"
    Equipment.OTHER -> "Speakers"
}

/** [base], or "base 2", "base 3"... when [taken] (any case) already has it. */
fun numberedName(base: String, taken: Set<String>): String {
    val low = taken.map { it.lowercase() }.toSet()
    if (base.lowercase() !in low) return base
    var n = 2
    while ("$base $n".lowercase() in low) n++
    return "$base $n"
}

/** The Tune screen shows a finished tune while the test it finished is open and has no run after it. */
fun showsTuned(tunedTestId: String?, tunedRuns: Int, openTestId: String?, runCount: Int): Boolean =
    tunedTestId != null && tunedTestId == openTestId && tunedRuns == runCount

/** What share of the screen's height the Tune dial fills at least: less when a finished tune and Continue sit under it. */
fun dialShare(hasTune: Boolean): Float = if (hasTune) 0.42f else 0.58f

/**
 * The run the Tuned card shows: the one Keep put in use ([keptIdx], never the stock run at 0), else the lowest dB.
 * [rmsDbs] is every run in order, stock first. Null when there is no run after the stock.
 */
fun tunedRunIndex(rmsDbs: List<Double>, keptIdx: Int): Int? =
    keptIdx.takeIf { it in 1 until rmsDbs.size }
        ?: (1 until rmsDbs.size).minByOrNull { rmsDbs[it] }

/** True when Keep put an EQ in use for the test: its kept EQ is tied to the test's id (2.36; it was the name, which a rename broke). */
fun hasKeptEq(profiles: List<EqProfile>, testId: String?): Boolean =
    !testId.isNullOrBlank() && profiles.any { it.kept && it.testId == testId }

/** A test's page is finished when an EQ was kept and no round is waiting to be continued (the main key is then not "Continue"). */
fun testFinished(keptEq: Boolean, resumeStep: TuneStep?): Boolean = keptEq && resumeStep == null

/**
 * A band fader dragged by [totalDy] pixels from [start] dB along a track [trackPx] long that spans -[range]..+[range] dB:
 * the move is relative to where the cap was, never a jump to the finger, in half-dB steps and within the range (2.30.2).
 */
fun fadeDrag(start: Double, totalDy: Float, trackPx: Float, range: Double): Double {
    if (trackPx <= 0f) return start
    val v = start - totalDy / trackPx * 2 * range
    return (Math.round(v.coerceIn(-range, range) * 2) / 2.0)
}

/** The closest run to the target after the stock run (index 0), the first one on a tie; null with no run after the stock. */
fun bestRunIndex(rmsDbs: List<Double>): Int? = (1 until rmsDbs.size).minByOrNull { rmsDbs[it] }

/** Steps worth coming back to after Exit (Set up is asked again; Done is finished). */
val RESUMABLE = setOf(TuneStep.STOCK, TuneStep.STOCK_RESULT, TuneStep.APPLY, TuneStep.VERIFY, TuneStep.RESULT)

/** Where Continue lands: the remembered step when it still makes sense for the test, otherwise its latest result. */
fun resumeAt(saved: TuneStep?, runCount: Int): TuneStep {
    val s = if (saved == TuneStep.STOCK_RESULT) TuneStep.APPLY else saved
    val ok = when (s) {
        TuneStep.STOCK -> true
        TuneStep.APPLY, TuneStep.VERIFY -> runCount >= 1
        TuneStep.RESULT -> runCount >= 2
        else -> false
    }
    if (ok && s != null) return s
    return when {
        runCount == 0 -> TuneStep.STOCK
        runCount == 1 -> TuneStep.APPLY
        else -> TuneStep.RESULT
    }
}

/** The step names shown in the Tune progress bar, in order. */
val STEP_NAMES = listOf("Set up", "Stock", "Refine", "Verify", "Result")

fun stepIndex(step: TuneStep): Int = when (step) {
    TuneStep.HOME, TuneStep.FRESH, TuneStep.SETUP -> 0
    TuneStep.STOCK -> 1
    TuneStep.STOCK_RESULT, TuneStep.APPLY -> 2
    TuneStep.VERIFY -> 3
    TuneStep.RESULT, TuneStep.DONE -> 4
}

/** Where Continue picks up, in words. */
fun resumePlace(step: TuneStep): String = when (step) {
    TuneStep.STOCK -> "the stock reading"
    TuneStep.STOCK_RESULT, TuneStep.APPLY -> "the EQ"
    TuneStep.VERIFY -> "measuring with the EQ"
    TuneStep.RESULT, TuneStep.DONE -> "the result"
    TuneStep.HOME, TuneStep.FRESH, TuneStep.SETUP -> "the set-up"
}

/** The recommended move as the words on its button. */
fun moveLabel(move: NextMove, bestLabel: String?): String = when (move) {
    NextMove.CHECK_EQ -> "Apply the EQ again"
    NextMove.KEEP_LATEST -> "Keep this EQ and finish"
    NextMove.KEEP_BEST -> "Keep the EQ of ${bestLabel ?: "the best run"} and finish"
    NextMove.REFINE -> "Apply the new suggested EQ"
    NextMove.REPEAT -> "Measure again"
    NextMove.SET_ON_EQUIPMENT -> "Set it on my equipment"
    NextMove.MEASURE_ON_PHONE_EQ -> "Switch on the phone's EQ and measure"
}

/** The result of measuring with the EQ off and then on: how much of the EQ really reached the speakers. */
class EqCheck(
    /** Share of the EQ found in the measured change (1 = all of it, 0 = none), from a least-squares fit. */
    val effect: Double,
    /** What is left when that share of the EQ is taken out of the measured change, RMS dB. */
    val residualDb: Double,
    /** 0 the EQ arrives, 1 only partly, 2 it does not arrive, 3 the EQ is too flat to tell. */
    val severity: Int,
    val verdict: String,
)

/**
 * Compares the measured change ([onDb] − [offDb], both smoothed) with what the EQ should do ([expectedDb]) between
 * 60 Hz and 10 kHz. A level offset is allowed (volume, preamp), so only the shape counts.
 */
fun judgeEqCheck(freqs: DoubleArray, offDb: DoubleArray, onDb: DoubleArray, expectedDb: DoubleArray): EqCheck {
    val idx = freqs.indices.filter { freqs[it] in 60.0..10000.0 }
    val d = idx.map { onDb[it] - offDb[it] }
    val e = idx.map { expectedDb[it] }
    val me = e.average(); val md = d.average()
    val ve = e.sumOf { (it - me) * (it - me) } / e.size
    if (ve < 1.0) return EqCheck(0.0, 0.0, 3, "This EQ changes the sound by less than about 1 dB, too little to check. Pick an EQ with clear bands and check again.")
    val k = idx.indices.sumOf { (e[it] - me) * (d[it] - md) } / e.size / ve
    val c = md - k * me
    val res = kotlin.math.sqrt(idx.indices.sumOf { val r = d[it] - c - k * e[it]; r * r } / idx.size)
    val pct = (k * 100).coerceIn(0.0, 150.0)
    return when {
        k >= 0.7 -> EqCheck(k, res, 0, "The EQ reaches the speakers: the sound changed by about %.0f%% of what the EQ asks for.".format(pct))
        k >= 0.3 -> EqCheck(
            k, res, 1,
            "Only about %.0f%% of the EQ reaches the speakers. Something after the phone may be adjusting the sound, or the readings were noisy: try again a step louder.".format(pct),
        )
        else -> EqCheck(
            k, res, 2,
            "The EQ is not reaching the speakers: the sound hardly changed when it was switched on. Some car systems take the sound past the phone's own EQ. Play over plain Bluetooth, or set the bands on the head unit.",
        )
    }
}


// ---------------------------------------------------------------- what plays: the tuned EQ, a flavour, the preamp

/** How the preamp keeps a boosting EQ from clipping. */
enum class PreampMode(val title: String, val detail: String) {
    SAFE("Safe", "Lowers everything by the biggest boost: never clips, but boosts sound quieter"),
    BALANCED("Balanced", "Lowers by half the biggest boost; the limiter catches the rare peak. Louder, rarely audible"),
    OFF("Off", "Full level; the limiter does all the work. Loudest, can squash bass-heavy music"),
    MANUAL("Manual", "Set the preamp yourself with the slider"),
    ;

    companion object { fun of(name: String?) = entries.firstOrNull { it.name == name } ?: SAFE }
}

/**
 * A flavour laid on top of the tuned EQ, to taste or to the kind of listening: the tune makes the system right, the
 * flavour makes it the way you want it now. Gentle starting points; never used while measuring.
 */
enum class Flavour(val title: String, val detail: String, val filters: List<EqFilter>) {
    NONE("As tuned", "Exactly the tuned sound", emptyList()),
    BASS("More bass", "+4 dB in the low bass", listOf(EqFilter(60.0, 4.0, 0.7))),
    ROCK("Rock", "Punchy bass, a little less boxiness, clearer guitars and cymbals",
        listOf(EqFilter(80.0, 3.0, 0.8), EqFilter(400.0, -1.5, 1.0), EqFilter(3000.0, 2.0, 1.0), EqFilter(10000.0, 2.0, 0.8))),
    POP("Pop", "A little more bass, presence and air", listOf(EqFilter(100.0, 2.0, 0.8), EqFilter(2500.0, 1.5, 1.0), EqFilter(10000.0, 2.0, 0.8))),
    ELECTRONIC("Electronic / hip-hop", "Deep sub-bass, cleaner low mids, some sparkle",
        listOf(EqFilter(50.0, 5.0, 0.8), EqFilter(500.0, -1.0, 1.0), EqFilter(10000.0, 1.5, 0.8))),
    ACOUSTIC("Acoustic / classical", "A touch of warmth and air, nothing hyped", listOf(EqFilter(200.0, 1.0, 0.8), EqFilter(6000.0, 1.0, 0.8))),
    SPEECH("Speech / podcasts", "Less rumble, clearer voices", listOf(EqFilter(80.0, -4.0, 0.7), EqFilter(250.0, -1.0, 1.0), EqFilter(3000.0, 3.0, 1.2), EqFilter(10000.0, -2.0, 0.8))),
    LOUDNESS("Low volume", "More bass and treble so quiet listening stays full", listOf(EqFilter(60.0, 6.0, 0.7), EqFilter(10000.0, 4.0, 0.7))),
    NIGHT("Late night", "Less bass, voices kept clear", listOf(EqFilter(60.0, -3.0, 0.7), EqFilter(2500.0, 1.5, 1.0))),
    ;

    companion object { fun of(name: String?) = entries.firstOrNull { it.name == name } ?: NONE }
}

/**
 * The EQ AutoTune sends to the TV or PC: the home theatre's [base] EQ plus the [flavour], under one safe preamp. A
 * flavour only plays: every test that plays through the TV's EQ gets [base] alone (2.25).
 */
fun companionChain(base: List<EqFilter>, flavour: Flavour): EqChain {
    val all = (base + flavour.filters).sortedBy { it.freqHz }
    return EqChain(all, EqChain.withSafePreamp(all).preampDb)
}

/** EQ bands as one line ("f,g,q;f,g,q"), to keep the companion's EQ for the widget. */
fun filtersText(f: List<EqFilter>): String = f.joinToString(";") { String.format(java.util.Locale.US, "%.2f,%.2f,%.3f", it.freqHz, it.gainDb, it.q) }

fun filtersFrom(text: String?): List<EqFilter> = text.orEmpty().split(';').mapNotNull { p ->
    val v = p.split(',').mapNotNull { it.trim().toDoubleOrNull() }
    if (v.size == 3 && v[0] > 0 && v[2] > 0) EqFilter(v[0], v[1], v[2]) else null
}

/** The next flavour for a widget key that steps through them, back to "As tuned" after the last. */
fun nextFlavour(f: Flavour): Flavour = Flavour.entries[(f.ordinal + 1) % Flavour.entries.size]

/**
 * When the phone tries the remembered TV or PC again after the link dropped: [attempt] 0, 1, 2 ... gives 2, 4, 8, 16,
 * then every 30 s; null after [giveUpMs] of trying (the page or the widget starts it again).
 */
fun reconnectDelayMs(attempt: Int, triedMs: Long, giveUpMs: Long = 10 * 60_000L): Long? =
    if (triedMs >= giveUpMs) null else minOf(30_000L, 2_000L shl attempt.coerceIn(0, 4))

/** The manual preamp's range: down to −15 dB, and up to +6 dB for a quiet system (the limiter catches the peaks). */
const val PREAMP_MIN = -15.0
const val PREAMP_MAX = 6.0

/** The chain that plays: [filters] (the EQ in use) plus the flavour, with the preamp the mode asks for. */
fun playChain(filters: List<EqFilter>, flavour: Flavour, mode: PreampMode, manualDb: Double, grid: dev.autotune.dsp.FreqGrid = dev.autotune.dsp.FreqGrid()): EqChain {
    val f = (filters + flavour.filters).sortedBy { it.freqHz }
    val peak = (grid.freqs.maxOfOrNull { fr -> f.sumOf { it.magnitudeDb(fr) } } ?: 0.0).coerceAtLeast(0.0)
    val pre = when (mode) {
        PreampMode.SAFE -> if (peak > 0.0) -(peak + 0.3) else 0.0
        PreampMode.BALANCED -> -(peak * 0.5)
        PreampMode.OFF -> 0.0
        PreampMode.MANUAL -> manualDb.coerceIn(PREAMP_MIN, PREAMP_MAX)
    }
    return EqChain(f, pre)
}

// ---------------------------------------------------------------- how the speakers followed the EQ

/** One octave: what the EQ asked for there and what the mic heard change (level-matched). */
class BandFollow(val centreHz: Double, val askedDb: Double, val gotDb: Double)

class EqFollow(
    /** Share of the whole EQ that showed up (least squares), or null when the EQ was too flat to tell. */
    val share: Double?,
    val bands: List<BandFollow>,
    /** Boosts below this frequency did nothing: the speakers do not play that low. Null when they followed. */
    val deafBelowHz: Double?,
    val summary: String,
)

private val OCTAVES = listOf(31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0)

/**
 * Compares a run with the stock run, octave by octave: what [applied] asked for against what the mic heard change.
 * Finds boosts the speakers could not follow at the bottom end (the usual case: a boost below what the speakers play).
 */
fun eqFollow(stockDb: DoubleArray, runDb: DoubleArray, applied: List<EqFilter>, grid: dev.autotune.dsp.FreqGrid): EqFollow? {
    if (applied.isEmpty() || stockDb.size != grid.size || runDb.size != grid.size) return null
    val st = grid.smoothOctave(stockDb, 3.0)
    val rn = grid.smoothOctave(runDb, 3.0)
    val asked = DoubleArray(grid.size) { i -> applied.sumOf { it.magnitudeDb(grid.freqs[i]) } }
    // overall level changes (volume, preamp) are not EQ: match the levels over 250 Hz-2.5 kHz
    val ref = grid.freqs.indices.filter { grid.freqs[it] in 250.0..2500.0 }
    val shift = ref.sumOf { (rn[it] - st[it]) - asked[it] } / ref.size
    val bands = OCTAVES.mapNotNull { c ->
        val idx = grid.freqs.indices.filter { grid.freqs[it] in c / 1.414..c * 1.414 }
        if (idx.isEmpty()) null else BandFollow(c, idx.sumOf { asked[it] } / idx.size, idx.sumOf { rn[it] - st[it] - shift } / idx.size)
    }
    val share = judgeEqCheck(grid.freqs, st, rn, asked).takeIf { it.severity != 3 }?.effect
    // boosts at the bottom that the speakers ignored
    var deaf: Double? = null
    for (b in bands) {
        if (b.askedDb >= 1.5 && b.gotDb < 0.3 * b.askedDb) deaf = b.centreHz * 1.414 else break
    }
    val summary = buildString {
        if (share != null) append("The sound followed about %.0f%% of the EQ.".format((share * 100).coerceIn(0.0, 150.0)))
        deaf?.let { append(" Boosts below about %.0f Hz did nothing: the speakers do not play that low, so AutoTune stops boosting there.".format(it)) }
    }.trim()
    return EqFollow(share, bands, deaf, summary)
}

// ---------------------------------------------------------------- further tests worth doing

enum class CheckAction { REMEASURE_STOCK, MORE_SPOTS, REPEAT, EQ_CHECK, NONE }

class CheckSuggestion(val title: String, val why: String, val action: CheckAction)

/**
 * Tests that would make the result more trustworthy, from what the readings show: a weak stock reading, a single mic
 * spot in a car, an EQ the sound did not follow, a run far from what was predicted with no repeat to compare.
 */
fun suggestChecks(
    runs: List<SavedRun>, isCar: Boolean, spots: Int, follow: EqFollow?, predictedLatestDb: Double?,
): List<CheckSuggestion> {
    val out = ArrayList<CheckSuggestion>()
    val stock = runs.firstOrNull() ?: return out
    if (stock.warnings.any { "quiet" in it || "signal-to-noise" in it.lowercase() || "barely heard" in it }) {
        out += CheckSuggestion("Measure the stock again, a step louder", "The stock reading was weak, and every suggestion is built on it.", CheckAction.REMEASURE_STOCK)
    }
    if (isCar && spots < 3) {
        out += CheckSuggestion("Use 3 mic spots", "In a car the response changes with every centimetre; averaging three spots keeps one unlucky spot from steering the EQ.", CheckAction.MORE_SPOTS)
    }
    if (runs.size >= 2) {
        val latest = runs.last()
        follow?.share?.let { sh ->
            if (sh < 0.6) out += CheckSuggestion("Check the EQ reaches the speakers", "The sound followed only about %.0f%% of the EQ.".format((sh * 100).coerceAtLeast(0.0)), CheckAction.EQ_CHECK)
        }
        val repeated = runs.any { it.label.contains("repeat") }
        if (!repeated && predictedLatestDb != null && latest.rmsDb > predictedLatestDb + 1.5) {
            out += CheckSuggestion(
                "Measure again with nothing changed",
                "${latest.label} came out %.1f dB from the target where about %.1f dB was expected. A repeat shows whether the reading or the mic spot moved.".format(latest.rmsDb, predictedLatestDb),
                CheckAction.REPEAT,
            )
        }
        follow?.deafBelowHz?.let {
            out += CheckSuggestion("Bass below %.0f Hz is out of reach".format(it), "The speakers did not follow boosts down there. A subwoofer, or its level, is the fix; EQ is not.", CheckAction.NONE)
        }
    }
    return out
}

// ---------------------------------------------------------------- navigation (1.21)

/** The bottom bar, start to end, with Tune (the main action) raised in the centre. Names of `ui.Tab`. */
val NAV_ORDER = listOf("TESTS", "EQ", "MEASURE", "LIVE", "SETTINGS")

/**
 * Which way a change of tab slides: +1 when the new tab sits after the old one on the bar, -1 before it, 0 for the
 * same tab or one not on the bar. Left and right therefore always mean something.
 */
fun navSlide(from: String, to: String): Int {
    val a = NAV_ORDER.indexOf(from)
    val b = NAV_ORDER.indexOf(to)
    if (a < 0 || b < 0) return 0
    return b.compareTo(a)
}

/** Which way the Tune workflow slides between two steps: forward +1, back -1. */
fun stepSlide(from: TuneStep, to: TuneStep): Int = to.ordinal.compareTo(from.ordinal)

/** The tab a widget, shortcut or intent asks for ("eq", "live", "settings"; anything else opens Tune). */
/** A curve's level at [f] (Hz), read between its points on the log-frequency axis, for the chart's cursor. */
fun levelAt(freqs: DoubleArray, values: DoubleArray, f: Double): Double {
    if (freqs.isEmpty() || values.size != freqs.size) return 0.0
    if (f <= freqs.first()) return values.first()
    if (f >= freqs.last()) return values.last()
    var i = 1
    while (freqs[i] < f) i++
    val t = (kotlin.math.ln(f / freqs[i - 1]) / kotlin.math.ln(freqs[i] / freqs[i - 1])).coerceIn(0.0, 1.0)
    return values[i - 1] + (values[i] - values[i - 1]) * t
}

/** The cursor's frequency as the chart says it: "63 Hz", "1.2 kHz". */
/**
 * Where the cursor's bubble starts on a chart whose plot ends at [right]: right of the line at [cx] when it fits there,
 * else left of it, and never past either edge, so its text is never cut off.
 */
fun bubbleX(cx: Float, width: Float, right: Float, gap: Float): Float {
    val x = if (cx + gap + width < right) cx + gap else cx - gap - width
    return x.coerceIn(0f, (right - width).coerceAtLeast(0f))
}

fun cursorFreqText(f: Double): String =
    if (f >= 1000) String.format(java.util.Locale.US, "%.1f kHz", f / 1000) else String.format(java.util.Locale.US, "%.0f Hz", f)

/** Whether the screen may turn sideways: only the EQ and Live tabs themselves, with no page over them and nothing measuring. */
fun turnsSideways(tab: String, pageOpen: Boolean, measuring: Boolean): Boolean = (tab == "EQ" || tab == "LIVE") && !pageOpen && !measuring

/** How the screen may turn: [UPRIGHT] is portrait either way up (so the mic can point up); [FREE] also allows sideways. */
enum class Turn { UPRIGHT, FREE }

/**
 * The app stays upright, but either way up whatever the auto-rotate setting says, so the phone can be flipped to put the
 * mic on top. It turns sideways only (a) on a graph shown full screen, always, or (b) on a screen made for it (EQ, Live)
 * when the phone's auto-rotate is on.
 */
fun turnFor(zoomOpen: Boolean, sidewaysScreen: Boolean, autoRotate: Boolean): Turn =
    if (zoomOpen || (sidewaysScreen && autoRotate)) Turn.FREE else Turn.UPRIGHT

/** The half-ranges (dB either side of the target) the live bars can be drawn at. */
val RTA_RANGES = doubleArrayOf(15.0, 30.0, 45.0, 60.0)

/**
 * The half-range for the live bars: the smallest of [RTA_RANGES] that holds [reach] (the largest distance of any bar from
 * the target, plus 1 dB of room). It widens at once, so nothing is ever cut off, and narrows one step at a time, only once
 * the bars would fit the smaller range with a quarter to spare, so the scale does not flicker with the music.
 */
fun rtaHalfRange(reach: Double, current: Double): Double {
    val need = RTA_RANGES.firstOrNull { it >= reach + 1.0 } ?: RTA_RANGES.last()
    if (need >= current) return need
    val i = RTA_RANGES.indexOfFirst { it >= current }.let { if (it < 0) RTA_RANGES.size - 1 else it }
    val lower = RTA_RANGES[(i - 1).coerceAtLeast(0)]
    return if (reach + 1.0 <= lower * 0.75) lower.coerceAtLeast(need) else current
}

fun requestedTab(request: String): String = when (request.lowercase()) {
    "eq" -> "EQ"
    "live" -> "LIVE"
    "settings" -> "SETTINGS"
    "tests" -> "TESTS"
    else -> "MEASURE"
}

// ---------------------------------------------------------------- EQ picker (1.22)

private val AUTO_TEST_NAME = Regex("""^(.+?) test, (\d{1,2} \S+ \d{1,2}:\d{2})(?: \((\d+)\))?$""")

/** A target's name without its bracketed note: "Car, Harman-style (+8 dB bass)" -> "Car, Harman-style". */
fun shortTarget(target: String): String = target.replace(Regex("""\s*\([^)]*\)"""), "").trim()

/**
 * The heading and the line under it for a test in the EQ picker. An automatic name ("<target> test, 5 Nov 01:52",
 * maybe with " (2)") becomes the date over the short target; a name the user typed stays, over the short target.
 */
fun shortTestName(name: String, target: String): Pair<String, String?> {
    val m = AUTO_TEST_NAME.matchEntire(name.trim())
    if (m != null) {
        val (t, date, n) = m.destructured
        return (if (n.isNotEmpty()) "$date ($n)" else date) to shortTarget(t)
    }
    val sub = shortTarget(target).takeIf { it.isNotBlank() && !name.contains(it) }
    return name to sub
}

/**
 * An EQ's name in the pickers: the system it is for (the device it was tuned on, else the test's short name), never
 * the target; [date] is added when another test has the same name.
 */
fun eqTitle(testName: String, device: String, target: String, sameAsAnother: Boolean, date: String): String {
    // "Bluetooth: F-150" is the F-150
    val base = device.substringAfter(": ").trim().ifBlank { shortTestName(testName, target).first }
    return if (sameAsAnother) "$base · $date" else base
}

/** The line under an EQ's name: the run's note when it has one, else how far from the target it measured and when. */
fun eqSubline(note: String?, db: Double?, date: String?, fallback: String?): String? = when {
    !note.isNullOrBlank() -> note.trim()
    db != null -> String.format(java.util.Locale.US, "%.1f dB from target", db) + (date?.let { " · $it" } ?: "")
    else -> listOfNotNull(fallback, date).joinToString(" · ").ifBlank { null }
}

// ---------------------------------------------------------------- loud EQ (dynamic EQ for high volume)

/** When the loud EQ comes in. It only plays: measurements never use it. */
enum class LoudMode(val title: String, val detail: String) {
    OFF("Off", "One EQ at every volume"),
    VOLUME("Follow the volume", "Comes in as you turn up. The button and volume keys still work"),
    BUTTON("Button only", "Only when you switch it on: notification, quick tile or volume keys"),
    LEVEL("Follow the sound level", "Listens with the phone's mic while music plays and comes in when it gets loud"),
    ;

    companion object { fun of(name: String?) = entries.firstOrNull { it.name == name } ?: OFF }
}

/** THD above this, at a loud reading, means the speakers are being pushed too hard at [f]. */
fun loudLimitPct(f: Double): Double = when {
    f < 200.0 -> 6.0
    f < 2500.0 -> 3.0
    else -> 2.0
}

private val LOUD_OCTAVES = listOf(31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0)

/**
 * Cuts for loud listening from the distortion of a reading made at a loud volume: one octave-wide cut per octave whose
 * THD is over [loudLimitPct]. Harmonics fall faster than the level (2 dB per dB for the 3rd), so the cut is 2/3 of the
 * excess, at most 6 dB. Empty when nothing distorts.
 */
fun loudCutsFromDistortion(freqs: DoubleArray, thdPct: DoubleArray): List<EqFilter> {
    if (freqs.size != thdPct.size) return emptyList()
    return LOUD_OCTAVES.mapNotNull { c ->
        val v = freqs.indices.filter { freqs[it] in c / 1.414..c * 1.414 && thdPct[it].isFinite() && thdPct[it] > 0.0 }.map { thdPct[it] }.sorted()
        if (v.size < 2) return@mapNotNull null
        val median = v[v.size / 2]
        val excessDb = 20.0 * log10(median / loudLimitPct(c))
        val cut = (Math.round(excessDb / 1.5 * 2.0) / 2.0).coerceIn(0.0, 6.0)
        if (cut < 1.0) null else EqFilter(c, -cut, 1.4)
    }
}

/** The safe loud EQ when there is no loud reading: less of the deep bass small speakers can't play loud, a softer 3.5 kHz. */
val LOUD_DEFAULT_CUTS = listOf(EqFilter(40.0, -3.0, 0.7), EqFilter(3500.0, -1.5, 1.0))

/**
 * Everything the loud EQ changes at full strength, on top of [play] (the EQ that plays, flavour included): the
 * distortion cuts (or [LOUD_DEFAULT_CUTS] when there is no reading), and 60% of every boost below 150 Hz or above 5 kHz
 * taken back, since boosts are what run out of room first. Only cuts, each at most 6 dB.
 */
fun loudDelta(play: List<EqFilter>, cuts: List<EqFilter>?): List<EqFilter> {
    val pullBack = play.filter { it.gainDb > 0.5 && (it.freqHz < 150.0 || it.freqHz > 5000.0) }
        .map { EqFilter(it.freqHz, -(it.gainDb * 0.6).coerceAtMost(6.0), it.q) }
    return ((cuts ?: LOUD_DEFAULT_CUTS).map { EqFilter(it.freqHz, it.gainDb.coerceIn(-6.0, 0.0), it.q) } + pullBack)
        .filter { it.gainDb < 0.0 }.sortedBy { it.freqHz }
}

/** How much of the loud EQ plays at [volume] (0..1): none up to [start], all of it at full volume, smooth between. */
fun loudAmount(volume: Double, start: Double): Double {
    val s = start.coerceIn(0.3, 0.95)
    if (volume <= s) return 0.0
    val t = ((volume - s) / (1.0 - s)).coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)
}

/** [chain] with [amount] of the loud [delta]. The preamp is kept: the loud EQ only cuts, so it can never clip. */
fun withLoud(chain: EqChain, delta: List<EqFilter>, amount: Double): EqChain {
    val a = amount.coerceIn(0.0, 1.0)
    if (a <= 0.0 || delta.isEmpty()) return chain
    return EqChain((chain.filters + delta.map { EqFilter(it.freqHz, it.gainDb * a, it.q) }).sortedBy { it.freqHz }, chain.preampDb)
}

/** Bands as text for the settings ("f,gain,q;..."), and back. Bad text reads as no bands. */
fun filtersToText(f: List<EqFilter>): String = f.joinToString(";") { "${it.freqHz},${it.gainDb},${it.q}" }
fun filtersFromText(s: String?): List<EqFilter>? = s?.let {
    runCatching { it.split(";").filter { p -> p.isNotBlank() }.map { p -> p.split(",").map { n -> n.toDouble() }.let { n -> EqFilter(n[0], n[1], n[2]) } } }.getOrNull()
}

/**
 * The volume-key switch for the loud EQ: four quick presses that alternate (down, up, down, up, or up, down, up, down)
 * within [windowMs]. It leaves the volume where it was. Holding a key gives steps in one direction, which never count.
 * An app only sees the volume change, so presses at the top or bottom of the range can't be seen.
 */
class VolumeGesture(private val windowMs: Long = 2500, private val presses: Int = 4) {
    private val steps = ArrayDeque<Pair<Long, Int>>()

    /** Feeds one volume step ([dir] +1 up, -1 down) at [timeMs]; true when the pattern is complete. */
    fun step(timeMs: Long, dir: Int): Boolean {
        if (dir == 0) return false
        val last = steps.lastOrNull()
        if (last != null && (last.second == dir || timeMs - last.first > windowMs)) steps.clear()
        steps.addLast(timeMs to dir)
        while (steps.isNotEmpty() && timeMs - steps.first().first > windowMs) steps.removeFirst()
        if (steps.size >= presses) { steps.clear(); return true }
        return false
    }
}

/** The volume check: the car's knob moved the phone's volume (at least two steps were seen) or it didn't. */
fun volumeFollows(levels: List<Int>): Boolean = levels.zipWithNext().count { (a, b) -> a != b } >= 2

// ---------------------------------------------------------------- loud EQ by sound level (the phone's mic)

/** The mic level a loud EQ by sound level starts from before the user sets one, dB (the Live tab's SPL scale). */
const val LOUD_LEVEL_DEFAULT = 85.0

/** Mic blocks quieter than this (dBFS) are silence handed out while another app holds the mic: they don't count. */
const val MIC_SILENCED_DBFS = -100.0

/** The Live tab's SPL scale for the phone's own mic: dBFS + 112 dB + the user's SPL offset. */
fun micSpl(dbfs: Double, offsetDb: Double): Double = dbfs + 112.0 + offsetDb

/**
 * The cabin level, smoothed so a drum hit doesn't count: it rises with a [attackS] time constant and falls with a
 * slower [releaseS] one, so the loud EQ doesn't pump between songs or quiet bars.
 */
class LevelFollower(private val attackS: Double = 2.0, private val releaseS: Double = 6.0) {
    var level: Double? = null
        private set

    /** Feeds one block's level [db] lasting [dtS] seconds; returns the smoothed level. Non-finite levels are skipped. */
    fun feed(db: Double, dtS: Double): Double? {
        if (!db.isFinite()) return level
        val l = level
        level = if (l == null) db else {
            val tau = if (db > l) attackS else releaseS
            l + (db - l) * (1.0 - kotlin.math.exp(-dtS / tau))
        }
        return level
    }
}

/** How much of the loud EQ plays at the cabin [levelDb]: none [rangeDb] below [loudDb], all of it at [loudDb], smooth between. */
fun levelAmount(levelDb: Double, loudDb: Double, rangeDb: Double = 6.0): Double {
    val t = ((levelDb - (loudDb - rangeDb)) / rangeDb).coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)
}

/**
 * The amount to play next, in 10% steps, changed only by 20% or more (or to none or all), so small level wobbles
 * don't rebuild the EQ every second.
 */
fun steadyAmount(current: Double, wanted: Double): Double {
    val n = Math.round(wanted.coerceIn(0.0, 1.0) * 10.0) / 10.0
    return if (n == 0.0 || n == 1.0 || kotlin.math.abs(n - current) >= 0.2 - 1e-9) n else current
}

// ---------------------------------------------------------------- result headline (1.25)

/**
 * The one-line summary that opens a result: how the latest run compares with the stock, and whether an earlier run
 * is still better. Differences under 0.3 dB count as the same.
 */
fun resultHeadline(stockDb: Double, latestDb: Double, bestDb: Double? = null, bestLabel: String? = null): String {
    val gain = stockDb - latestDb
    val head = when {
        gain > 0.3 -> "%.1f dB closer to the target than stock.".format(gain)
        gain < -0.3 -> "%.1f dB further from the target than stock.".format(-gain)
        else -> "About the same as stock."
    }
    val tail = if (bestDb != null && bestLabel != null && bestDb < latestDb - 0.3) " $bestLabel is still the best." else ""
    return head + tail
}

/** The count on the folded notes line ([dev.autotune.ui.Alerts]): "1 note", "3 notes". */
fun alertsCount(n: Int): String = if (n == 1) "1 note" else "$n notes"

// ---------------------------------------------------------------- tuning scale (1.27)

/** The end of the tuning scale for these readings: the next of 4, 8, 12, 16, 24, 32 dB above the largest. */
fun scaleMax(values: List<Double>): Double {
    val top = values.maxOrNull()?.takeIf { it.isFinite() } ?: 0.0
    return listOf(4.0, 8.0, 12.0, 16.0, 24.0, 32.0).firstOrNull { it >= top + 0.5 } ?: (Math.ceil((top + 0.5) / 8.0) * 8.0)
}

// ---------------------------------------------------------------- accent colour (1.28)

/**
 * The accent: what is live or acted on (the record label, the needle, the pilot light, the EQ). LOOK keeps the look's
 * own; the others follow Braun's own colour keys (the ET 66's yellow and green, the SK 4's red). Colours are ARGB,
 * for light and dark, each with the colour of text set on it.
 */
enum class Accent(val title: String, val light: Long, val onLight: Long, val dark: Long, val onDark: Long) {
    LOOK("As the look", 0, 0, 0, 0),
    RED("Red", 0xFFC8401AL, 0xFFFFFFFFL, 0xFFF0663AL, 0xFF1A0A03L),
    ORANGE("Orange", 0xFFC2410CL, 0xFFFFFFFFL, 0xFFFF8A3DL, 0xFF1F0B00L),
    YELLOW("Yellow", 0xFF8A6200L, 0xFFFFFFFFL, 0xFFF2C12EL, 0xFF1F1600L),
    GREEN("Green", 0xFF2F7A3AL, 0xFFFFFFFFL, 0xFF6CB866L, 0xFF0A1A08L),
    BLUE("Blue", 0xFF2456A6L, 0xFFFFFFFFL, 0xFF7FA8F0L, 0xFF061226L),
    GRAPHITE("Graphite", 0xFF353534L, 0xFFF2F2EFL, 0xFFD2D2CFL, 0xFF1B1B1BL),
    ;

    companion object { fun of(name: String?): Accent = entries.firstOrNull { it.name == name } ?: LOOK }
}

/** WCAG contrast ratio of two opaque ARGB colours (1 to 21). */
fun contrast(a: Long, b: Long): Double {
    fun lum(c: Long): Double {
        fun ch(v: Long): Double { val s = v / 255.0; return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch((c shr 16) and 0xFF) + 0.7152 * ch((c shr 8) and 0xFF) + 0.0722 * ch(c and 0xFF)
    }
    val (x, y) = lum(a) to lum(b)
    return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
}

// ---------------------------------------------------------------- looks and the palette (2.8)

/** Looks removed in 2.8 (only the Braun looks stay). A saved setting that names one opens the default look. */
val RETIRED_LOOKS = setOf("DYNO", "STUDIO", "CONSOLE", "HIFI", "VU", "SYNTH", "NAVY")

/**
 * The look the app opens with (the stored name of `Look.GRADIENT`, "Gradient edge"): on a fresh install and for a
 * saved look that is missing, retired or unknown. Asked by the owner 2026-11-09; Classic (`BRAUN`) was the default
 * before. A look the user saved by name keeps opening as saved.
 */
const val DEFAULT_LOOK = "GRADIENT"

/** The look to open for the saved name [saved]: the kept look of that name, else [fallback] (retired, unknown or none). */
fun resolveLookName(saved: String?, kept: List<String>, fallback: String = DEFAULT_LOOK): String =
    saved?.takeIf { it in kept } ?: fallback

/** The colours of the palette the user can set. [key] is the preference that stores it as "#RRGGBB". */
enum class PaletteSlot(val title: String, val key: String) {
    BODY("Body", "palBody"),
    DECK("Deck", "palDeck"),
    INK("Ink", "palInk"),
    ACCENT("Accent", "palAccent"),
    RULE("Hairline", "palRule"),
}

/** The user's own colours, opaque ARGB per slot; a slot that is not set keeps the look's own colour. */
data class Palette(val colours: Map<PaletteSlot, Long> = emptyMap()) {
    operator fun get(slot: PaletteSlot): Long? = colours[slot]
    fun with(slot: PaletteSlot, argb: Long?): Palette =
        Palette(if (argb == null) colours - slot else colours + (slot to (0xFF000000L or (argb and 0xFFFFFFL))))
    val isDefault: Boolean get() = colours.isEmpty()
}

/**
 * A colour typed by hand: "#RGB" or "#RRGGBB", the # optional, any case, spaces around ignored. Returns opaque ARGB,
 * or null for anything else (so a bad entry never reaches the theme).
 */
fun parseHexColour(text: String?): Long? {
    val t = text?.trim()?.removePrefix("#") ?: return null
    if (t.length != 3 && t.length != 6) return null
    if (!t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    val six = if (t.length == 3) t.map { "$it$it" }.joinToString("") else t
    return 0xFF000000L or six.toLong(16)
}

/** "#RRGGBB" for an ARGB colour (alpha dropped). */
fun hexColour(argb: Long): String = "#%06X".format(argb and 0xFFFFFFL)

/**
 * What a palette slot stores when the user picks "As the look" for a slot where the look has a default colour of its
 * own ([lookDefaultPalette]): the look's own colour there, not the default. It is not a hex colour, so a version
 * without look defaults reads it as not set, which is the same thing.
 */
const val PALETTE_AS_LOOK = "look"

/**
 * The saved palette over the look's [defaults], read slot by slot through [read] (the preference for a key): a
 * missing or bad value takes the default ([lookDefaultPalette]; none for most looks, so it is not set), and
 * [PALETTE_AS_LOOK] is the look's own colour.
 */
fun paletteFrom(defaults: Palette = Palette(), read: (String) -> String?): Palette =
    Palette(
        PaletteSlot.entries.mapNotNull { s ->
            val raw = read(s.key)
            val v = if (raw?.trim() == PALETTE_AS_LOOK) null else parseHexColour(raw) ?: defaults[s]
            v?.let { s to it }
        }.toMap(),
    )

/**
 * The preference value for [slot] set to [argb] (null = "As the look") over the look's [defaults]: "#RRGGBB", or
 * [PALETTE_AS_LOOK] where the look has a default there, or null to remove the key (no default: the look's own).
 */
fun paletteStoredValue(slot: PaletteSlot, argb: Long?, defaults: Palette = Palette()): String? =
    argb?.let(::hexColour) ?: if (defaults[slot] != null) PALETTE_AS_LOOK else null

/** A named colour offered in the palette's drop-downs. */
data class PaletteColour(val name: String, val argb: Long)

/** Body, deck, ink and hairline choices: Braun's whites, greys and graphites. */
val PALETTE_NEUTRALS = listOf(
    PaletteColour("White", 0xFFFFFFFFL),
    PaletteColour("Warm white", 0xFFF3F2EEL),
    PaletteColour("Paper", 0xFFE9E7E1L),
    PaletteColour("Light grey", 0xFFD5D5D2L),
    PaletteColour("Aluminium", 0xFFB9BAB8L),
    PaletteColour("Stone", 0xFF85857FL),
    PaletteColour("Slate", 0xFF5E5C57L),
    PaletteColour("Graphite", 0xFF353533L),
    PaletteColour("Charcoal", 0xFF2B2B29L),
    PaletteColour("Near black", 0xFF1C1C1BL),
    PaletteColour("Black", 0xFF121211L),
)

/** Accent choices, after Braun's colour keys. */
val PALETTE_ACCENTS = listOf(
    PaletteColour("Braun red", 0xFFBF3C18L),
    PaletteColour("Light red", 0xFFF0663AL),
    PaletteColour("Orange", 0xFFC2410CL),
    PaletteColour("Yellow", 0xFFF2C12EL),
    PaletteColour("Green", 0xFF3D7F3AL),
    PaletteColour("Blue", 0xFF2456A6L),
    PaletteColour("Graphite", 0xFF353534L),
)

fun paletteChoices(slot: PaletteSlot): List<PaletteColour> = if (slot == PaletteSlot.ACCENT) PALETTE_ACCENTS else PALETTE_NEUTRALS

private fun preset(slot: PaletteSlot, name: String): Long = paletteChoices(slot).first { it.name == name }.argb

/**
 * Gradient edge's default palette, the owner's own setting (asked 2026-11-09): body Warm white, deck White, ink Slate,
 * accent Braun red, hairline Aluminium, all presets of the drop-downs, so the editor shows their names.
 */
val GRADIENT_DEFAULT_PALETTE: Palette = Palette(
    mapOf(
        PaletteSlot.BODY to preset(PaletteSlot.BODY, "Warm white"),
        PaletteSlot.DECK to preset(PaletteSlot.DECK, "White"),
        PaletteSlot.INK to preset(PaletteSlot.INK, "Slate"),
        PaletteSlot.ACCENT to preset(PaletteSlot.ACCENT, "Braun red"),
        PaletteSlot.RULE to preset(PaletteSlot.RULE, "Aluminium"),
    ),
)

/**
 * The palette a look starts from, by its stored name: Gradient edge's [GRADIENT_DEFAULT_PALETTE], none for the other
 * looks (their own colours). A slot the user has not set takes it; Reset palette returns to it.
 */
fun lookDefaultPalette(lookName: String): Palette = if (lookName == "GRADIENT") GRADIENT_DEFAULT_PALETTE else Palette()

/** [a] mixed towards [b] by [t] (0 = a, 1 = b), per channel, opaque. */
fun mixArgb(a: Long, b: Long, t: Double): Long {
    fun ch(c: Long, sh: Int) = (c shr sh) and 0xFF
    fun m(sh: Int) = Math.round(ch(a, sh) + (ch(b, sh) - ch(a, sh)) * t.coerceIn(0.0, 1.0)) shl sh
    return 0xFF000000L or m(16) or m(8) or m(0)
}

private const val INK_DARK = 0xFF1B1B1AL
private const val INK_LIGHT = 0xFFF2F1ECL

/** The lowest contrast of [c] against each of [grounds]. */
fun minContrast(c: Long, grounds: List<Long>): Double = grounds.minOf { contrast(c, it) }

/**
 * The ink for text on [grounds]: the [wanted] ink when it reads (4.5:1 on every ground), else the look's [current]
 * ink when that reads, else near-black or near-white, whichever reads better. A palette can never make text vanish.
 */
fun readableInk(wanted: Long?, current: Long, grounds: List<Long>): Long = when {
    wanted != null && minContrast(wanted, grounds) >= 4.5 -> wanted
    minContrast(current, grounds) >= 4.5 -> current
    else -> if (minContrast(INK_DARK, grounds) >= minContrast(INK_LIGHT, grounds)) INK_DARK else INK_LIGHT
}

/** The muted ink for labels: [ink] mixed as far towards the first ground as still reads 4.5:1 on every ground. */
fun mutedInk(ink: Long, grounds: List<Long>): Long {
    var t = 0.40
    while (t > 0.0) {
        val m = mixArgb(ink, grounds.first(), t)
        if (minContrast(m, grounds) >= 4.5) return m
        t -= 0.05
    }
    return ink
}

/**
 * A status colour (good, warn, bad) that reads as small text on [grounds] (3.0): [c] itself, else darkened (or
 * lightened, whichever reaches it first) only as far as 4.5:1 needs, so green stays green; [ink] when neither does. Before, a light page kept the dark page's pale red (about 2:1).
 */
fun readableStatus(c: Long, ink: Long, grounds: List<Long>): Long {
    var t = 0.0
    while (t < 1.0) {
        for (end in listOf(0xFF000000L, 0xFFFFFFFFL)) {
            val m = mixArgb(c, end, t)
            if (minContrast(m, grounds) >= 4.5) return m
        }
        t += 0.05
    }
    return ink
}

/** The text colour on an accent key: white or near-black, whichever reads better on [accent]. */
fun onAccent(accent: Long): Long = if (contrast(0xFFFFFFFFL, accent) >= contrast(INK_DARK, accent)) 0xFFFFFFFFL else INK_DARK

/** Where a palette ink reads (4.5:1): on every surface text sits on, on some of them, or on none. */
enum class InkReach { ALL, SOME, NONE }

fun inkReach(ink: Long, grounds: List<Long>): InkReach {
    val ok = grounds.count { contrast(ink, it) >= 4.5 }
    return when (ok) { grounds.size -> InkReach.ALL; 0 -> InkReach.NONE; else -> InkReach.SOME }
}

/** A dark ink: one that reads better on white than on black (the inks for light surfaces). */
fun isDarkInk(ink: Long): Boolean = contrast(ink, 0xFFFFFFFFL) >= contrast(ink, 0xFF000000L)

/** Which version of a surface carries a palette ink: the look's own, its light version or its dark version. */
enum class InkSurface { OWN, LIGHT, DARK }

/**
 * The surface a palette [ink] is drawn on where text sits on [own] (the grounds of one surface: a deck, or a body):
 * [own] when the ink reads on all of it (4.5:1); else the look's [light] version for a dark ink, or its [dark] version
 * for a light ink, when the ink reads on all of that; else [own], where the readable-ink fallback keeps text readable
 * and the Ink field says so. A surface the user set by hand ([fixed]) never changes.
 *
 * Reported again after 2.9.0: a dark ink by day reached only Classic's light decks (whose own ink is already as
 * dark), never the dark body, so the pick changed nothing that could be seen; 2.9.0 only moved surfaces at night.
 */
fun inkSurface(ink: Long?, own: List<Long>, light: List<Long>?, dark: List<Long>?, fixed: Boolean = false): InkSurface {
    if (ink == null || fixed || inkReach(ink, own) == InkReach.ALL) return InkSurface.OWN
    val (want, other) = if (isDarkInk(ink)) InkSurface.LIGHT to light else InkSurface.DARK to dark
    return if (other != null && other.isNotEmpty() && inkReach(ink, other) == InkReach.ALL) want else InkSurface.OWN
}

/** Below this contrast between two inks the text looks the same (Near black for #232321, Black for #1B1B1A). */
const val SAME_INK_CONTRAST = 1.25

/**
 * The one status line under the palette's Ink field, or null when the ink simply applies and visibly changes the
 * text. [shown] is the text colour on each surface text sits on with the palette as set, [before] the same without the
 * ink; [moved] is the surface change the ink brought (LIGHT, DARK or OWN for none).
 */
fun inkNote(ink: Long?, shown: List<Long>, before: List<Long>, moved: InkSurface = InkSurface.OWN): String? {
    if (ink == null || shown.isEmpty()) return null
    val used = shown.count { it == ink }
    return when {
        used == 0 -> "doesn't read on these colours"
        used < shown.size -> "only where it reads"
        moved == InkSurface.LIGHT -> "on light surfaces, so it reads"
        moved == InkSurface.DARK -> "on dark surfaces, so it reads"
        before.size == shown.size && before.all { contrast(it, ink) < SAME_INK_CONTRAST } -> "about the same as the look's ink"
        else -> null
    }
}

/** One palette drop-down: the names, the detail line and the swatch of each option, and the option now chosen. */
class PaletteMenu(
    val names: List<String>, val details: List<String?>, val colours: List<Long?>,
    /** The option that matches the stored colour (0 = as the look). */
    val selected: Int,
) {
    /** "Custom…": type a hex colour. */
    val customIdx: Int get() = names.lastIndex
    /** The colour option [i] stores (null = back to the look's own); only meaningful when [i] is not [customIdx]. */
    fun colourAt(i: Int): Long? = colours.getOrNull(i)
}

/**
 * The drop-down for [slot] with [now] stored: "As the look", the presets, the stored colour when it is none of them,
 * and "Custom…". The selection always points at the stored colour, so the field shows what was saved.
 */
fun paletteMenu(slot: PaletteSlot, now: Long?): PaletteMenu {
    val choices = paletteChoices(slot)
    val stored = now?.let { 0xFF000000L or (it and 0xFFFFFFL) }
    val own = stored != null && choices.none { it.argb == stored }
    val names = listOf("As the look") + choices.map { it.name } + (if (own) listOf(hexColour(stored!!)) else emptyList()) + "Custom…"
    val details = listOf<String?>(null) + choices.map { hexColour(it.argb) } + (if (own) listOf<String?>("your colour") else emptyList()) + "type a hex colour"
    val colours = listOf<Long?>(null) + choices.map { it.argb } + (if (own) listOf(stored) else emptyList()) + null
    val selected = when {
        stored == null -> 0
        own -> names.size - 2
        else -> 1 + choices.indexOfFirst { it.argb == stored }
    }
    return PaletteMenu(names, details, colours, selected)
}

/** The Tune dial's face: the first light colour among [candidates] (dark ink reads 7:1 on it), else a light grey. */
fun dialFace(candidates: List<Long>, night: Boolean): Long =
    candidates.firstOrNull { contrast(it, INK_DARK) >= 7.0 } ?: if (night) 0xFFD5D5D2L else 0xFFF3F2EEL

/** The dial's dots: the first of [inks] that is dark and reads 4.5:1 on [face], else near-black. */
fun dialDots(face: Long, inks: List<Long>): Long =
    inks.firstOrNull { contrast(it, face) >= 4.5 && contrast(it, 0xFFFFFFFFL) > contrast(it, 0xFF000000L) } ?: INK_DARK

/**
 * The system score (0-100) already worked out for run [runIdx]: the focus run's report ([focusIdx], [focusScore]),
 * one of the compared runs ([comparedIdx] with [comparedScores]), or for the stock run (index 0) the score of the
 * stock review's report card ([stockScore]). Null when none is known; nothing new is computed.
 */
fun knownScore(
    runIdx: Int, focusIdx: Int?, focusScore: Int?, comparedIdx: List<Int> = emptyList(), comparedScores: List<Int> = emptyList(),
    stockScore: Int? = null,
    allScores: List<Int> = emptyList(),
): Int? =
    if (focusIdx == runIdx && focusScore != null) focusScore
    else comparedIdx.indexOf(runIdx).takeIf { it >= 0 }?.let { comparedScores.getOrNull(it) }
        ?: stockScore?.takeIf { runIdx == 0 }
        ?: allScores.getOrNull(runIdx)?.takeIf { it >= 0 }

// ---------------------------------------------------------------- graphics play once, replay on a press or a pull (2.10, 2.30)

/** How many times a graphic's movement plays when it is shown: the header art, the Tune dial, the report meters, the charts. Once; it never loops. */
const val GRAPHIC_PLAYS = 1

/**
 * The targets a graphic's progress runs through (0 = before its movement, 1 = settled) to play the movement [plays]
 * times from [start]: forward to 1, a quick return to 0 between plays, forward again. A replay of a settled graphic
 * returns first, so every replay is [plays] whole movements.
 */
fun arrivalLegs(start: Float, plays: Int = GRAPHIC_PLAYS): List<Float> = buildList {
    if (start > 0f) add(0f)
    repeat(plays.coerceAtLeast(0)) { k -> if (k > 0) add(0f); add(1f) }
}

/** The quick return between two plays: a third of the movement, never under 180 ms; 0 when animations are off. */
fun returnMs(ms: Int): Int = if (ms <= 0) 0 else maxOf(180, ms / 3)

/** Whether a graphic counts as shown: half of it, or [minPx] of a tall one, inside the window. */
fun shownOnScreen(visiblePx: Float, fullPx: Float, minPx: Float = 160f): Boolean =
    fullPx > 0f && visiblePx > 0f && visiblePx >= minOf(fullPx * 0.5f, minPx)

/**
 * A pull past the top of a page, like a pull to refresh: the downward drag the page could not scroll because it is
 * at its top, added up over one gesture. It fires once when the pull passes [thresholdPx]; leaving the top or
 * dragging back up starts the count over, and so does the end of the gesture ([end]).
 */
class PullReplay(private val thresholdPx: Float) {
    private var pulled = 0f
    private var fired = false

    /** One drag step: [leftoverPx] the page did not scroll (positive = down), [atTop] whether it is at its top. True = replay now. */
    fun drag(leftoverPx: Float, atTop: Boolean): Boolean {
        if (!atTop || leftoverPx < 0f) { pulled = 0f; return false }
        if (leftoverPx == 0f) return false
        pulled += leftoverPx
        if (fired || pulled < thresholdPx) return false
        fired = true
        return true
    }

    fun end() { pulled = 0f; fired = false }
}

/**
 * When an item settles into place: items that appear together (a screen opening, a step changing, an answer arriving)
 * arrive one after the other, [STAGGER_STEP_MS] apart (the first straight away), at most [STAGGER_MAX_MS] in. A new
 * burst starts once nothing has appeared for [STAGGER_GAP_MS]. -1 = no arrival (animations off).
 */
fun staggerDelayMs(index: Int): Int = if (index < 0) -1 else minOf(index * STAGGER_STEP_MS, STAGGER_MAX_MS)

const val STAGGER_STEP_MS = 90
const val STAGGER_MAX_MS = 720
const val STAGGER_GAP_MS = 400L

/** The Tune dial's pulse: one wave from the centre out past the rim, [PULSE_MS] long, played [GRAPHIC_PLAYS] times. */
const val PULSE_MS = 1500

/** The radius of the pulse's front at progress [p] (0..1): from the centre (0) out a little past the [rim]. */
fun pulseFront(p: Float, rim: Float): Float = rim * 1.08f * p.coerceIn(0f, 1f)

/** How lit a hole at distance [d] from the centre is with the front at [front]: 1 on the front, 0 beyond [band] either side. */
fun pulseLight(d: Float, front: Float, band: Float): Float {
    if (band <= 0f || front <= 0f) return 0f
    return (1f - kotlin.math.abs(d - front) / band).coerceIn(0f, 1f)
}

/**
 * Whether the display's readings fit on one line at their natural [widths] with [gap] between them in [maxWidth];
 * otherwise the main reading takes a line of its own and the others share the next, so a score box is never cut.
 */
fun readingsFitOneLine(widths: List<Int>, gap: Int, maxWidth: Int): Boolean =
    widths.isEmpty() || widths.sum() + gap * (widths.size - 1) <= maxWidth

/** The bottom key's second line on a test's results page: the move the Tune result will pin, in lower case. */
fun nextLine(move: String?): String? = move?.let { "next: " + it.replaceFirstChar { c -> c.lowercase() } }

// ---------------------------------------------------------------- deleting a run (2.1)

/** Whether run [index] of [count] can be deleted on its own: any run but the stock reading (index 0). */
fun canDeleteRun(index: Int, count: Int): Boolean = index in 1 until count

/**
 * The runs ticked for the graph after run [removed] is deleted from a test that now has [newCount] runs: later runs
 * move down one, and the latest run stays shown so the graph is never empty.
 */
fun selectionAfterDelete(selected: Set<Int>, removed: Int, newCount: Int): Set<Int> {
    val moved = selected.filter { it != removed }.map { if (it > removed) it - 1 else it }.filter { it in 0 until newCount }.toSet()
    return if (newCount == 0) emptySet() else moved + (newCount - 1)
}

// ---------------------------------------------------------------- fewer stops (2.1.1)

/**
 * Whether "Apply the new suggested EQ" can skip the Apply step: on the phone routes, when the user already chose to
 * use AutoTune EQ (and it is not known to damage the sound on this phone) or to preview in the app. Setting bands on
 * the user's own equipment always shows the Apply step, because they have to see the bands to set them.
 */
fun refineGoesStraightToMeasure(phoneRoute: Boolean, way: ApplyWay, systemEqSuspect: Boolean): Boolean =
    phoneRoute && ((way == ApplyWay.AUTOTUNE_EQ && !systemEqSuspect) || way == ApplyWay.IN_APP)

// ---------------------------------------------------------------- the tall header on a fresh open (2.2.0)

/** After this long in the background, coming back counts as a fresh open: 15 minutes. */
const val FRESH_OPEN_AFTER_MS = 15L * 60 * 1000

/**
 * Whether opening the app now is a fresh open: a cold start (never backgrounded, [lastBackgroundedAtMs] null), or a
 * return after the app was in the background for [thresholdMs] or more. A clock that went backwards (a reboot between
 * the two readings) counts as fresh too. Both times come from the same monotonic clock.
 */
fun freshOpen(lastBackgroundedAtMs: Long?, nowMs: Long, thresholdMs: Long = FRESH_OPEN_AFTER_MS): Boolean =
    lastBackgroundedAtMs == null || nowMs < lastBackgroundedAtMs || nowMs - lastBackgroundedAtMs >= thresholdMs

/**
 * The screens that open with the tall header when the app comes to the front: every one of [all] on a fresh open
 * (see [freshOpen]), otherwise only those still in [current] (not yet visited since the last fresh open).
 */
fun tallOnStart(current: Set<String>, all: Set<String>, lastBackgroundedAtMs: Long?, nowMs: Long): Set<String> =
    if (freshOpen(lastBackgroundedAtMs, nowMs)) all else current

/**
 * Leaving screen [left] uses up its tall header: jumping back to it, or going Back to it, opens it compact. The
 * other screens keep theirs until they are visited.
 */
fun tallAfterLeaving(current: Set<String>, left: String): Set<String> = current - left

// ---------------------------------------------------------------- the slider row's scroll cue (2.2.0)

/**
 * What the cue on a sideways row shows: a fade and chevron on the side where more waits, and the position bar
 * (thumb start and width, both as fractions of the row). [shown] is false when everything fits.
 */
data class ScrollCue(val moreLeft: Boolean, val moreRight: Boolean, val thumbStart: Float, val thumbWidth: Float) {
    val shown: Boolean get() = moreLeft || moreRight
}

/**
 * The cue for a row scrolled to [scrollPx] of [maxScrollPx] with [viewportPx] in view. [slackPx] absorbs rounding,
 * so a row a pixel short of its end reads as at the end.
 */
fun scrollCue(scrollPx: Int, maxScrollPx: Int, viewportPx: Int, slackPx: Int = 2): ScrollCue {
    if (maxScrollPx <= slackPx || viewportPx <= 0) return ScrollCue(false, false, 0f, 1f)
    val pos = scrollPx.coerceIn(0, maxScrollPx)
    val width = viewportPx.toFloat() / (viewportPx + maxScrollPx)
    val start = (1f - width) * pos / maxScrollPx
    return ScrollCue(pos > slackPx, pos < maxScrollPx - slackPx, start, width)
}

// ---------------------------------------------------------------- the header that folds into a slim bar (2.3.0)

/**
 * How far the tall header has folded into the slim bar, 0 (tall, at the very top) to 1 (slim): the content's scroll
 * [scrollPx] over the height the header gives up, [rangePx]. The header's space is part of the content, so the full
 * header only comes back when the content is scrolled all the way to its top.
 */
fun headerProgress(scrollPx: Float, rangePx: Float): Float =
    if (rangePx <= 0f) 1f else (scrollPx / rangePx).coerceIn(0f, 1f)

/**
 * The progress the header's parts follow. With animations on it is [headerProgress]; with "Remove animations" it
 * switches: 0 until the header has scrolled away, then 1.
 */
fun headerPhase(scrollPx: Float, rangePx: Float, animate: Boolean): Float =
    if (animate) headerProgress(scrollPx, rangePx) else if (scrollPx >= rangePx) 1f else 0f

/** The full header is only shown with the content at its very top. */
fun headerFull(scrollPx: Int): Boolean = scrollPx <= 0

/** Where the header's lower edge is drawn: it follows the content up, from [tallPx] down to the slim bar's [slimPx]. */
fun headerBottomPx(scrollPx: Float, tallPx: Float, slimPx: Float): Float =
    (tallPx - scrollPx.coerceAtLeast(0f)).coerceIn(slimPx, tallPx.coerceAtLeast(slimPx))

/**
 * A ramp: 0 at or before [from], 1 at or after [to], straight between. The parts of the header fade on their own
 * stretch of the fold (the wordmark leaves before the name arrives).
 */
fun ramp(p: Float, from: Float, to: Float): Float =
    if (to <= from) (if (p >= to) 1f else 0f) else ((p - from) / (to - from)).coerceIn(0f, 1f)

/** A rectangle in pixels, for the header's graphic as it moves. */
data class HeaderRect(val x: Float, val y: Float, val w: Float, val h: Float) {
    val right: Float get() = x + w
    val bottom: Float get() = y + h
}

/**
 * The small version of the header's graphic in the slim bar: [slimH] high, the same proportions as [tall], its right
 * edge on [rowEndX] and centred on the bar's middle line [rowCentreY].
 */
fun slimArtRect(tall: HeaderRect, rowEndX: Float, rowCentreY: Float, slimH: Float): HeaderRect {
    val w = if (tall.h <= 0f) slimH else tall.w * slimH / tall.h
    return HeaderRect(rowEndX - w, rowCentreY - slimH / 2f, w, slimH)
}

/** The graphic's place at fold [p]: it shrinks and glides from [tall] to [slim], keeping its proportions. */
fun artAt(p: Float, tall: HeaderRect, slim: HeaderRect): HeaderRect {
    val t = p.coerceIn(0f, 1f)
    fun mix(a: Float, b: Float) = a + (b - a) * t
    return HeaderRect(mix(tall.x, slim.x), mix(tall.y, slim.y), mix(tall.w, slim.w), mix(tall.h, slim.h))
}

/**
 * Where a screen that opens compact starts: high enough that the header has folded into the slim bar, or where the
 * user left it if that is further down (so the content keeps its place). A screen without the header ([hasHeader]
 * false, a Tune step) keeps its scroll.
 */
fun compactOpenScroll(scrollPx: Int, rangePx: Int, hasHeader: Boolean = true): Int =
    if (!hasHeader) scrollPx else maxOf(scrollPx, rangePx.coerceAtLeast(0))

/**
 * The type size that lets the longest word of a name fit [availablePx] at [basePx]: never larger than the base, never
 * smaller than [minPx], so a long name or a large font scale wraps between words, not inside one.
 */
fun fitTitlePx(basePx: Float, longestWordPx: Float, availablePx: Float, minPx: Float): Float =
    if (longestWordPx <= 0f || longestWordPx <= availablePx) basePx
    else (basePx * availablePx / longestWordPx).coerceIn(minPx.coerceAtMost(basePx), basePx)
/** True when more players are active than before: audio just started (or came back after a route change). */
fun playbackStarted(before: Int, now: Int): Boolean = now > before

/**
 * Whether a player starting should rebuild the phone's EQ. Only after the output changed since the last build (a player
 * opening on the new output drops the effect), or when the effect is no longer running. Rebuilding on every song
 * clicked: the music played a moment without the EQ, then with it again.
 */
fun rebuildOnPlayback(started: Boolean, routeChangedSinceBuild: Boolean, effectRunning: Boolean): Boolean =
    started && (routeChangedSinceBuild || !effectRunning)

/**
 * True when media now plays on other outputs than the EQ was built on. Android lists every device again whenever the
 * EQ's service registers for device changes, and a USB mic coming or going changes the list without moving the music;
 * neither is a reason to rebuild (2.19.2 rebuilt on both: 45 rebuilds in an hour, each a short dropout). An empty
 * [now] means the phone could not say, which is not a move.
 */
fun routeMoved(before: Set<String>, now: Set<String>): Boolean = now.isNotEmpty() && before != now

/**
 * Whether AutoTune EQ, switched off but still running flat ([parked]), can be taken away now. Only with no music
 * playing: taking it away mid-song ticks (2.19.4, owner's report), since the long blocks hold ~85 ms of sound.
 */
fun letGoOfEq(parked: Boolean, musicPlaying: Boolean): Boolean = parked && !musicPlaying

/** What to say when the microphone stops delivering sound mid-measurement ([code] is AudioRecord.read's error). */
fun micStopped(code: Int, usbMic: Boolean): String =
    if (usbMic) "The USB microphone stopped during the measurement (code $code). Its plug may have come loose: check it and measure again."
    else "The microphone stopped during the measurement (code $code). Another app may have taken it: close that app and measure again."

/** Sweeps tried for one phone reading when Bluetooth pauses the sound mid-sweep (2.19.2). */
const val SWEEP_ATTEMPTS = 2

/** What a shift in the sweep's timing ([SweepCheck.stallIn]) means for the reading. */
enum class TimingVerdict { OK, AGAIN, FAIL, WARN }

/**
 * What to do when the sweep's timing shifted partway ([stalled]), in the order the causes come (owner, 2026-11-12: a
 * phone-speaker reading that clipped was failed as "Bluetooth dropped out"):
 * - a clipped recording cannot be timed (the overload smears each piece), so clipping leads and the shift is ignored;
 * - only Bluetooth pauses the sound: there it is measured again, then failed;
 * - on any other output it is noted on the reading, never blamed on Bluetooth.
 */
fun sweepTiming(stalled: Boolean, clipped: Boolean, bluetooth: Boolean, attempt: Int): TimingVerdict = when {
    !stalled || clipped -> TimingVerdict.OK
    !bluetooth -> TimingVerdict.WARN
    attempt < SWEEP_ATTEMPTS -> TimingVerdict.AGAIN
    else -> TimingVerdict.FAIL
}

/** The words for a timing shift of [ms] (negative: the sound skipped ahead), by output. */
fun stallMessage(ms: Double, bluetooth: Boolean): String {
    val what = if (ms > 0) "paused" else "skipped"
    val size = "%.0f ms".format(kotlin.math.abs(ms))
    return if (bluetooth) "The sound $what for $size during the sweep (Bluetooth dropped out), which spoils the reading. Measure again, with the phone closer to the speakers' Bluetooth."
    else "The timing moved $size partway through the sweep. If the reading looks wrong, measure again."
}

/**
 * Set up's last prerequisite before the stock reading, when this phone plays the test sound: it must reach the
 * equipment, not the phone's own speaker (owner, 2026-11-12: a "car" stock reading was taken from the phone speaker).
 * Null when it may go ahead.
 */
fun phoneSpeakerBlock(e: Equipment, phonePlays: Boolean, phoneSpeaker: Boolean): String? = when {
    !phonePlays || !phoneSpeaker -> null
    e == Equipment.CAR -> "plays through the phone's own speaker: connect the phone to the car first"
    e == Equipment.PC -> "plays through the phone's own speaker: connect it to the PC's speakers, or let the PC play our file"
    else -> "plays through the phone's own speaker: connect the phone to the speakers first"
}


// ---------------------------------------------------------------- the first-start tutorial (2.9.0)

/**
 * One card of the first-start tutorial: the opening card, the four steps of a tune ([step] 1 to 4), then what else
 * the app does ([step] 0): the TV or PC companion and the Live tab.
 */
data class TutorialCard(val key: String, val step: Int, val title: String, val text: String)

/** The tutorial, in order. [TutorialCard.key] picks the card's picture in ui/Tutorial.kt. */
val TUTORIAL_CARDS: List<TutorialCard> = listOf(
    TutorialCard("hello", 0, "Tune your speakers", "AutoTune measures your car or room with a microphone and fits an EQ that brings it to a target sound."),
    TutorialCard("measure", 1, "Measure the stock sound", "Put the mic where you sit. AutoTune plays a sweep and listens to your speakers."),
    TutorialCard("eq", 2, "Get a suggested EQ", "It compares the reading with a target curve and fits an EQ to close the gap."),
    TutorialCard("verify", 3, "Verify it", "Measure again with the EQ on. The reading shows how close you are to the target."),
    TutorialCard("keep", 4, "Keep it", "Save the EQ. It plays on the whole phone and can switch on when your car connects."),
    TutorialCard("tv", 0, "Tune a TV or PC too", "Pair AutoTune on an Android TV or a Windows PC. It plays each speaker and holds the EQ; the phone listens."),
    TutorialCard("live", 0, "Listen live", "Live shows the spectrum and level as music plays, holds the peaks and can play a test tone."),
)

/** How many of the cards are steps (all but the opening card). */
val TUTORIAL_STEPS: Int = TUTORIAL_CARDS.count { it.step > 0 }

/** The tutorial's one counter is its lights, one per card (2.32: a "step n of 4" label over them counted differently). */
fun tutorialCounter(page: Int): String = "Card ${page + 1} of ${TUTORIAL_CARDS.size}"

/** The main key under card [page]: Next, and Get started on the last card. */
fun tutorialKeyLabel(page: Int): String = if (page >= TUTORIAL_CARDS.lastIndex) "Get started" else "Next"

/** Skip is offered on every card but the last, where the main key already finishes. */
fun tutorialShowsSkip(page: Int): Boolean = page < TUTORIAL_CARDS.lastIndex

/** Where Back goes from card [page]: the card before it, or null to close the tutorial from the first card. */
fun tutorialBack(page: Int): Int? = if (page > 0) page - 1 else null

/**
 * Where card [page] is relative to the swipe, in pages: 0 when it fills the screen, +1 one page to the end, -1 one page
 * to the start. [currentPage] and [offsetFraction] are the pager's (the fraction runs towards the next page).
 */
fun tutorialPos(page: Int, currentPage: Int, offsetFraction: Float): Float = page - (currentPage + offsetFraction)

/**
 * How a card draws at [tutorialPos]: its picture and its words shift by [artShift] and [textShift] page widths on top
 * of the swipe, so the picture travels further than the words; both fade out by [alpha], and the picture shrinks to
 * [artScale]. The lit share of a card's page light is [alpha] too.
 */
data class CardMotion(val artShift: Float, val textShift: Float, val alpha: Float, val artScale: Float)

const val TUTORIAL_ART_SHIFT = 0.45f
const val TUTORIAL_TEXT_SHIFT = 0.18f
const val TUTORIAL_ART_MIN_SCALE = 0.85f

fun tutorialMotion(pos: Float): CardMotion {
    val p = pos.coerceIn(-1f, 1f)
    val away = kotlin.math.abs(p)
    return CardMotion(
        artShift = p * TUTORIAL_ART_SHIFT,
        textShift = p * TUTORIAL_TEXT_SHIFT,
        alpha = 1f - away,
        artScale = 1f - (1f - TUTORIAL_ART_MIN_SCALE) * away,
    )
}

/** How far a part of a picture has played at [tMs]: 0 before [delayMs], 1 after [durationMs] more, linear between. */
fun playPhase(tMs: Float, delayMs: Int, durationMs: Int): Float =
    if (durationMs <= 0) (if (tMs >= delayMs) 1f else 0f)
    else ((tMs - delayMs) / durationMs).coerceIn(0f, 1f)

/** How long each card's picture plays, in ms (its last part ends then). */
fun tutorialPlayMs(key: String): Int = when (key) {
    "hello" -> 1600
    "measure" -> 1900
    "eq" -> 1500
    "verify" -> 1700
    "tv" -> 2400
    "live" -> 1800
    else -> 1200
}

/** The pairing code the TV card's screen shows. */
const val TUTORIAL_TV_CODE = "4821"

/** How many of the code's digits the TV shows at [tMs]: one every 150 ms from 200 ms. */
fun tutorialTvDigits(tMs: Float): Int =
    if (tMs < 200f) 0 else (((tMs - 200f) / 150f).toInt() + 1).coerceAtMost(TUTORIAL_TV_CODE.length)

/** Which speaker the TV card plays at [tMs], after the phone has paired: 0 the left, 1 the right, null none. */
fun tutorialTvPlaying(tMs: Float): Int? = when {
    tMs >= 1000f && tMs < 1500f -> 0
    tMs >= 1500f && tMs < 2000f -> 1
    else -> null
}

/** The Live card's spectrum: this many bars. */
const val TUTORIAL_LIVE_BARS = 14

/** The Live card's meter updates 25 times a second, like a real one; its bars hold still between frames. */
private const val TUTORIAL_LIVE_FRAME_MS = 40f

private fun liveBarAt(k: Int, frameMs: Float): Float {
    val x = k / (TUTORIAL_LIVE_BARS - 1f)
    // music's usual shape: strong bass and low mids, falling towards the treble
    val base = 0.35f + 0.5f * bump(x, 0.22f, 0.22f) + 0.1f * bump(x, 0.7f, 0.1f)
    val p = ((frameMs - k * 25f) / 450f).coerceIn(0f, 1f)
    val rise = 1f - (1f - p) * (1f - p) * (1f - p)
    val wobble = 0.82f + 0.18f * kotlin.math.sin(frameMs / 170f + k * 1.3f)
    return (base * rise * wobble).coerceIn(0f, 1f)
}

/** Bar [k] of the Live card at [tMs], 0 to 1 of its height: it rises from nothing, then moves with the music. */
fun tutorialLiveBar(k: Int, tMs: Float): Float =
    liveBarAt(k, kotlin.math.floor(tMs / TUTORIAL_LIVE_FRAME_MS) * TUTORIAL_LIVE_FRAME_MS)

/** The held peak of bar [k] at [tMs]: the highest it has reached so far, as with "Hold peaks" on Live. */
fun tutorialLivePeak(k: Int, tMs: Float): Float {
    var peak = 0f
    var f = 0f
    while (f <= tMs) { peak = maxOf(peak, liveBarAt(k, f)); f += TUTORIAL_LIVE_FRAME_MS }
    return peak
}

/** The reading the Verify card shows: the stock's distance from the target, and the tuned one's. */
private const val TUTORIAL_STOCK_DB = 4.1
private const val TUTORIAL_TUNED_DB = 1.2

/** The Verify card's reading at [p] of the way from the stock to the tuned run, to a tenth of a dB. */
fun tutorialReadingDb(p: Float): Double {
    val v = TUTORIAL_STOCK_DB + (TUTORIAL_TUNED_DB - TUTORIAL_STOCK_DB) * p.coerceIn(0f, 1f)
    return Math.round(v * 10) / 10.0
}

private fun bump(x: Float, centre: Float, width: Float): Float {
    val d = (x - centre) / width
    return kotlin.math.exp(-0.5f * d * d)
}

private fun smoothstep(from: Float, to: Float, x: Float): Float {
    val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

/**
 * The demo system the tutorial's pictures draw, in dB from the target at [x] (0 to 1 across 20 Hz to 20 kHz on a log
 * scale): a car's usual stock response, with the deep bass falling away, a hump near 80 Hz, a dip near 360 Hz, some
 * harshness near 2 kHz and the top rolling off. [tuned] 1 is the same system with the EQ, closer at every point by
 * the ratio of the two readings.
 */
fun tutorialCurveDb(x: Float, tuned: Float): Float {
    val stock = -7f * (1f - smoothstep(0f, 0.1f, x)) +
        6.5f * bump(x, 0.2f, 0.07f) -
        5.5f * bump(x, 0.42f, 0.06f) +
        3.5f * bump(x, 0.68f, 0.05f) -
        4.5f * smoothstep(0.85f, 1f, x)
    val keep = 1f - tuned.coerceIn(0f, 1f) * (1f - (TUTORIAL_TUNED_DB / TUTORIAL_STOCK_DB).toFloat())
    return stock * keep
}

/** The EQ card's graphic EQ: this many faders. */
const val TUTORIAL_FADERS = 7

/** Where fader [k] sits, 0 to 1 across the same log scale as [tutorialCurveDb]. */
fun tutorialFaderX(k: Int): Float = 0.08f + 0.84f * k / (TUTORIAL_FADERS - 1)

/** Fader [k]'s gain: the stock's error at its centre turned round, cuts to -6 dB and boosts kept gentle (+3 dB). */
fun tutorialFaderDb(k: Int): Float = (-tutorialCurveDb(tutorialFaderX(k), 0f)).coerceIn(-6f, 3f)

// ---------------------------------------------------------------- the 2.32 audit: every screen and key

/** What the Tune screen offers, by the open test: a new test only; Continue as the main key; or the finished tune. */
enum class TuneHome { NEW_TEST, CONTINUE, TUNED }

/**
 * The Tune screen's keys (2.32): with an unfinished test open, Continue is the main key and a new test the smaller
 * one; a finished tune shows its Tuned card and no Continue; with no test open, the big key starts one.
 */
fun tuneHome(runCount: Int, finished: Boolean): TuneHome = when {
    runCount == 0 -> TuneHome.NEW_TEST
    finished -> TuneHome.TUNED
    else -> TuneHome.CONTINUE
}

/**
 * The open test and its finished tune, kept across an app restart (pref `openTest`, 2.32): the test, the step Continue
 * returns to, and what the last Keep put in use. Null for anything this version cannot read.
 */
data class OpenTestMemory(
    val testId: String, val resumeStep: TuneStep?, val tunedRuns: Int, val tunedRunIdx: Int, val tunedProfileId: String?, val tuned: Boolean,
) {
    fun toText(): String = listOf("1", testId, resumeStep?.name.orEmpty(), "$tunedRuns", "$tunedRunIdx", tunedProfileId.orEmpty(), if (tuned) "1" else "0").joinToString(";")

    companion object {
        fun fromText(text: String?): OpenTestMemory? {
            val p = text?.split(';') ?: return null
            if (p.size < 7 || p[0] != "1" || p[1].isBlank()) return null
            return runCatching {
                OpenTestMemory(
                    p[1], TuneStep.entries.firstOrNull { it.name == p[2] }?.takeIf { it in RESUMABLE },
                    p[3].toInt(), p[4].toInt(), p[5].ifBlank { null }, p[6] == "1",
                )
            }.getOrNull()
        }
    }
}

/** "1 system", "2 systems". */
fun countText(n: Int, one: String, many: String = one + "s"): String = "$n ${if (n == 1) one else many}"

/**
 * Whether the round "more below" key shows: more than [thresholdPx] of content lies past the bottom edge. With the
 * content's own height ([contentPx]) and the viewport's known, the room kept for the header to fold, which hides
 * nothing, does not count (2.32: an empty Tests list showed the key with nothing below); unknown (-1), the scroll left.
 */
fun showsMoreBelow(scrollPx: Int, maxPx: Int, contentPx: Int, viewportPx: Int, thresholdPx: Int): Boolean {
    val left = maxPx - scrollPx
    if (contentPx < 0 || viewportPx <= 0) return left > thresholdPx
    return minOf(left, contentPx - viewportPx - scrollPx) > thresholdPx
}

/** The prediction is drawn only when it differs from the run it starts from by more than [tolDb] RMS (2.32: after Keep the two lay on each other). */
fun predictionDiffers(base: DoubleArray, predicted: DoubleArray, tolDb: Double = 1.0): Boolean {
    val n = minOf(base.size, predicted.size)
    if (n == 0) return false
    val rms = kotlin.math.sqrt((0 until n).sumOf { (predicted[it] - base[it]).let { d -> d * d } } / n)
    return rms > tolDb
}

/** Result draws the next suggested EQ only when the advice is to go on with it, not when it is to keep and finish (2.32). */
fun drawsNextEq(move: NextMove?): Boolean = move != NextMove.KEEP_LATEST && move != NextMove.KEEP_BEST

/**
 * The ways to apply the suggested EQ on Refine, the recommended one first (2.32: one list, the first pinned):
 * a phone route offers the phone's EQ, the app's preview and the equipment; the phone's EQ goes after the preview when
 * it damaged the treble before ([systemEqSuspect]); the equipment comes first when [equipmentFirst] (another device
 * plays the test sound, a round already applied there, or the phone's EQ does not reach this output).
 */
fun applyWays(phoneRoute: Boolean, equipmentFirst: Boolean, systemEqSuspect: Boolean): List<ApplyWay> {
    if (!phoneRoute) return listOf(ApplyWay.EQUIPMENT)
    val phone = if (systemEqSuspect) listOf(ApplyWay.IN_APP, ApplyWay.AUTOTUNE_EQ) else listOf(ApplyWay.AUTOTUNE_EQ, ApplyWay.IN_APP)
    return if (equipmentFirst) listOf(ApplyWay.EQUIPMENT) + phone else phone + ApplyWay.EQUIPMENT
}

/** The key for one way to apply, and its one-line fact (2.32). [device] names the equipment ("the head unit"). */
fun applyWayText(way: ApplyWay, device: String): Pair<String, String> = when (way) {
    ApplyWay.AUTOTUNE_EQ -> "Use the phone's EQ and measure" to "every app, kept after tuning"
    ApplyWay.IN_APP -> "Preview in the app and measure" to "this measurement only"
    ApplyWay.EQUIPMENT -> "Set it on $device" to "you enter the bands there"
    ApplyWay.NONE -> "Measure again" to "nothing changes"
}

/** What a device the EQ is set on is called on Refine. */
fun equipmentDevice(e: Equipment): String = when (e) {
    Equipment.CAR -> "the head unit"
    Equipment.HOME -> "the home theatre"
    Equipment.PC -> "the PC"
    Equipment.OTHER -> "the speaker"
}

/**
 * The EQ tab's notes on the EQ: the one about another EQ app's preamp only when the EQ goes to other equipment
 * ([forOtherEquipment]), never while AutoTune's own EQ plays it (2.32).
 */
fun eqTabNotes(warnings: List<String>, forOtherEquipment: Boolean): List<String> =
    if (forOtherEquipment) warnings else warnings.filter { !it.startsWith("If your EQ app has no preamp") }

/** Settings › Microphone's calibration line, or null for the phone's own mic, which has no file to load (2.32). */
fun calibrationLine(phoneMic: Boolean, name: String?, info: String?): Pair<Boolean, String>? = when {
    name != null -> true to "$name (${info ?: ""})".replace(" ()", "")
    phoneMic -> null
    else -> false to "No calibration loaded"
}

/** How long Connect waits with nothing found before it offers the address in Simple (2.32). */
const val OFFER_ADDRESS_AFTER_MS = 6000L

/** The address field shows in Advanced, or in Simple once nothing has been found for [OFFER_ADDRESS_AFTER_MS]. */
fun offersAddress(advanced: Boolean, foundNone: Boolean, lookingMs: Long): Boolean =
    advanced || (foundNone && lookingMs >= OFFER_ADDRESS_AFTER_MS)

/** The Connect page's title (2.32): what is connected, by the TV or PC once known, else by what Set up picked. */
fun connectTitle(connectedKind: String?, picked: Equipment?): String = when {
    connectedKind == "PC" -> "PC speakers"
    connectedKind != null -> "Home theatre"
    picked == Equipment.PC -> "PC speakers"
    picked == Equipment.HOME -> "Home theatre"
    else -> "TV or PC"
}

/** Seconds the measuring screen counts down before the next mic spot starts by itself (2.32). */
const val NEXT_SPOT_SECONDS = 5

/** Whole seconds left of the countdown that started at [startMs]; 0 when it is time to measure. */
fun countdownLeft(startMs: Long, nowMs: Long, seconds: Int = NEXT_SPOT_SECONDS): Int =
    (seconds - ((nowMs - startMs).coerceAtLeast(0) / 1000).toInt()).coerceAtLeast(0)

/** Set up's line about the mic spots in Simple, said before measuring (2.32): "3 mic spots: move the mic between them". */
fun spotsLine(spots: Int, byItself: Boolean = true): String? = when {
    spots <= 1 -> null
    byItself -> "$spots mic spots · each starts by itself"
    else -> "$spots mic spots"
}

/** What a good stock reading needs, in one line where it is started (3.0: it was only in an info bubble). */
fun stockNeeds(e: Equipment): String = when (e) {
    Equipment.CAR -> "engine off · car EQ flat · mic at your head"
    Equipment.PC -> "sound effects off · mic at your head"
    Equipment.HOME -> "sound modes off · quiet room · mic at your seat"
    Equipment.OTHER -> "speaker EQ flat · quiet room · mic at your seat"
}

/** The measuring screen's standing line on a route another device plays: what to do until the beeps, then keep still. */
fun otherDeviceLine(heard: Boolean, device: String): String =
    if (heard) "Keep still and quiet while the sweep plays." else "Play the file on $device now."

/** The measuring screen's line between spots, said once: "spot 1 of 3 done". */
fun spotDoneText(spot: Int, spots: Int): String = "spot $spot of $spots done"

/** Every check passed: Simple folds them into one line that opens the list (2.32). */
fun allChecksPassed(states: List<Int>): Boolean = states.isNotEmpty() && states.all { it == 1 }

// ---------------------------------------------------------------- Live equaliser (2.35.0)

/** Where Live's equaliser starts when there is no EQ yet: eight flat bands, an octave apart. */
val LIVE_BAND_CENTRES = listOf(63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0)

/** The bands Live's equaliser edits: the EQ in use as it is, or eight flat bands when there is none. */
fun liveBandsStart(current: List<dev.autotune.dsp.EqFilter>): List<dev.autotune.dsp.EqFilter> =
    current.ifEmpty { LIVE_BAND_CENTRES.map { dev.autotune.dsp.EqFilter(it, 0.0, 1.4) } }

/**
 * Slides band [i] to [hz] (held to 20 Hz - 20 kHz) and keeps the bands in order of frequency, so the faders stay in
 * order as one is dragged past its neighbour. Returns the new list and where the moved band now is.
 */
fun slideBand(list: List<dev.autotune.dsp.EqFilter>, i: Int, hz: Double): Pair<List<dev.autotune.dsp.EqFilter>, Int> {
    val moved = list[i].copy(freqHz = hz.coerceIn(20.0, 20000.0))
    val sorted = list.mapIndexed { k, f -> (if (k == i) moved else f) to (k == i) }.sortedBy { it.first.freqHz }
    return sorted.map { it.first } to sorted.indexOfFirst { it.second }
}
// ---------------------------------------------------------------- the second audit (2.36): leftover EQs, Back, the TV or PC page

/** The EQ Keep made for test [testId], if any (one per test). */
fun keptEqOf(profiles: List<EqProfile>, testId: String): EqProfile? = profiles.firstOrNull { it.kept && it.testId == testId }

/**
 * Ties older profiles to their tests by id, once (2.36): a profile from a tune that has no test id takes the id of the
 * test with its test name; a kept EQ takes the test's name as its own ("Car", not "Car · tuned (Run 1)"), numbered
 * when another saved EQ has it. Ids never change, so automatic switching and the widgets keep working. Unmatched
 * profiles stay as they are (their test is gone).
 */
fun tieProfilesToTests(profiles: List<EqProfile>, tests: List<Pair<String, String>>): List<EqProfile> {
    val out = profiles.toMutableList()
    for (i in out.indices) {
        val p = out[i]
        if (!p.fromTuning || p.testId.isNotBlank() || p.test.isBlank()) continue
        val id = tests.firstOrNull { it.second == p.test }?.first ?: continue
        val name = if (p.kept) numberedName(p.test, out.filterIndexed { k, _ -> k != i }.map { it.name }.toSet()) else p.name
        out[i] = p.copy(testId = id, name = name)
    }
    return out
}

/** The profiles left when test [testId] is deleted: its kept EQ goes; EQs saved by hand stay. Second: the ids removed. */
fun profilesAfterTestDelete(profiles: List<EqProfile>, testId: String): Pair<List<EqProfile>, Set<String>> {
    val gone = profiles.filter { it.kept && it.testId == testId }.map { it.id }.toSet()
    return profiles.filter { it.id !in gone } to gone
}

/** Whether the EQ picked ([EqChoice.key]) came from test [testId] or from one of the [removed] profiles. */
fun pickFromTest(pick: String, testId: String, removed: Set<String>): Boolean {
    val p = pick.split(':')
    return when (p[0]) {
        "suggest", "run", "ai" -> p.getOrNull(1) == testId
        "profile" -> p.getOrNull(1) in removed
        else -> false
    }
}

/** A saved EQ's second line (2.36): how close it came and when, never "Tuned · Connected to my phone · measured in Run 1". */
fun savedEqLine(db: Double?, date: String, bands: Int): String =
    (if (db != null) "%.1f dB from target".format(db) else countText(bands, "band")) + " · " + date

/** The status under the EQ's switch: a problem only; "EQ updated", "On: …" and "EQ off." are not shown (2.36). */
fun eqStatusShown(msg: String?): String? =
    msg?.takeIf { it.isNotBlank() && !it.startsWith("EQ updated") && !it.startsWith("On:") && !it.startsWith("On,") && it != "EQ off." }

/** What Back does on the measuring screen (2.36): ask before measured spots are dropped, else stop or close. */
enum class MeasureBack { ASK, STOP, CLOSE }

/** Spots measured and not yet saved: [spot] is the one measuring, or the one just done between spots. */
fun spotsMeasured(stage: MeasureStage, spot: Int): Int = if (stage == MeasureStage.SPOT_DONE) spot else spot - 1

fun measureBack(stage: MeasureStage, busy: Boolean, spot: Int): MeasureBack = when {
    (busy || stage == MeasureStage.SPOT_DONE) && spotsMeasured(stage, spot) > 0 -> MeasureBack.ASK
    busy -> MeasureBack.STOP
    else -> MeasureBack.CLOSE
}

/** The question's one line: "Spot 1 is measured and is dropped." */
fun dropSpotsText(n: Int): String = if (n == 1) "Spot 1 is measured and is dropped." else "Spots 1-$n are measured and are dropped."

/**
 * Set up on equipment used before goes straight to its sound screen, "as last time" (2.36): when the phone measures
 * it ([installed] false for a TV or PC). First time, or with AutoTune on the TV or PC, Set up asks as before.
 */
fun setupStartsAtSound(usedBefore: Boolean, e: Equipment, installed: Boolean): Boolean =
    usedBefore && !(e.companion != null && installed)

/** The fact on the sound screen when Set up started there: "car · as last time". */
fun asLastTime(e: Equipment): String = equipmentName(e).lowercase() + " · as last time"

/** The Result key when the advice is to keep (2.36): "Done", and what it keeps on its second line; null otherwise. */
fun keepKey(move: NextMove?, bestLabel: String?): Pair<String, String>? = when (move) {
    NextMove.KEEP_LATEST -> "Done" to "keeps this EQ"
    NextMove.KEEP_BEST -> "Done" to "keeps the EQ of ${bestLabel ?: "the best run"}"
    else -> null
}

/** What the Connect page calls the device: the one remembered, else what Set up picked ("the TV", "the PC"). */
fun connectDevice(remembered: String?, picked: Equipment?): String = remembered?.takeIf { it.isNotBlank() } ?: when (picked) {
    Equipment.PC -> "the PC"
    Equipment.HOME -> "the TV"
    else -> "the TV or PC"
}

/** The Connect page's three status lines, each ticked when done (2.36): open there, found on this Wi-Fi, code entered. */
fun connectSteps(device: String, found: Boolean, codeLength: Int): List<Pair<String, Boolean>> = listOf(
    "AutoTune open on $device" to found,
    "found on this Wi-Fi" to found,
    "code entered" to (codeLength == 4),
)

/** The home theatres' list title by what is tuned (2.36): a PC's speakers are not a home theatre. */
fun theatreListTitle(pc: Boolean): String = if (pc) "PC speakers" else "Home theatres"

/** One home theatre in the list: what it is called and the TV or PC it belongs to (null before its first run). */
data class TheatreEntry(val id: String, val name: String, val owner: String?)

/**
 * The home theatres to list (2.36): connected, only that device's (never another's results); not connected, grouped
 * under each device's name, newest group first as listed, those with no device last.
 */
fun theatreGroups(all: List<TheatreEntry>, connected: String?): List<Pair<String?, List<TheatreEntry>>> {
    if (connected != null) return listOf(null to all.filter { it.owner.equals(connected, ignoreCase = true) })
    val byOwner = LinkedHashMap<String?, MutableList<TheatreEntry>>()
    all.filter { it.owner != null }.forEach { byOwner.getOrPut(byOwner.keys.firstOrNull { k -> k.equals(it.owner, true) } ?: it.owner) { ArrayList() } += it }
    all.filter { it.owner == null }.takeIf { it.isNotEmpty() }?.let { byOwner[null] = it.toMutableList() }
    return byOwner.entries.map { it.key to it.value.toList() }
}

/** Whether [owner]'s home theatre may open while [connected] is the device on the link (2.36). */
fun theatreMayOpen(owner: String?, connected: String?): Boolean = connected == null || owner == null || owner.equals(connected, true)

/**
 * After deleting a home theatre, the one that opens (2.36): another of the same device, newest first, else none.
 * [rest] is in list order (newest first).
 */
fun theatreAfterDelete(rest: List<TheatreEntry>, owner: String?): TheatreEntry? =
    owner?.let { o -> rest.firstOrNull { it.owner.equals(o, true) } }

/**
 * Deleting home theatre [deletedId] clears the EQ remembered for the TV or PC (the widget's) when it is the one last
 * sent: by the id kept with it (2.36), or for an EQ sent before that, when the deleted one belongs to the remembered device.
 */
fun clearsCompanionEq(deletedId: String, deletedOwner: String?, baseTestId: String?, rememberedName: String?, hasBase: Boolean): Boolean =
    hasBase && (if (!baseTestId.isNullOrBlank()) baseTestId == deletedId else deletedOwner != null && deletedOwner.equals(rememberedName, true))

/** Connected, the EQ key, the flavour, Refine and the runs show once the home theatre has an EQ (2.36). */
fun theatreShowsEq(hasEqRun: Boolean, eqOn: Boolean): Boolean = hasEqRun || eqOn

// ---- the TVs and PCs this phone knows (3.0): one entry each, so choosing one never looks for, or plays to, another

/**
 * A TV or PC paired once. [service]: its name on the Wi-Fi when that differs. [pc]: null when not known (paired before
 * 3.0). [base], [speakers], [baseTest]: the EQ last sent to it, for the widget; never sent to another one.
 */
data class Companion(
    val name: String,
    val code: String = "",
    val pc: Boolean? = null,
    val host: String? = null,
    val port: Int = 0,
    val service: String? = null,
    val eqOn: Boolean = false,
    val base: String? = null,
    val speakers: String? = null,
    val baseTest: String? = null,
) {
    fun isNamed(n: String?): Boolean = n != null && name.equals(n, ignoreCase = true)
    /** Whether the name found on the Wi-Fi is this one. */
    fun isFoundAs(n: String): Boolean = n.equals(service ?: name, true) || n.equals(name, true)
}

private const val COMPANIONS_HEAD = "companions 1"

/** One line per companion, the last paired first: key=value fields, each value URL-encoded. */
fun companionsText(all: List<Companion>): String = (listOf(COMPANIONS_HEAD) + all.map { c ->
    listOf(
        "name" to c.name, "code" to c.code, "pc" to c.pc?.let { if (it) "1" else "0" }, "host" to c.host, "port" to c.port.toString(),
        "service" to c.service, "eq" to if (c.eqOn) "1" else "0", "base" to c.base, "speakers" to c.speakers, "test" to c.baseTest,
    ).filter { it.second != null }.joinToString("&") { (k, v) -> k + "=" + java.net.URLEncoder.encode(v, "UTF-8") }
}).joinToString("\n")

fun companionsFrom(text: String?): List<Companion> = text.orEmpty().lines().drop(1).mapNotNull { l ->
    val m = l.split('&').mapNotNull { f ->
        val i = f.indexOf('=')
        if (i <= 0) null else runCatching { f.substring(0, i) to java.net.URLDecoder.decode(f.substring(i + 1), "UTF-8") }.getOrNull()
    }.toMap()
    val name = m["name"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
    Companion(name, m["code"].orEmpty(), m["pc"]?.let { it == "1" }, m["host"], m["port"]?.toIntOrNull() ?: 0, m["service"], m["eq"] == "1", m["base"], m["speakers"], m["test"])
}

/**
 * The companions of a phone that remembered only one ([last], from its old settings) and the codes of the others
 * ([codes], by name or by address: an address names no device, so those are left out).
 */
fun migrateCompanions(last: Companion?, codes: Map<String, String>): List<Companion> {
    val address = Regex("""[0-9.]+|.*:.*""")
    val rest = codes.filterKeys { it.isNotBlank() && !address.matches(it) && last?.isNamed(it) != true }.toSortedMap()
        .map { (n, c) -> Companion(n, c) }.distinctBy { it.name.lowercase() }
    return listOfNotNull(last) + rest
}

/** [c] paired just now: first in the list, in place of the entry it had ([was]: its name before, when it was renamed). */
fun withCompanion(all: List<Companion>, c: Companion, was: String? = null): List<Companion> =
    listOf(c) + all.filter { !it.isNamed(c.name) && !it.isNamed(was) }

/**
 * The TV or PC to look for: the one the opened home theatre belongs to ([owner]); else, when Set up picked a kind, the
 * last paired of that kind and never the other kind; else the last paired. Null: nothing to connect to by itself.
 */
fun companionTarget(all: List<Companion>, owner: String? = null, wantPc: Boolean? = null): Companion? = when {
    owner != null -> all.firstOrNull { it.isNamed(owner) }
    wantPc != null -> all.firstOrNull { it.pc == wantPc }
    else -> all.firstOrNull()
}

/** What answered instead of [expected]: itself, itself under a new name, or another device at its old address. */
enum class CompanionMatch { SAME, RENAMED, OTHER }

fun companionMatch(expected: Companion, name: String, pc: Boolean, all: List<Companion>): CompanionMatch = when {
    expected.pc != null && expected.pc != pc -> CompanionMatch.OTHER
    expected.isNamed(name) -> CompanionMatch.SAME
    all.any { it.isNamed(name) } -> CompanionMatch.OTHER
    else -> CompanionMatch.RENAMED
}

/** The devices found on the Wi-Fi to offer while [wantPc] is wanted: those known to be the other kind are left out. */
fun foundToOffer(found: List<String>, known: List<Companion>, wantPc: Boolean?): List<String> =
    if (wantPc == null) found else found.filter { f -> known.firstOrNull { it.isFoundAs(f) }?.pc?.let { it == wantPc } ?: true }

/** The one chosen on the Connect page: the user's pick, else the one looked for, else the first offered. */
fun foundChoice(offered: List<String>, target: Companion?, pick: String?): String? =
    pick?.takeIf { it in offered } ?: offered.firstOrNull { target?.isFoundAs(it) == true } ?: offered.firstOrNull()

/** The new home theatre Set up asked for is made only on the kind of device it was asked for. */
fun takesPending(pendingPc: Boolean?, connectedPc: Boolean): Boolean = pendingPc == null || pendingPc == connectedPc

/** A graph in words, for a screen reader (3.0): the curves drawn and where the last one is furthest from the target. */
fun chartSpoken(curves: List<Pair<String, DoubleArray>>, target: DoubleArray?, freqs: DoubleArray): String {
    val (name, last) = curves.lastOrNull() ?: return "Graph, no curve shown"
    val shown = "Graph: " + curves.joinToString(", ") { it.first }
    val i = target?.let { t -> freqs.indices.filter { freqs[it] in 40.0..16000.0 && it < last.size && it < t.size }.maxByOrNull { kotlin.math.abs(last[it] - t[it]) } } ?: return shown
    val d = last[i] - target[i]
    val f = if (freqs[i] >= 1000) String.format(java.util.Locale.US, "%.1f kHz", freqs[i] / 1000) else String.format(java.util.Locale.US, "%.0f Hz", freqs[i])
    return "$shown. $name is furthest from the target at $f, " + String.format(java.util.Locale.US, "%.0f dB ", kotlin.math.abs(d)) + if (d >= 0) "above" else "below"
}

// ---------------------------------------------------------------- 3.0: runs, picks and spots

/** Mic spots per reading for a reopened test: what it was measured with, else 3 in a car and 1 in a room. */
fun spotsFor(saved: Int, car: Boolean): Int = saved.takeIf { it in listOf(1, 3, 5) } ?: if (car) 3 else 1

/** The next run's number: one after the highest used, so a deleted run never leaves two with the same name. */
fun nextRunNumber(labels: List<String>): Int =
    maxOf(labels.drop(1).mapNotNull { Regex("^Run (\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 0, 0) + 1

/** Where run [index] is after run [removed] was deleted; null when it is the deleted one. */
fun indexAfterRunDelete(index: Int, removed: Int): Int? = when { index == removed -> null; index > removed -> index - 1; else -> index }

/** The EQ in use ([pick]) after run [removed] of [testId] was deleted; null when it was that run's own EQ. */
fun pickAfterRunDelete(pick: String, testId: String, removed: Int): String? {
    val p = pick.split(':')
    if (p[0] != "run" || p.getOrNull(1) != testId) return pick
    val i = p.getOrNull(2)?.toIntOrNull() ?: return pick
    return indexAfterRunDelete(i, removed)?.let { "run:$testId:$it" }
}

/** Entering Refine: an EQ of this same test that is in use gives way to the new suggestion; one picked elsewhere stays. */
fun refineTakesSuggestion(pick: String, testId: String, keptProfile: String?): Boolean =
    pick.isEmpty() || pick.startsWith("run:$testId:") || (keptProfile != null && pick == "profile:$keptProfile")

/** True when the EQ in use is the finished tune: its run, or the EQ kept from it. */
fun playsTuned(pick: String, testId: String?, runIdx: Int, profileId: String?): Boolean =
    testId != null && (pick == "run:$testId:$runIdx" || (profileId != null && pick == "profile:$profileId"))

// ---------------------------------------------------------------- 3.0: Android Auto

/**
 * The audio sessions the EQ sits on: the phone's output mix (0), or, while Android Auto takes the music past that mix,
 * the players' own [sessions]. Never both: music that reached both would get the EQ twice.
 */
fun eqTargets(projecting: Boolean, sessions: Set<Int>): Set<Int> =
    sessions.filter { it > 0 }.toSet().takeIf { projecting && it.isNotEmpty() } ?: setOf(0)

/** The media sessions in Android's own list of players (`dumpsys audio`), without this app's ([ownUid]). */
fun playingSessions(lines: Sequence<String>, ownUid: Int): Set<Int> = lines.mapNotNull { l ->
    if ("AudioPlaybackConfiguration" !in l || "usage=USAGE_MEDIA" !in l) return@mapNotNull null
    if (!Regex("state:(started|paused)").containsMatchIn(l)) return@mapNotNull null
    val uid = Regex("u/pid:(\\d+)/").find(l)?.groupValues?.get(1)?.toIntOrNull()
    if (uid == ownUid) return@mapNotNull null
    Regex("sessionId:(\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
}.toSet()

/** The EQ tab's one line while Android Auto is connected and the EQ is on. */
fun androidAutoLine(connected: Boolean, players: Int, names: List<String>): String? = when {
    !connected -> null
    players == 0 -> "Android Auto: close and reopen the music app"
    names.isEmpty() -> "Android Auto: EQ on the music"
    else -> "Android Auto: EQ on ${names.joinToString(", ")}"
}
