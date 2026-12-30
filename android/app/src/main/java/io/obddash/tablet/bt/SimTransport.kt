package io.obddash.tablet.bt

import kotlinx.coroutines.delay

/**
 * A simulated ELM327 with one engine ECU, for trying the app without an adapter
 * (also in the emulator, which has no Bluetooth). Answers like a v2.3 adapter with
 * ATE0 ATS0 ATH1: "7E8 06 41 0C 1A F8".
 */
class SimTransport : BaseTransport() {
    override val title = "Simulated adapter"
    private var headers = true
    private var echo = true
    private var spaces = true
    private var t0 = System.currentTimeMillis()
    private val stored = mutableListOf(0x0301, 0x0171)          // P0301, P0171
    private val pending = mutableListOf(0x0420)                 // P0420
    private val permanent = mutableListOf(0x0301)               // stays after 04, as in a real car
    private var frozen = true

    override suspend fun open() {
        delay(300)
        t0 = System.currentTimeMillis()
    }

    override suspend fun write(data: ByteArray) {
        val cmd = String(data, Charsets.US_ASCII).trim().uppercase().replace(" ", "")
        delay(if (cmd.startsWith("AT")) 20 else 45)
        val out = StringBuilder()
        if (echo) out.append(cmd).append('\r')
        out.append(answer(cmd)).append("\r\r>")
        rxChannel.trySend(out.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun answer(c: String): String = when {
        c == "ATZ" -> { headers = false; echo = true; spaces = true; "\r\rELM327 v2.3" }
        c == "ATI" -> "ELM327 v2.3"
        c == "ATRV" -> "12.6V"
        c == "AT@1" -> "OBD Dash simulator"
        c == "ATDP" -> "ISO 15765-4 (CAN 11/500)"
        c == "ATE0" -> { echo = false; "OK" }
        c == "ATE1" -> { echo = true; "OK" }
        c == "ATH0" -> { headers = false; "OK" }
        c == "ATH1" -> { headers = true; "OK" }
        c == "ATS0" -> { spaces = false; "OK" }
        c == "ATS1" -> { spaces = true; "OK" }
        c.startsWith("AT") -> "OK"
        c == "0101" -> frame(if (stored.isEmpty()) "41 01 00 07 E5 00" else "41 01 8${stored.size} 07 E5 00")
        c == "03" -> dtcs(0x43, stored)
        c == "07" -> dtcs(0x47, pending)
        c == "0A" -> dtcs(0x4A, permanent)
        c == "04" -> { stored.clear(); pending.clear(); frozen = false; frame("44") }
        c.startsWith("02") && c.length == 6 -> freeze(c.substring(2, 4).toInt(16))
        c.startsWith("01") && c.length >= 4 -> obd01(c)
        c == "0902" -> frame("49 02 01 4B 4D 48 42 54 35 31 44 50 43 55 30 30 30 30 30 31")
        c.all { it in "0123456789ABCDEF" } -> "NO DATA"
        else -> "?"
    }

    /** "010C0D" or with a response count digit "010C0D1": up to 6 PIDs, one answer. */
    private fun obd01(c: String): String {
        val hex = if (c.length % 2 == 1) c.dropLast(1) else c
        val pids = (2 until hex.length step 2).map { hex.substring(it, it + 2).toInt(16) }
        if (pids.size > 6) return "?"
        val out = mutableListOf(0x41)
        for (p in pids) data(p)?.let { out += p; out += it }
        if (out.size == 1) return "NO DATA"
        return frame(out.joinToString(" ") { "%02X".format(it) })
    }

    private fun data(pid: Int): List<Int>? {
        val s = (System.currentTimeMillis() - t0) / 1000.0
        val wave = (kotlin.math.sin(s / 3.0) + 1) / 2          // 0..1, ~19 s period
        return when (pid) {
            0x00 -> listOf(0x1C, 0x3E, 0x80, 0x03)
            0x20 -> listOf(0x00, 0x00, 0x00, 0x01)
            0x40 -> listOf(0x40, 0x00, 0x00, 0x00)
            0x04 -> listOf((wave * 255).toInt())
            0x05 -> listOf((40 + minOf(90.0, s / 2)).toInt())
            0x06 -> listOf(128 + (kotlin.math.sin(s) * 10).toInt())
            0x0B -> listOf(30 + (wave * 70).toInt())
            0x0C -> { val r = ((800 + wave * 5200) * 4).toInt(); listOf(r shr 8, r and 0xFF) }
            0x0D -> listOf((wave * 120).toInt())
            0x0E -> listOf(128 + (wave * 60).toInt())
            0x0F -> listOf(65)
            0x11 -> listOf((wave * 255).toInt())
            0x1F -> { val t = s.toInt(); listOf(t shr 8 and 0xFF, t and 0xFF) }
            0x42 -> listOf(0x31, 0x38)
            else -> null
        }
    }

    /** 43 / 47 / 4A with the CAN count byte, then two bytes per code. */
    private fun dtcs(sid: Int, codes: List<Int>): String =
        frame((listOf(sid, codes.size) + codes.flatMap { listOf(it shr 8, it and 0xFF) }).joinToString(" ") { "%02X".format(it) })

    /** 02 pid 00: freeze frame 0 = the values at the time P0301 was stored. */
    private fun freeze(pid: Int): String {
        if (!frozen) return "NO DATA"
        val d: List<Int> = when (pid) {
            0x00 -> listOf(0x58, 0x3A, 0x00, 0x00)              // 02 04 05 0B 0C 0D 0F
            0x02 -> listOf(0x03, 0x01)
            0x04 -> listOf(0xB3)
            0x05 -> listOf(0x7C)
            0x0B -> listOf(0x55)
            0x0C -> listOf(0x2E, 0xE0)
            0x0D -> listOf(0x58)
            0x0F -> listOf(0x45)
            else -> return "NO DATA"
        }
        return frame((listOf(0x42, pid, 0x00) + d).joinToString(" ") { "%02X".format(it) })
    }

    /** One single frame (<= 7 data bytes) or a multi-frame answer, formatted like the adapter. */
    private fun frame(hex: String): String {
        val b = hex.split(" ").map { it.toInt(16) }
        val lines = mutableListOf<List<Int>>()
        if (b.size <= 7) {
            lines += listOf(b.size) + b
        } else {
            lines += listOf(0x10 or (b.size shr 8), b.size and 0xFF) + b.take(6)
            var i = 6; var sn = 1
            while (i < b.size) { lines += listOf(0x20 or (sn and 0xF)) + b.drop(i).take(7); i += 7; sn++ }
        }
        val sep = if (spaces) " " else ""
        return lines.joinToString("\r") { l ->
            (if (headers) "7E8$sep" else "") + l.joinToString(sep) { "%02X".format(it) }
        }
    }

    override fun close() {
        rxChannel.close()
    }
}
