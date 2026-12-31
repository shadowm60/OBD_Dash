package io.obddash.tablet.elm

import io.obddash.tablet.obd.Recording
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingTest {
    @Test fun keepsOrderAcrossGrowth() {
        val r = Recording()
        for (k in 0 until 10_000) r.add(0x0C + k % 2, 1000L + k, k.toFloat())
        val s = r.snapshot()
        assertEquals(10_000, s.size)
        assertEquals(1000L, s.time.first()); assertEquals(10_999L, s.time.last())
        assertEquals(9999f, s.value.last()); assertEquals(listOf(0x0C, 0x0D), s.pids)
    }

    @Test fun dropsOldestWhenFull() {
        val r = Recording()
        val n = Recording.MAX + 5
        for (k in 0 until n) r.add(0x0C, k.toLong(), 0f)
        val s = r.snapshot()
        assertEquals(Recording.MAX, s.size)
        assertEquals(5L, s.dropped); assertEquals(5L, s.time.first()); assertEquals((n - 1).toLong(), s.time.last())
    }

    @Test fun sessionsNumbered() {
        val r = Recording()
        r.newSession(100); r.add(0x0C, 150, 1f)
        r.newSession(500); r.add(0x0C, 600, 2f)
        val s = r.snapshot()
        assertEquals(2, r.sessionCount)
        assertEquals(1, s.session(150)); assertEquals(2, s.session(600))
        r.clear(); assertEquals(0, r.sessionCount)
    }
}
