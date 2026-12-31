package io.obddash.tablet.obd

/** How often a PID is read: FAST = every round, MEDIUM = 500 ms, SLOW = 2000 ms (as the dash). */
enum class Rate(val periodMs: Long) { FAST(0), MEDIUM(500), SLOW(2000) }

/**
 * One Service 01 PID: answer length, rate, display hints and decoder.
 * Port of the dash's components/obd/obd_pid_table.c + vehicle_signals.def.
 */
class Pid(
    val pid: Int, val len: Int, val rate: Rate,
    val name: String, val unit: String, val min: Float, val max: Float, val decimals: Int,
    val decode: (IntArray) -> Float,
) {
    fun format(v: Float): String = "%.${decimals}f".format(java.util.Locale.ROOT, v)   // '.' always (CSV)
    val hex get() = "%02X".format(pid)
}

object Pids {
    private fun ab(d: IntArray) = ((d[0] shl 8) or d[1]).toFloat()
    private val pct: (IntArray) -> Float = { it[0] * 100f / 255f }
    private val temp: (IntArray) -> Float = { it[0] - 40f }
    private val raw: (IntArray) -> Float = { it[0].toFloat() }
    private val trim: (IntArray) -> Float = { it[0] * 100f / 128f - 100f }
    private val lambda: (IntArray) -> Float = { ab(it) * 2f / 65536f }

    val all: List<Pid> = listOf(
        Pid(0x01, 4, Rate.SLOW, "Stored DTCs", "", 0f, 127f, 0) { (it[0] and 0x7F).toFloat() },
        Pid(0x04, 1, Rate.FAST, "Engine load", "%", 0f, 100f, 0, pct),
        Pid(0x05, 1, Rate.SLOW, "Coolant temp", "°C", -40f, 215f, 0, temp),
        Pid(0x06, 1, Rate.MEDIUM, "STFT bank 1", "%", -100f, 99f, 1, trim),
        Pid(0x07, 1, Rate.MEDIUM, "LTFT bank 1", "%", -100f, 99f, 1, trim),
        Pid(0x08, 1, Rate.MEDIUM, "STFT bank 2", "%", -100f, 99f, 1, trim),
        Pid(0x09, 1, Rate.MEDIUM, "LTFT bank 2", "%", -100f, 99f, 1, trim),
        Pid(0x0A, 1, Rate.SLOW, "Fuel pressure", "kPa", 0f, 765f, 0) { it[0] * 3f },
        Pid(0x0B, 1, Rate.FAST, "Manifold pressure", "kPa", 0f, 255f, 0, raw),
        Pid(0x0C, 2, Rate.FAST, "Engine speed", "rpm", 0f, 8000f, 0) { ab(it) / 4f },
        Pid(0x0D, 1, Rate.FAST, "Vehicle speed", "km/h", 0f, 260f, 0, raw),
        Pid(0x0E, 1, Rate.FAST, "Timing advance", "°", -64f, 64f, 1) { it[0] / 2f - 64f },
        Pid(0x0F, 1, Rate.MEDIUM, "Intake air temp", "°C", -40f, 215f, 0, temp),
        Pid(0x10, 2, Rate.FAST, "MAF", "g/s", 0f, 655f, 1) { ab(it) / 100f },
        Pid(0x11, 1, Rate.FAST, "Throttle", "%", 0f, 100f, 0, pct),
        Pid(0x1F, 2, Rate.SLOW, "Run time", "s", 0f, 65535f, 0) { ab(it) },
        Pid(0x24, 4, Rate.FAST, "Lambda (O2 S1)", "", 0f, 2f, 3, lambda),
        Pid(0x2F, 1, Rate.SLOW, "Fuel level", "%", 0f, 100f, 0, pct),
        Pid(0x33, 1, Rate.SLOW, "Barometric press.", "kPa", 0f, 255f, 0, raw),
        Pid(0x34, 4, Rate.FAST, "Lambda (O2 S1, wide)", "", 0f, 2f, 3, lambda),
        Pid(0x42, 2, Rate.SLOW, "Module voltage", "V", 0f, 20f, 1) { ab(it) / 1000f },
        Pid(0x44, 2, Rate.MEDIUM, "Commanded lambda", "", 0f, 2f, 3, lambda),
        Pid(0x45, 1, Rate.FAST, "Relative throttle", "%", 0f, 100f, 0, pct),
        Pid(0x46, 1, Rate.SLOW, "Ambient temp", "°C", -40f, 215f, 0, temp),
        Pid(0x5C, 1, Rate.SLOW, "Oil temp", "°C", -40f, 215f, 0, temp),
        Pid(0x5E, 2, Rate.MEDIUM, "Fuel rate", "L/h", 0f, 3277f, 1) { ab(it) / 20f },
    )
    private val byPid = all.associateBy { it.pid }
    operator fun get(pid: Int): Pid? = byPid[pid]

    /** Selected when nothing was chosen yet. */
    val defaults = setOf(0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x11, 0x42)

    /**
     * Service 01 answer payload (starting with 0x41) -> pid to data bytes.
     * Stops at a PID it does not know (its length is unknown). Bitmap PIDs 00/20/40/.. are 4 bytes.
     */
    fun splitAnswer(p: IntArray): Map<Int, IntArray> {
        val out = LinkedHashMap<Int, IntArray>()
        if (p.isEmpty() || p[0] != 0x41) return out
        var i = 1
        while (i < p.size) {
            val pid = p[i]
            val len = if (pid % 0x20 == 0) 4 else byPid[pid]?.len ?: break
            if (i + 1 + len > p.size) break
            out[pid] = p.copyOfRange(i + 1, i + 1 + len)
            i += 1 + len
        }
        return out
    }

    /** Supported-PID bitmap (answer to 01 00 / 20 / 40 ..) -> PIDs base+1 .. base+0x20. */
    fun bitmap(base: Int, d: IntArray): Set<Int> {
        val s = HashSet<Int>()
        for (i in 0 until 32) if (d[i / 8] and (0x80 shr (i % 8)) != 0) s += base + 1 + i
        return s
    }
}
