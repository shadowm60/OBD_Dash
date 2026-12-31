package io.obddash.tablet.elm

import io.obddash.tablet.dpf.DpfPids
import io.obddash.tablet.dpf.DpfReading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DpfTest {
    private fun d(vararg b: Int) = b

    @Test fun dpfPressure() {
        val r = DpfPids.decode(0x7A, d(0x07, 0x04, 0xD2, 0x28, 0xA0, 0x27, 0xD8), DpfReading())
        assertEquals(12.34f, r.dp!!, 0.001f); assertEquals(104.0f, r.pIn!!, 0.001f); assertEquals(102.0f, r.pOut!!, 0.001f)
    }

    @Test fun negativeDeltaAndSupportBits() {
        val r = DpfPids.decode(0x7A, d(0x01, 0xFF, 0x9C, 0, 0, 0, 0), DpfReading())
        assertEquals(-1.0f, r.dp!!, 0.001f); assertNull(r.pIn); assertNull(r.pOut)
    }

    @Test fun dpfTemperature() {
        val r = DpfPids.decode(0x7C, d(0x03, 0x0F, 0xA0, 0x0D, 0xAC, 0, 0, 0, 0), DpfReading())
        assertEquals(360f, r.tIn!!, 0.01f); assertEquals(310f, r.tOut!!, 0.01f)
    }

    @Test fun aftertreatment() {
        val r = DpfPids.decode(0x8B, d(0x73, 0x03, 0x80, 0x02, 0x58, 0x01, 0xC2), DpfReading())
        assertEquals(true, r.regen); assertEquals(true, r.regenActive)
        assertEquals(50.2f, r.trigger!!, 0.1f); assertEquals(600, r.avgMin); assertEquals(450, r.avgKm)
        assertNull(r.kmToRegen)                                    // no estimate while regenerating
        val idle = DpfPids.decode(0x8B, d(0x73, 0x00, 0x80, 0x02, 0x58, 0x01, 0xC2), DpfReading())
        assertEquals(224, idle.kmToRegen)
    }

    @Test fun reagentAndOdometer() {
        val r = DpfPids.decode(0x85, d(0x05, 0x00, 0x14, 0, 0, 160, 0, 0, 0, 0), DpfReading())
        assertEquals(0.1f, r.reagentUse!!, 0.001f); assertEquals(62.7f, r.reagentLevel!!, 0.1f)
        val o = DpfPids.decode(0xA6, d(0x00, 0x12, 0xD6, 0x87), DpfReading())
        assertEquals(123456.7, o.odometer!!, 0.01)
    }

    @Test fun shortAnswerKeepsOld() {
        val old = DpfReading(dp = 5f)
        assertEquals(old, DpfPids.decode(0x7A, d(0x07, 0x01), old))
    }
}
