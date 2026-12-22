package dev.autotune

import dev.autotune.ui.Look
import dev.autotune.ui.themeColors
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class ReleaseThreeTest {
    // ---- Android Auto
    @Test fun theEqSitsOnTheMixOrOnThePlayersNeverBoth() {
        assertEquals(setOf(0), eqTargets(false, setOf(12, 40)))
        assertEquals(setOf(12, 40), eqTargets(true, setOf(12, 40)))
        // no player known: where it always was, which harms nothing
        assertEquals(setOf(0), eqTargets(true, emptySet()))
        assertEquals(setOf(9), eqTargets(true, setOf(0, 9)))
    }

    @Test fun playersAreReadFromAndroidsOwnList() {
        fun line(uid: Int, state: String, usage: String, session: Int) =
            "  AudioPlaybackConfiguration piid:327 deviceId:2 type:android.media.AudioTrack u/pid:$uid/7741 state:$state attr:AudioAttributes: usage=$usage content=CONTENT_TYPE_MUSIC flags=0xa00 tags= bundle=null sessionId:$session mutedState:none"
        val dump = sequenceOf(
            "Audio event log: playback activity", line(10234, "started", "USAGE_MEDIA", 1201), line(10240, "paused", "USAGE_MEDIA", 1209),
            line(10241, "idle", "USAGE_MEDIA", 1217), line(10100, "started", "USAGE_ASSISTANCE_SONIFICATION", 1225),
            line(10999, "started", "USAGE_MEDIA", 1233), line(10234, "started", "USAGE_MEDIA", 0),
        )
        assertEquals(setOf(1201, 1209), playingSessions(dump, ownUid = 10999))
    }

    @Test fun theEqTabSaysWhereTheEqIsOnAndroidAuto() {
        assertNull(androidAutoLine(false, 2, listOf("Spotify")))
        assertEquals("Android Auto: EQ on Spotify", androidAutoLine(true, 1, listOf("Spotify")))
        assertTrue(androidAutoLine(true, 0, emptyList())!!.contains("reopen"))
    }

    // ---- runs and picks
    @Test fun aDeletedRunNeverLeavesTwoWithOneName() {
        assertEquals(1, nextRunNumber(listOf("Stock (no EQ)")))
        assertEquals(3, nextRunNumber(listOf("Stock (no EQ)", "Run 2")))
        assertEquals(4, nextRunNumber(listOf("Stock (no EQ)", "Run 1", "Run 3 (repeat)")))
    }

    @Test fun theEqInUseFollowsItsRunWhenAnotherIsDeleted() {
        assertEquals("run:a:1", pickAfterRunDelete("run:a:2", "a", 1))
        assertEquals("run:a:1", pickAfterRunDelete("run:a:1", "a", 2))
        assertNull(pickAfterRunDelete("run:a:1", "a", 1))
        assertEquals("run:b:2", pickAfterRunDelete("run:b:2", "a", 1))
        assertEquals("profile:x", pickAfterRunDelete("profile:x", "a", 1))
    }

    @Test fun refineOffersTheSuggestionButKeepsAnEqPickedElsewhere() {
        assertTrue(refineTakesSuggestion("run:a:1", "a", null))
        assertTrue(refineTakesSuggestion("profile:kept", "a", "kept"))
        assertFalse(refineTakesSuggestion("profile:other", "a", "kept"))
        assertFalse(refineTakesSuggestion("own", "a", null))
        assertFalse(refineTakesSuggestion("run:b:1", "a", null))
    }

    @Test fun theTunedCardKnowsWhichEqPlays() {
        assertTrue(playsTuned("run:a:1", "a", 1, "p"))
        assertTrue(playsTuned("profile:p", "a", 1, "p"))
        assertFalse(playsTuned("run:a:2", "a", 1, "p"))
    }

    // ---- spots
    @Test fun aReopenedTestKeepsItsSpots() {
        assertEquals(5, spotsFor(5, car = true))
        assertEquals(3, spotsFor(0, car = true))
        assertEquals(1, spotsFor(0, car = false))
        val t = SavedTest("x", "Car", 1L, 0, 0, 80, emptyList(), spots = 3)
        assertEquals(3, TestStore.decode(TestStore.encode(t)).spots)
        // a test saved before 3.0 has no such line
        assertEquals(0, TestStore.decode(TestStore.encode(t.copy(spots = 0))).spots)
    }

    // ---- colours and words
    @Test fun statusColoursReadOnEveryLook() {
        fun argb(c: androidx.compose.ui.graphics.Color): Long {
            fun ch(v: Float) = Math.round(v * 255).toLong()
            return 0xFF000000L or (ch(c.red) shl 16) or (ch(c.green) shl 8) or ch(c.blue)
        }
        for (look in Look.entries) for (dark in listOf(true, false)) {
            val at = themeColors(look, dark, Accent.LOOK, look.palette)
            for (c in listOfNotNull(at, at.deck)) for (s in listOf(c.good, c.warn, c.bad)) for (g in if (c === at.deck) listOf(c.panel, c.panelHigh) else if (c.deck == null) listOf(c.bg, c.panel, c.panelHigh) else listOf(c.bg, c.panelHigh)) {
                assertTrue("$look dark=$dark ${java.lang.Long.toHexString(argb(s))} on ${java.lang.Long.toHexString(argb(g))}", contrast(argb(s), argb(g)) >= 4.5)
            }
        }
    }

    @Test fun anotherDevicePlaysTheFile() {
        assertEquals("Play the file on the head unit now.", otherDeviceLine(false, equipmentDevice(Equipment.CAR)))
        assertTrue(otherDeviceLine(true, "the TV").startsWith("Keep still"))
    }

    @Test fun aGraphIsReadOut() {
        val f = doubleArrayOf(20.0, 100.0, 1000.0)
        assertEquals("Graph: Stock. Stock is furthest from the target at 100 Hz, 6 dB above", chartSpoken(listOf("Stock" to doubleArrayOf(20.0, 6.0, 1.0)), DoubleArray(3), f))
        assertEquals("Graph, no curve shown", chartSpoken(emptyList(), null, f))
    }

    @Test
    fun aDarkenedStatusColourKeepsItsHue() {
        // the pale green of a dark page, on a light one: still clearly green, not the grey of the ink
        val c = readableStatus(0xFF6CB866L, 0xFF5E5C57L, listOf(0xFFF4F2EEL, 0xFFE6E4E0L))
        val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
        assertTrue("%08x".format(c), g > r * 1.4 && g > b * 1.4)
    }
}
