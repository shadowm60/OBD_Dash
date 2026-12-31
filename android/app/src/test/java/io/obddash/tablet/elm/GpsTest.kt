package io.obddash.tablet.elm

import io.obddash.tablet.logs.Fix
import io.obddash.tablet.logs.Gps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GpsTest {
    private fun fix(t: Long) = Fix(t, 45.0 + t / 1e6, 25.5, 300.0, 50f, 90f, 4f)

    @Test fun cellsMatchHeader() {
        val cols = Gps.HEADER.count { it == ',' }
        assertEquals(cols, Gps.cells(null).count { it == ',' })
        val c = Gps.cells(Fix(0, 45.123456789, -7.5, null, 12.34f, null, 3.6f))
        assertEquals(cols, c.count { it == ',' })
        assertEquals(",45.123457,-7.500000,,12.3,,4", c)
    }

    @Test fun matchLatestWithinAge() {
        val fixes = listOf(fix(1000), fix(2000), fix(10_000))
        val m = Gps.match(longArrayOf(500, 1000, 1500, 2500, 8000, 10_500), fixes, 5000)
        assertNull(m[0])                       // before the first fix
        assertEquals(1000L, m[1]!!.timeMs)
        assertEquals(1000L, m[2]!!.timeMs)
        assertEquals(2000L, m[3]!!.timeMs)
        assertNull(m[4])                       // 6 s after the last fix: too old
        assertEquals(10_000L, m[5]!!.timeMs)
    }
}
