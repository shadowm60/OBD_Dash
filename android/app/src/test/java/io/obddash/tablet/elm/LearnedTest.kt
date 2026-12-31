package io.obddash.tablet.elm

import io.obddash.tablet.diag.DiagDb
import io.obddash.tablet.diag.Proto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LearnedTest {
    private val base = DiagDb.parse("""
        [ecu]
        ECM | 7E0 | 7E8 | uds
        TCM | 7E1 | 7E9 | uds
        [did]
        * | F190 | VIN | ascii
        [field]
        ECM | 21 01 | Engine RPM | 56 | 16 | le unverified | 1 | 0 | rpm
        ECM | 21 01 | Battery | 8 | 8 | unverified | 0.1 | 0 | V
        [dtc]
        * | P0301 | Cylinder 1 misfire
    """.trimIndent())

    @Test fun learnedWinsAndRoundTrips() {
        val learned = DiagDb.parse("""
            [ecu]
            ECM | 7E0 | 7E8 | kwp
            [kwp_id]
            ECM | 9B | Software | ascii
            [field]
            ECM | 21 01 | Engine RPM | 56 | 16 | le | 1 | 0 | rpm
            ECM | 21 02 | Lambda | 16 | 16 | | 0.001 | 0 |
            [dtc]
            * | P0301 | Misfire cyl 1 (my note)
            ECM | P1123-1C | Own text
        """.trimIndent())
        // dump -> parse keeps everything
        val again = DiagDb.parse(learned.dump("header\nsecond line"))
        assertEquals(learned.dump(), again.dump())

        val m = DiagDb.merge(base, learned)
        assertEquals(listOf("ECM", "TCM"), m.ecus.map { it.name })
        assertEquals(Proto.KWP, m.ecus[0].protocol)
        val rpm = m.fieldsFor(m.ecus[0], listOf(0x21, 0x01))
        assertEquals(2, rpm.size)                                 // confirmed RPM replaces the unverified one, Battery stays
        assertFalse(rpm.first { it.name == "Engine RPM" }.unverified)
        assertEquals("Misfire cyl 1 (my note)", m.dtcText(m.ecus[0], 0x030100))
        assertEquals("Own text", m.dtcText(m.ecus[0], 0x11231C))
        assertEquals(1, m.kwpIdsFor(m.ecus[0]).size)
        assertEquals(listOf(listOf(0x21, 0x01), listOf(0x21, 0x02)), m.blocksFor(m.ecus[0]).sortedBy { it[1] })
    }

    @Test fun emptyLearnedIsBase() {
        assertEquals(base, DiagDb.merge(base, DiagDb.EMPTY))
    }
}
