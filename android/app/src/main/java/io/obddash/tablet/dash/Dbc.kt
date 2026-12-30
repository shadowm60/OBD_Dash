package io.obddash.tablet.dash

/**
 * CAN database (Vector .dbc) subset, port of the dash's components/dbc: BO_ (11 / 29-bit),
 * SG_ Intel (@1) / Motorola (@0), signed, scale / offset, unit, min / max, M / mN multiplexing.
 */
class DbcSignal(
    val name: String, val unit: String, val msg: Int, val start: Int, val len: Int, val intel: Boolean,
    val signed: Boolean, val mux: Int,                 // -1 always, -2 = the multiplexer, >= 0 = only with that value
    val scale: Double, val offset: Double, val min: Double, val max: Double,
) {
    @Volatile var value = 0.0
    @Volatile var timeMs = 0L                          // 0 = never received
    val decimals: Int get() = if (scale <= 0 || scale >= 1) 0 else minOf(3, Math.ceil(-Math.log10(scale) - 1e-9).toInt())
}

class DbcMessage(val id: Int, val ext: Boolean, val name: String, val dlc: Int) {
    val signals = ArrayList<DbcSignal>()
    var muxSig: DbcSignal? = null
    @Volatile var count = 0L
}

class Dbc(val messages: List<DbcMessage>, val signals: List<DbcSignal>, val skipped: Int) {
    /** Added to every 11-bit DBC ID: bus ID = DBC ID + offset (an ECU with a configurable base, e.g. rusEFI). */
    @Volatile var idOffset = 0
    private val byKey = messages.associateBy { (if (it.ext) 1L shl 32 else 0L) or it.id.toLong() }

    /** Lowest 11-bit message ID, -1 if none. */
    val baseId: Int get() = messages.filter { !it.ext }.minOfOrNull { it.id } ?: -1
    val lastId: Int get() = messages.filter { !it.ext }.maxOfOrNull { it.id } ?: -1

    fun find(name: String) = signals.firstOrNull { it.name.equals(name, true) }

    /** Decodes one frame; returns the message or null if not in the database. */
    fun decode(id0: Int, ext: Boolean, d0: ByteArray, now: Long): DbcMessage? {
        var id = id0
        if (!ext) { id -= idOffset; if (id !in 0..0x7FF) return null }
        val m = byKey[(if (ext) 1L shl 32 else 0L) or id.toLong()] ?: return null
        val d = ByteArray(8); d0.copyInto(d, 0, 0, minOf(8, d0.size))
        val muxv = m.muxSig?.let { physical(it, d).toLong() } ?: -1L
        for (s in m.signals) {
            if (s.mux >= 0 && s.mux.toLong() != muxv) continue
            val last = if (s.intel) s.start + s.len - 1 else (s.start / 8) * 8 + (7 - s.start % 8) + s.len - 1
            if (last / 8 >= d0.size) continue            // beyond the bytes received: keep the old value
            s.value = physical(s, d); s.timeMs = now
        }
        m.count++
        return m
    }

    companion object {
        fun extract(d: ByteArray, start: Int, len: Int, intel: Boolean): Long {
            val mask = if (len >= 64) -1L else (1L shl len) - 1
            if (intel) {
                var v = 0L
                for (i in 7 downTo 0) v = (v shl 8) or (d[i].toLong() and 0xFF)
                return (v ushr start) and mask
            }
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (d[i].toLong() and 0xFF)
            val msb = (start / 8) * 8 + (7 - start % 8)
            if (msb + len > 64) return 0
            return (v ushr (64 - (msb + len))) and mask
        }

        fun physical(s: DbcSignal, d: ByteArray): Double {
            val raw = extract(d, s.start, s.len, s.intel)
            val v = if (s.signed && s.len < 64 && (raw shr (s.len - 1)) and 1L == 1L) raw - (1L shl s.len) else raw
            return v * s.scale + s.offset
        }

        private val SG = Regex("""^\s*(\d+)\|(\d+)@([01])([+-])\s*\(([^,]+),([^)]+)\)\s*\[([^|]*)\|([^\]]*)\]\s*"([^"]*)".*""")

        fun parse(text: String): Dbc {
            val msgs = ArrayList<DbcMessage>(); val sigs = ArrayList<DbcSignal>()
            var skipped = 0
            for (raw in text.lineSequence()) {
                val p = raw.trim()
                if (p.startsWith("BO_ ")) {
                    val rest = p.substring(4).trim()
                    val idS = rest.substringBefore(' '); val colon = rest.indexOf(':')
                    val id = idS.toLongOrNull()
                    if (id == null || colon < 0) { skipped++; continue }
                    msgs += DbcMessage((id and 0x1FFFFFFF).toInt(), id and 0x80000000L != 0L,
                        rest.substring(idS.length, colon).trim(), rest.substring(colon + 1).trim().substringBefore(' ').toIntOrNull() ?: 8)
                } else if (p.startsWith("SG_ ")) {
                    val m = msgs.lastOrNull(); val colon = p.indexOf(':')
                    if (m == null || colon < 0) { skipped++; continue }
                    val head = p.substring(4, colon).trim().split(Regex("\\s+"))
                    val g = SG.matchEntire(p.substring(colon + 1))
                    val start = g?.groupValues?.get(1)?.toIntOrNull(); val len = g?.groupValues?.get(2)?.toIntOrNull()
                    val scale = g?.groupValues?.get(5)?.trim()?.toDoubleOrNull(); val off = g?.groupValues?.get(6)?.trim()?.toDoubleOrNull()
                    if (g == null || start == null || len == null || len !in 1..64 || start > 63 || scale == null || off == null) { skipped++; continue }
                    val mx = head.getOrNull(1) ?: ""
                    val mux = when { mx.startsWith("M") -> -2; mx.startsWith("m") -> mx.drop(1).takeWhile { it.isDigit() }.toIntOrNull() ?: -1; else -> -1 }
                    val s = DbcSignal(head[0], g.groupValues[9], msgs.size - 1, start, len, g.groupValues[3] == "1",
                        g.groupValues[4] == "-", mux, scale, off, g.groupValues[7].trim().toDoubleOrNull() ?: 0.0,
                        g.groupValues[8].trim().toDoubleOrNull() ?: 0.0)
                    sigs += s; m.signals += s
                    if (mux == -2) m.muxSig = s
                }
            }
            return Dbc(msgs, sigs, skipped)
        }
    }
}
