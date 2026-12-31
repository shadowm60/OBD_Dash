package io.obddash.tablet.elm

import io.obddash.tablet.profile.Vin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VinTest {
    private fun bytes(hex: String) = hex.split(" ").map { it.toInt(16) }.toIntArray()

    @Test fun canAnswer() {
        val v = Vin.fromPayload(bytes("49 02 01 4B 4D 48 42 54 35 31 44 50 43 55 30 30 30 30 30 31"))
        assertEquals("KMHBT51DPCU000001", v)
        assertEquals("Hyundai", Vin.make(v!!))
        assertEquals(2012, Vin.year(v, now = 2026))
    }

    @Test fun klineMessagesWithCountBytesAndPadding() {
        // 5 K-line messages joined: count byte 01..05 before each 4 chars, 3 zero pad bytes first
        val v = Vin.fromPayload(bytes("49 02 01 00 00 00 57 02 56 57 5A 5A 03 5A 31 4B 5A 04 41 57 30 30 05 30 30 30 31"))
        assertEquals("WVWZZZ1KZAW000001", v)
        assertEquals("Volkswagen", Vin.make(v!!))
        assertEquals(2010, Vin.year(v, now = 2026))
    }

    @Test fun shortOrWrong() {
        assertNull(Vin.fromPayload(bytes("49 02 01 4B 4D 48")))
        assertNull(Vin.fromPayload(bytes("41 00 BE 3E")))
        assertEquals(2025, Vin.year("WVWZZZ1KZSW000001", now = 2026))   // S = 1995 / 2025
        assertNull(Vin.make("XXX"))
    }
}
