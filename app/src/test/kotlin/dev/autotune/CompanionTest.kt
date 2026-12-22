package dev.autotune

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A phone that knows a TV and a PC (3.0): each is looked for, connected to and sent an EQ on its own. */
class CompanionTest {
    private val tv = Companion("LG TV", "1111", pc = false, host = "192.168.1.20", port = 47810, base = "60.00,-3.00,1.000", speakers = "FL,FR", baseTest = "t1")
    private val pc = Companion("Desk PC", "2222", pc = true)
    private val all = listOf(tv, pc)

    @Test
    fun theKindPickedIsLookedForNeverTheOther() {
        // the TV was used last and PC speakers is picked: the PC, not the TV
        assertEquals("Desk PC", companionTarget(all, wantPc = true)?.name)
        assertEquals("LG TV", companionTarget(all, wantPc = false)?.name)
        // only a TV is known: nothing to connect to by itself
        assertNull(companionTarget(listOf(tv), wantPc = true))
        // one whose kind is not known is offered, never connected to by itself
        assertNull(companionTarget(listOf(Companion("Old", "3333")), wantPc = true))
    }

    @Test
    fun aHomeTheatresOwnDeviceComesFirst() {
        assertEquals("Desk PC", companionTarget(all, owner = "desk pc")?.name)
        assertNull(companionTarget(all, owner = "Sold TV"))
        assertEquals("LG TV", companionTarget(all)?.name)
        assertNull(companionTarget(emptyList()))
    }

    @Test
    fun theLastPairedComesFirstAndARenameKeepsOneEntry() {
        assertEquals(listOf("Desk PC", "LG TV"), withCompanion(all, pc).map { it.name })
        assertEquals(listOf("Bedroom TV", "Desk PC"), withCompanion(all, tv.copy(name = "Bedroom TV"), was = "LG TV").map { it.name })
        // pairing one leaves the other's EQ where it is
        assertEquals(tv, withCompanion(all, pc)[1])
        assertNull(withCompanion(all, pc)[0].base)
    }

    @Test
    fun whatAnswersMustBeTheOneAskedFor() {
        assertEquals(CompanionMatch.SAME, companionMatch(tv, "lg tv", pc = false, all = all))
        assertEquals(CompanionMatch.RENAMED, companionMatch(tv, "Bedroom TV", pc = false, all = all))
        // a PC at the TV's old address, or another known one
        assertEquals(CompanionMatch.OTHER, companionMatch(tv, "New PC", pc = true, all = all))
        assertEquals(CompanionMatch.OTHER, companionMatch(tv, "Den TV", pc = false, all = all + Companion("Den TV", pc = false)))
    }

    @Test
    fun theConnectPageOffersTheRightOnes() {
        val found = listOf("LG TV", "Desk PC", "Unknown")
        assertEquals(listOf("Desk PC", "Unknown"), foundToOffer(found, all, wantPc = true))
        assertEquals(found, foundToOffer(found, all, wantPc = null))
        assertEquals(emptyList<String>(), foundToOffer(listOf("LG TV"), all, wantPc = true))
        assertEquals("Desk PC", foundChoice(found, pc, null))
        assertEquals("Unknown", foundChoice(found, pc, "Unknown"))
        // a pick that has gone gives way
        assertEquals("Desk PC", foundChoice(found, pc, "Gone"))
        assertNull(foundChoice(emptyList(), pc, null))
        // the Wi-Fi may show it under another name
        assertEquals("LG TV (2)", foundChoice(listOf("LG TV (2)"), tv.copy(service = "LG TV (2)"), null))
    }

    @Test
    fun aHomeTheatreAskedForOnAPcIsNeverMadeOnTheTv() {
        assertFalse(takesPending(pendingPc = true, connectedPc = false))
        assertTrue(takesPending(true, true))
        assertTrue(takesPending(null, false))
    }

    @Test
    fun anOlderPhonesOneCompanionAndItsCodesComeOver() {
        val m = migrateCompanions(tv, mapOf("LG TV" to "1111", "Desk PC" to "2222", "192.168.1.30" to "2222", "fe80::1" to "2222"))
        assertEquals(listOf("LG TV", "Desk PC"), m.map { it.name })
        assertEquals("2222", m[1].code)
        // the EQ sent to the TV stays the TV's
        assertEquals(tv.base, m[0].base)
        assertNull(m[1].base)
        assertEquals(emptyList<Companion>(), migrateCompanions(null, emptyMap()))
    }

    @Test
    fun theListSurvivesBeingSaved() {
        val odd = Companion("Abu's TV & = % | \n x", "0042", pc = null, service = "TV (2)", eqOn = true)
        assertEquals(all + odd, companionsFrom(companionsText(all + odd)))
        assertEquals(emptyList<Companion>(), companionsFrom(companionsText(emptyList())))
        assertEquals(emptyList<Companion>(), companionsFrom(null))
    }
}
