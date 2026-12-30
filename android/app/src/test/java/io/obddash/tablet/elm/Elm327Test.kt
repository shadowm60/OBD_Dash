package io.obddash.tablet.elm

import io.obddash.tablet.bt.SimTransport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Elm327Test {
    @Test
    fun splitterCutsAtPromptAcrossChunks() {
        val got = mutableListOf<String>()
        val s = PromptSplitter { got += it }
        s.feed("41 0C 1A"); s.feed(" F8\r\r>OK\r"); s.feed(">")
        assertEquals(listOf("41 0C 1A F8\r\r", "OK\r"), got)
    }

    @Test
    fun parseDropsEchoEmptyAndSearching() {
        assertEquals(listOf("7E8064100BE3FA813"),
            Elm327.parseLines("0100\rSEARCHING...\r7E8064100BE3FA813\r\r", "01 00"))
        assertEquals(listOf("ELM327 v2.3"), Elm327.parseLines("ATZ\r\r\rELM327 v2.3\r\r", "ATZ"))
    }

    @Test
    fun setupAndQueryAgainstSimulator() = runBlocking {
        val t = SimTransport()
        t.open()
        val elm = Elm327(t, CoroutineScope(Dispatchers.Default))
        assertEquals("ELM327 v2.3", elm.setup())
        val r = elm.command("010C")
        assertEquals(1, r.lines.size)
        assertTrue(r.lines[0], r.lines[0].startsWith("7E804410C"))
        assertEquals("12.6V", elm.command("ATRV").lines.single())
        val vin = elm.command("0902")
        assertTrue(vin.lines.size == 3 && vin.lines[0].startsWith("7E81014"))
        t.close()
    }
}
