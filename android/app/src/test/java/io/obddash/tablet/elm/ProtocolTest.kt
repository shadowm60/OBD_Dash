package io.obddash.tablet.elm

import io.obddash.tablet.obd.CanText
import io.obddash.tablet.obd.DtcCodes
import io.obddash.tablet.obd.Pids
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class ProtocolTest {
    private fun ints(vararg v: Int) = v

    @Test fun searchOrder() {
        assertEquals("6754321" + "89", Protocols.searchOrder(null).joinToString("") { it.id.toString() })
        assertEquals("5674321" + "89", Protocols.searchOrder('5').joinToString("") { it.id.toString() })
    }

    @Test fun kwpAnswer() {
        // KWP2000: 86 = length 6, F1 = tester, 10 = engine, 41 0C 1A F8 ... + checksum
        val m = CanText.messages(listOf("84F110410C1AF8C4"), Protocols['5'])
        assertArrayEquals(ints(0x41, 0x0C, 0x1A, 0xF8), m["10"])
        assertEquals(0x1AF8, Pids.splitAnswer(m["10"]!!)[0x0C]!!.let { (it[0] shl 8) or it[1] })
    }

    @Test fun iso9141Answer() {
        // ISO 9141-2: 48 6B 10, data, checksum
        val m = CanText.messages(listOf("48 6B 10 41 00 BE 1F B8 10 AA"), Protocols['3'])
        assertArrayEquals(ints(0x41, 0x00, 0xBE, 0x1F, 0xB8, 0x10), m["10"])
    }

    @Test fun klineDtcsJoined() {
        // 4 codes = 2 messages of 3 (padded); no count byte -> odd length -> parse without it
        val lines = listOf("87F1104303010171042006", "87F11043030200000000CC")
        val p = CanText.messages(lines, Protocols['5'])["10"]!!
        assertEquals(listOf("P0301", "P0171", "P0420", "P0302"), DtcCodes.parse(p))
    }

    @Test fun klineVinJoined() {
        // 87 = 7 data bytes: 49 02 <seq> + 4 VIN characters, then the checksum
        val lines = listOf("87F1104902014B4D484200", "87F11049020254353144FF")
        val p = CanText.messages(lines, Protocols['5'])["10"]!!
        assertEquals("KMHBT51D", p.drop(3).map { it.toChar() }.joinToString(""))
    }

    @Test fun can29Answer() {
        val m = CanText.messages(listOf("18DAF11006410098180013"), Protocols['7'])
        assertArrayEquals(ints(0x41, 0x00, 0x98, 0x18, 0x00, 0x13), m["18DAF110"])
    }
}
