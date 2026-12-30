package io.obddash.tablet.elm

import io.obddash.tablet.obd.CanText
import io.obddash.tablet.obd.Pids
import io.obddash.tablet.obd.Rate
import io.obddash.tablet.obd.Scheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdTest {
    @Test
    fun singleFrameAndTwoEcus() {
        val m = CanText.messages(listOf("7E8064100BE3FA813", "7E906410080000001"))
        assertEquals(listOf(0x41, 0x00, 0xBE, 0x3F, 0xA8, 0x13), m["7E8"]!!.toList())
        assertEquals(2, m.size)
    }

    @Test
    fun multiFrameWithSpaces() {
        val m = CanText.messages(listOf("7E8 10 14 49 02 01 4B 4D 48", "7E8 21 42 54 35 31 44 50 43",
            "7E8 22 55 30 30 30 30 30 31"))
        val p = m["7E8"]!!
        assertEquals(20, p.size)
        assertEquals("KMHBT51DPCU000001", String(p.drop(3).map { it.toChar() }.toCharArray()))
    }

    @Test
    fun noiseLinesIgnored() {
        assertTrue(CanText.messages(listOf("NO DATA", "STOPPED", "CAN ERROR")).isEmpty())
    }

    @Test
    fun multiPidAnswerDecodes() {
        val d = Pids.splitAnswer(intArrayOf(0x41, 0x0C, 0x1A, 0xF8, 0x0D, 0x32, 0x05, 0x7B))
        assertEquals(1726f, Pids[0x0C]!!.decode(d[0x0C]!!), 0.01f)
        assertEquals(50f, Pids[0x0D]!!.decode(d[0x0D]!!), 0.01f)
        assertEquals(83f, Pids[0x05]!!.decode(d[0x05]!!), 0.01f)
    }

    @Test
    fun bitmap() {
        assertEquals(setOf(0x01, 0x03, 0x20), Pids.bitmap(0, intArrayOf(0xA0, 0, 0, 0x01)))
    }

    @Test
    fun schedulerKeepsOneFrameAndPeriods() {
        val sel = listOf(0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x11, 0x42).map { Pids[it]!! }
        val s = Scheduler()
        val b1 = s.batch(sel, 0, 6)
        assertTrue(b1.sumOf { 1 + it.len } <= 6)
        assertTrue(b1.any { it.rate == Rate.SLOW })            // due at start
        val b2 = s.batch(sel, 100, 6)
        assertTrue(b2.none { it.rate == Rate.SLOW && it in b1 }) // not again before 2 s
        val b3 = s.batch(sel, 2100, 6)
        assertTrue(b3.any { it.rate == Rate.SLOW })
        assertEquals(1, s.batch(sel, 3000, 1).size)
    }
}

class DtcTest {
    @Test
    fun formatAndParseCan() {
        // CAN: count byte present (even length)
        assertEquals(listOf("P0301", "P0171"),
            io.obddash.tablet.obd.DtcCodes.parse(intArrayOf(0x43, 0x02, 0x03, 0x01, 0x01, 0x71)))
        assertEquals(listOf("C0035", "U0100"),
            io.obddash.tablet.obd.DtcCodes.parse(intArrayOf(0x43, 0x40, 0x35, 0xC1, 0x00)))   // no count, odd
        assertTrue(io.obddash.tablet.obd.DtcCodes.parse(intArrayOf(0x43, 0x00)).isEmpty())
    }

    @Test
    fun groups() {
        val g = io.obddash.tablet.obd.DtcCodes::group
        assertEquals("ignition system or misfire", g("P0301"))
        assertEquals("manufacturer specific", g("P1234"))
        assertEquals("transmission", g("P0700"))
        assertEquals("network", g("U0100"))
    }

    @Test
    fun textsFromDbFile() {
        val m = io.obddash.tablet.obd.DtcTexts.parse(
            "[did]\n* | F190 | VIN | ascii\n[dtc]\n# c\n*     | P0100 | Mass air flow circuit |\nEngine | P1000 | x |\n")
        assertEquals(mapOf("P0100" to "Mass air flow circuit"), m)
    }
}
