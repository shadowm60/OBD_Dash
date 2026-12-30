package io.obddash.tablet.elm

import io.obddash.tablet.diag.DiagDb
import io.obddash.tablet.diag.DtcFormat
import io.obddash.tablet.diag.Hex
import io.obddash.tablet.diag.Proto
import io.obddash.tablet.diag.readRequestOk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DiagDbTest {
    private val txt = """
        # source: test
        [ecu]
        ECM | 7E0 | 7E8 | kwp
        [field]
        ECM | 21 01 | RPM   | 56 | 16 | le unverified | 0.25 | | rpm
        ECM | 21 01 | Temp  | 20 | 8  |               | 0.75 | -48 | C
        ECM | 21 01 | Bits  | 3  | 5  |               |      |     |
        ECM | 21 01 | Sgn   | 8  | 16 | s             | 0.1  |     |
        [dtc]
        *   | P0301 | Cylinder 1 misfire |
    """.trimIndent()

    @Test
    fun fieldsMatchPythonReference() {        // values from tools/diagdb.py field_value
        val db = DiagDb.parse(txt)
        val d = Hex.parse("A5F37C11223344E81C90")!!
        val v = db.fields.associate { it.name to it.value(d)!! }
        assertEquals(1850.0, v["RPM"]!!, 1e-9)
        assertEquals(96.75, v["Temp"]!!, 1e-9)
        assertEquals(5.0, v["Bits"]!!, 1e-9)
        assertEquals(-320.4, v["Sgn"]!!, 1e-9)
        assertTrue(db.fields[0].unverified)
        assertEquals(listOf("test"), db.sources)
        assertEquals(Proto.KWP, db.ecus[0].protocol)
    }

    @Test
    fun dtcTextFallsBackToFailureType00() {
        val db = DiagDb.parse(txt)
        assertEquals("Cylinder 1 misfire", db.dtcText(db.ecus[0], 0x03011C))
        assertEquals("P0301-1C", DtcFormat.format(0x03011C))
        assertEquals(0x030100, DtcFormat.parse("P0301"))
        assertEquals(0xC10000, DtcFormat.parse("U0100"))
    }

    @Test
    fun repoDatabaseFilesParse() {
        val dir = File("../../sd/db/diag")
        val files = dir.listFiles { f -> f.name.endsWith(".txt") } ?: emptyArray()
        assertTrue(files.any { it.name == "generic.txt" })
        for (f in files) {
            val db = DiagDb.parse(f.readText())
            assertTrue(f.name, db.ecus.isNotEmpty())
        }
        val g = DiagDb.parse(File(dir, "generic.txt").readText())
        assertTrue(g.identDids(g.ecus[0]).any { it.id == 0xF190 })
    }

    @Test
    fun readOnlyList() {
        assertTrue(readRequestOk(Hex.parse("22F190")!!))
        assertTrue(readRequestOk(Hex.parse("2101")!!))
        assertFalse(readRequestOk(Hex.parse("2EF19001")!!))      // write
        assertFalse(readRequestOk(Hex.parse("2701")!!))          // security access
        assertFalse(readRequestOk(Hex.parse("1002")!!))          // programming session
        assertFalse(readRequestOk(Hex.parse("14FFFFFF")!!))      // clear: only via the button
    }
}
