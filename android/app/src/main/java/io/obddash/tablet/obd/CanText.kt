package io.obddash.tablet.obd

/**
 * ELM327 answer lines with headers on and spaces off (ATH1 ATS0, CAN auto-format):
 * "7E8064100BE3FA813" = header 7E8, PCI 06, data. Multi-frame answers come as first
 * frame "7E8 10 14 .." + consecutive frames "7E8 21 ..". Reassembled per sender,
 * like the dash's obd_elm.c.
 */
object CanText {
    /** Answer lines -> payload per sender, for the protocol in use (CAN, K-line, J1850). */
    fun messages(lines: List<String>, protocol: io.obddash.tablet.elm.Protocol?): Map<String, IntArray> =
        if (protocol == null || protocol.can) messages(lines) else serial(lines)

    /**
     * K-line / J1850 with headers on: every line is one message.
     * ISO 9141-2 / J1850: 3 header bytes (priority, target, source), data, checksum.
     * KWP2000 (ISO 14230): format byte (0x80 | length; length 0 = a length byte follows),
     * target, source, data, checksum. Key = source address ("10" = engine).
     * Several messages from one ECU (03 with more than 3 codes, 09 02 VIN) are joined:
     * the service byte (09: service, PID, sequence) is dropped from the later ones.
     */
    fun serial(lines: List<String>): Map<String, IntArray> {
        val out = LinkedHashMap<String, MutableList<Int>>()
        for (l0 in lines) {
            val l = l0.replace(" ", "").uppercase()
            if (l.length < 8 || l.length % 2 != 0 || !l.all { it in "0123456789ABCDEF" }) continue
            val b = (l.indices step 2).map { l.substring(it, it + 2).toInt(16) }
            val fmt = b[0]
            val (start, len) = when {
                fmt and 0x80 != 0 && fmt and 0x3F != 0 -> 3 to (fmt and 0x3F)               // KWP, length in the format byte
                fmt and 0x80 != 0 && b.size > 4 -> 4 to b[3]                                 // KWP, separate length byte
                else -> 3 to b.size - 4                                                      // ISO 9141 / J1850: drop checksum
            }
            if (len <= 0 || start + len > b.size) continue
            val data = b.subList(start, start + len)
            val key = "%02X".format(b[2])
            val acc = out[key]
            if (acc == null) out[key] = data.toMutableList()
            else acc += data.drop(if (data[0] == 0x49) 3 else 1)
        }
        return out.mapValues { it.value.toIntArray() }
    }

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
