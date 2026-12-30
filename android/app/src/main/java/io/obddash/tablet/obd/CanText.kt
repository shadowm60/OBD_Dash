package io.obddash.tablet.obd

/**
 * ELM327 answer lines with headers on and spaces off (ATH1 ATS0, CAN auto-format):
 * "7E8064100BE3FA813" = header 7E8, PCI 06, data. Multi-frame answers come as first
 * frame "7E8 10 14 .." + consecutive frames "7E8 21 ..". Reassembled per sender,
 * like the dash's obd_elm.c.
 */
object CanText {
    fun messages(lines: List<String>): Map<String, IntArray> {
        val out = LinkedHashMap<String, IntArray>()
        val partial = HashMap<String, Pair<Int, MutableList<Int>>>()     // header -> (total, bytes)
        for (l0 in lines) {
            val l = l0.replace(" ", "").uppercase()
            if (l.isEmpty() || !l.all { it in "0123456789ABCDEF" }) continue
            val hl = if (l.length % 2 == 1) 3 else 8                        // 11-bit: odd, 29-bit: even
            if (l.length < hl + 2) continue
            val head = l.substring(0, hl)
            val b = (hl until l.length step 2).map { l.substring(it, it + 2).toInt(16) }
            when (b[0] shr 4) {
                0 -> { val n = b[0] and 0xF; if (n in 1..b.size - 1) out[head] = b.subList(1, 1 + n).toIntArray() }
                1 -> { val n = ((b[0] and 0xF) shl 8) or b.getOrElse(1) { 0 }; partial[head] = n to b.drop(2).toMutableList() }
                2 -> partial[head]?.let { (n, acc) ->
                    acc += b.drop(1)
                    if (acc.size >= n) { out[head] = acc.take(n).toIntArray(); partial.remove(head) }
                }
            }
        }
        return out
    }
}
