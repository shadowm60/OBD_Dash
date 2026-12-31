package io.obddash.tablet.elm

import io.obddash.tablet.diag.Sequences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class SequencesTest {
    @Test fun roundTrip() {
        val t = """
            [sequence] Warm-up | ECM | 2
            10 03 | extended session
            22 F1 90 | VIN
            21 01
            [sequence] Ident | TCM | 0
            1A 90
        """.trimIndent()
        val l = Sequences.parse(t)
        assertEquals(2, l.size)
        assertEquals(listOf("10 03", "22 F1 90", "21 01"), l[0].steps.map { io.obddash.tablet.diag.Hex.of(it.request) })
        assertEquals("VIN", l[0].steps[1].label)
        assertEquals(2, l[0].repeatS)
        assertEquals(l, Sequences.parse(Sequences.dump(l)))
    }

    @Test fun onlyReadRequests() {
        assertNull(Sequences.step("31 01 FF 00"))        // routine
        assertNull(Sequences.step("27 01"))              // security access
        assertNull(Sequences.step("2E F1 90 00"))        // write
        assertNull(Sequences.step("10 02"))              // programming session
        assertNull(Sequences.step("14 FF FF FF"))        // clear DTCs: not in a sequence
        try { Sequences.parse("[sequence] x | ECM\n31 01 02 03"); fail() } catch (_: Sequences.Error) {}
    }
}
