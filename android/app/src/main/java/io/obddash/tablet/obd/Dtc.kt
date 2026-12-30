package io.obddash.tablet.obd

import android.content.Context

enum class DtcKind(val title: String, val service: Int) {
    STORED("stored", 0x03), PENDING("pending", 0x07), PERMANENT("permanent", 0x0A)
}

/** One code of one ECU; [kinds] = every list it was in (stored, pending, permanent). */
data class Dtc(val code: String, val kinds: Set<DtcKind>, val ecu: String, val text: String)

object DtcCodes {
    private val SYSTEM = "PCBU"

    /** Two code bytes -> "P0301" (SAE J2012). */
    fun format(code: Int): String =
        "%c%X%03X".format(SYSTEM[(code shr 14) and 3], (code shr 12) and 3, code and 0xFFF)

    /**
     * Answer to 03 / 07 / 0A (payload starting with 0x43 / 0x47 / 0x4A) -> codes.
     * ISO 15765-4 (CAN) puts a count byte after the SID (even length); older transports
     * don't (odd length). Same rule as the dash's obd_dtc_parse.
     */
    fun parse(p: IntArray): List<String> {
        if (p.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var i = if (p.size % 2 == 0) 2 else 1
        while (i + 1 < p.size) {
            val c = (p[i] shl 8) or p[i + 1]
            if (c != 0) out += format(c)
            i += 2
        }
        return out
    }

    /** SAE J2012 groups, used when there is no text for a code. */
    fun group(code: String): String {
        if (code.length != 5) return ""
        val maker = when (code[0]) {
            'P' -> code[1] == '1' || (code[1] == '3' && code[2] in '0'..'3')
            else -> code[1] == '1' || code[1] == '2'
        }
        if (maker) return "manufacturer specific"
        if (code[0] != 'P') return when (code[0]) { 'C' -> "chassis"; 'B' -> "body"; else -> "network" }
        if (code[1] == '3') return ""
        return when (code[2]) {
            '0', '1', '2' -> "fuel and air metering"
            '3' -> "ignition system or misfire"
            '4' -> "auxiliary emission controls"
            '5' -> "vehicle speed, idle control, auxiliary inputs"
            '6' -> "computer and output circuits"
            '7', '8', '9' -> "transmission"
            else -> ""
        }
    }

    /** ECU name from the answer header (ISO 15765-4 legislated addresses). */
    fun ecuName(header: String): String = when (header) {
        "7E8", "18DAF110", "10" -> "Engine"; "7E9", "18DAF118", "18" -> "Transmission"
        else -> "ECU $header"
    }
}

/** Trouble code texts from the dash's database files ([dtc] section, ecu `*` only). */
class DtcTexts(private val map: Map<String, String>) {
    operator fun get(code: String): String? = map[code]
    val size get() = map.size

    companion object {
        fun parse(text: String): Map<String, String> {
            val m = HashMap<String, String>()
            var inDtc = false
            for (raw in text.lineSequence()) {
                val l = raw.substringBefore('#').trim()
                if (l.startsWith("[")) { inDtc = l == "[dtc]"; continue }
                if (!inDtc || l.isEmpty()) continue
                val c = l.split('|').map { it.trim() }
                if (c.size >= 3 && c[0] == "*" && c[1].length == 5) m[c[1].uppercase()] = c[2]
            }
            return m
        }

        fun load(context: Context): DtcTexts = DtcTexts(
            try { parse(context.assets.open("db/diag/generic.txt").bufferedReader().readText()) }
            catch (_: Exception) { emptyMap() })
    }
}
