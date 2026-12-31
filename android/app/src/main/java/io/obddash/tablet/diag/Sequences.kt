package io.obddash.tablet.diag

/** One request of a sequence, with an optional label. */
data class SeqStep(val request: ByteArray, val label: String) {
    override fun equals(other: Any?) = other is SeqStep && request.contentEquals(other.request) && label == other.label
    override fun hashCode() = request.contentHashCode() * 31 + label.hashCode()
}

/** A saved read sequence of one ECU; [repeatS] > 0 = run again every that many seconds until stopped. */
data class Sequence(val name: String, val ecu: String, val repeatS: Int, val steps: List<SeqStep>)

/**
 * Read sequences of a car, stored per car profile as a small text file:
 *
 *     [sequence] Warm-up check | ECM | 2
 *     10 03 | extended session
 *     22 F1 90 | VIN
 *     21 01 | live block 1
 *
 * Only read-only requests ([readRequestOk]: 22 / 21 / 1A / 19 / 18 / 09 / 01 / 3E, 10 01 / 03 / 81)
 * are accepted, as everywhere else in the app.
 */
object Sequences {
    class Error(msg: String) : Exception(msg)

    fun parse(text: String): List<Sequence> {
        val out = ArrayList<Sequence>()
        var head: Triple<String, String, Int>? = null
        var steps = ArrayList<SeqStep>()
        fun flush() { head?.let { (n, e, r) -> out += Sequence(n, e, r, steps) }; steps = ArrayList() }
        for ((i, raw) in text.lines().withIndex()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            if (line.lowercase().startsWith("[sequence]")) {
                flush()
                val c = line.substring(10).split('|').map { it.trim() }
                if (c.getOrElse(0) { "" }.isEmpty() || c.getOrElse(1) { "" }.isEmpty()) throw Error("line ${i + 1}: [sequence] name | ECU | repeat s")
                head = Triple(c[0], c[1], c.getOrElse(2) { "0" }.toIntOrNull() ?: 0)
                continue
            }
            if (head == null) throw Error("line ${i + 1}: request before the first [sequence]")
            val c = line.split('|').map { it.trim() }
            steps += step(c[0], c.getOrElse(1) { "" }) ?: throw Error("line ${i + 1}: '${c[0]}' is not a read request")
        }
        flush()
        return out
    }

    /** A request line (hex with spaces) -> step, null if it is not an allowed read request. */
    fun step(hex: String, label: String = ""): SeqStep? {
        val r = Hex.parse(hex) ?: return null
        if (r.size > 7 || !readRequestOk(r)) return null
        return SeqStep(r, label.replace('|', '/').replace('#', ' ').trim())
    }

    fun dump(list: List<Sequence>): String {
        val b = StringBuilder("# OBD Dash read sequences of this car (read-only requests): [sequence] name | ECU | repeat s, then request | label\n")
        for (s in list) {
            b.append("\n[sequence] ${clean(s.name)} | ${s.ecu} | ${s.repeatS}\n")
            for (st in s.steps) b.append(Hex.of(st.request)).append(if (st.label.isNotEmpty()) " | ${st.label}" else "").append('\n')
        }
        return b.toString()
    }

    fun clean(s: String) = s.replace('|', '/').replace('#', ' ').replace('[', '(').replace(']', ')').trim()
}
