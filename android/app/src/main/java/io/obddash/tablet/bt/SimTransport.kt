package io.obddash.tablet.bt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * A simulated ELM327 with one engine ECU, for trying the app without an adapter
 * (also in the emulator, which has no Bluetooth). Answers like a v2.3 adapter with
 * ATE0 ATS0 ATH1: "7E8 06 41 0C 1A F8".
 */
class SimTransport(private val carProto: Char = '6') : BaseTransport() {
    override val title = "Simulated adapter"
    private var headers = true
    private var echo = true
    private var spaces = true
    private var t0 = System.currentTimeMillis()
    private val stored = mutableListOf(0x0301, 0x0171)          // P0301, P0171
    private val pending = mutableListOf(0x0420)                 // P0420
    private val permanent = mutableListOf(0x0301)               // stays after 04, as in a real car
    private var frozen = true
    private var tx = 0x7DF                  // ATSH
    private var rxId = 0                    // ATCRA (0 = automatic)
    private val engineDtcs = mutableListOf(0x030100 to 0x2F, 0x017100 to 0x08)   // UDS: P0301 failed+confirmed, P0171 confirmed
    private var gearDtcs = true
    private val simScope = CoroutineScope(Dispatchers.Default)
    private var monitorJob: Job? = null
    private var cf = 0; private var cm = 0                  // ATCF / ATCM
    private var sp = '0'                                    // ATSP (0 = auto: the car's protocol)
    private var busInit = false                             // K-line: first request does the init
    private val kline get() = carProto in '1'..'5'

    override suspend fun open() {
        delay(300)
        t0 = System.currentTimeMillis()
    }

    override suspend fun write(data: ByteArray) {
        if (monitorJob != null) {                        // any character stops ATMA
            monitorJob?.cancel(); monitorJob = null
            rxChannel.trySend("\r>".toByteArray()); return
        }
        val cmd = String(data, Charsets.US_ASCII).trim().uppercase().replace(" ", "")
        if (cmd == "ATMA") { monitor(); return }
        delay(if (cmd.startsWith("AT")) 20 else if (kline) 90 else 45)
        val out = StringBuilder()
        if (echo) out.append(cmd).append('\r')
        out.append(wrongProtocol(cmd) ?: answer(cmd)).append("\r\r>")
        rxChannel.trySend(out.toString().toByteArray(Charsets.US_ASCII))
    }

    /** A request on a protocol the simulated car doesn't use: what a real adapter answers. */
    private suspend fun wrongProtocol(c: String): String? {
        if (c.startsWith("AT") || !c.all { it in "0123456789ABCDEF" }) return null
        val p = if (sp == '0') carProto else sp
        if (p == carProto) {
            if (kline && !busInit) { delay(if (carProto == '5') 400 else 2600); busInit = true; if (sp == '0') return "BUS INIT: ...OK\r" + answer(c) }
            return null
        }
        return when (p) {
            in '6'..'9' -> { delay(250); if ((p == '6' || p == '7') == (carProto == '6' || carProto == '7') || carProto !in '6'..'9') "NO DATA" else "CAN ERROR" }
            '3', '4' -> { delay(3000); "BUS INIT: ...ERROR" }
            '5' -> { delay(600); "BUS INIT: ERROR" }
            else -> { delay(200); "NO DATA" }
        }
    }

    private fun answer(c: String): String = when {
        c.startsWith("ATSP") && c.length == 5 -> { sp = c[4]; busInit = false; "OK" }
        c == "ATZ" -> { headers = false; echo = true; spaces = true; sp = '0'; busInit = false; "\r\rELM327 v2.3" }
        c == "ATI" -> "ELM327 v2.3"
        c == "ATRV" -> "12.6V"
        c == "AT@1" -> "OBD Dash simulator"
        c == "ATDP" -> io.obddash.tablet.elm.Protocols[if (sp == '0') carProto else sp]?.name ?: "AUTO"
        c == "ATE0" -> { echo = false; "OK" }
        c == "ATE1" -> { echo = true; "OK" }
        c == "ATH0" -> { headers = false; "OK" }
        c == "ATH1" -> { headers = true; "OK" }
        c == "ATS0" -> { spaces = false; "OK" }
        c == "ATS1" -> { spaces = true; "OK" }
        c.startsWith("ATCF") -> { cf = c.substring(4).toIntOrNull(16) ?: 0; "OK" }
        c.startsWith("ATCM") -> { cm = c.substring(4).toIntOrNull(16) ?: 0; "OK" }
        c == "ATCRA" || c == "ATAR" -> { rxId = 0; cf = 0; cm = 0; "OK" }
        c.startsWith("ATSH") -> { tx = c.substring(4).toIntOrNull(16) ?: tx; "OK" }
        c == "ATCRA" -> { rxId = 0; "OK" }
        c.startsWith("ATCRA") -> { rxId = c.substring(5).toIntOrNull(16) ?: 0; "OK" }
        c.startsWith("AT") -> "OK"
        tx != 0x7DF && c.all { it in "0123456789ABCDEF" } -> diag(c)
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
            0x40 -> listOf(0x40, 0x00, 0x00, 0x01)              // 42, next range
            // diesel after-treatment: 2 min soot cycle, the last 20 s a regeneration
            0x60 -> listOf(0x00, 0x00, 0x01, 0x51)              // 78 7A 7C, next range
            0x80 -> listOf(0x08, 0x20, 0x00, 0x01)              // 85 8B, next range
            0xA0 -> listOf(0x04, 0x00, 0x00, 0x00)              // A6
            0x78 -> { val (t, _) = dpfSim(s, wave); val e = ((t + 60 + 40) * 10).toInt(); val e2 = ((t - 20 + 40) * 10).toInt()
                listOf(0x03, e shr 8, e and 0xFF, e2 shr 8, e2 and 0xFF, 0, 0, 0, 0) }
            0x7A -> { val (_, load) = dpfSim(s, wave); val dp = ((1.0 + load * 18 + wave * 2) * 100).toInt()
                val pin = ((103.0 + load * 18 + wave * 2) * 100).toInt(); val pout = (102.0 * 100).toInt()
                listOf(0x07, dp shr 8, dp and 0xFF, pin shr 8, pin and 0xFF, pout shr 8, pout and 0xFF) }
            0x7C -> { val (t, _) = dpfSim(s, wave); val a = ((t + 40) * 10).toInt(); val b = ((t - 25 + 40) * 10).toInt()
                listOf(0x03, a shr 8, a and 0xFF, b shr 8, b and 0xFF, 0, 0, 0, 0) }
            0x8B -> { val (_, load) = dpfSim(s, wave); val regen = s % 120 >= 100
                listOf(0x73, if (regen) 0x03 else 0x00, (load * 255).toInt(), 0x02, 0x58, 0x01, 0xC2) }   // 600 min, 450 km
            0x85 -> listOf(0x05, 0x00, 0x14, 0x00, 0x00, 160, 0, 0, 0, 0)                                    // 0.1 l/h, 63 %
            0xA6 -> { val o = (1234567 + s * 0.2).toLong(); listOf((o shr 24).toInt() and 0xFF, (o shr 16).toInt() and 0xFF, (o shr 8).toInt() and 0xFF, o.toInt() and 0xFF) }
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

    /** (DPF inlet temperature °C, soot load 0..1): load builds up over 100 s, then 20 s regen at ~600 °C. */
    private fun dpfSim(s: Double, wave: Double): Pair<Double, Double> {
        val c = s % 120
        return if (c < 100) (240 + wave * 120) to c / 100 else (600 + wave * 30) to 1 - (c - 100) / 20
    }

    /**
     * ATMA: broadcast frames like a Hyundai i20 PB (IDs of the owner's hyundai_i20_pb.dbc:
     * 0A0 load / coolant / rpm / speed / throttle, 329 engine temp, 545 battery), ~100 frames/s,
     * filtered by ATCF / ATCM.
     */
    private fun monitor() {
        monitorJob = simScope.launch {
            var n = 0
            while (isActive) {
                val s = (System.currentTimeMillis() - t0) / 1000.0
                val wave = (kotlin.math.sin(s / 3.0) + 1) / 2
                val rpm = ((800 + wave * 5200) * 4).toInt()
                val frames = listOf(
                    0x0A0 to listOf((wave * 255).toInt(), (40 + minOf(90.0, s / 2)).toInt() + 40 - 40, rpm and 0xFF, rpm shr 8,
                        (wave * 120).toInt(), (wave * 255).toInt(), 0, 0),
                    0x329 to listOf(0, ((88 + 48) / 0.75).toInt(), 0, 0, 0, 0, 0, 0),
                    0x545 to listOf(0, 0, 0, 138 + (wave * 6).toInt(), 0, 0, 0, 0),
                    0x7A0 to listOf(1, 2, 3, 4, 5, 6, 7, 8),                      // not in the DBC
                )
                val (id, d) = frames[if (n % 10 == 0) 1 + (n / 10) % 3 else 0]
                n++
                if ((id and cm) == (cf and cm)) {
                    rxChannel.trySend(("%03X".format(id) + d.joinToString("") { "%02X".format(it) } + "\r").toByteArray())
                }
                delay(10)
            }
        }
    }

    /** Physical requests: 7E0 = engine (UDS), 7E1 = gearbox (KWP), nothing else answers. */
    private fun diag(c: String): String {
        val r = (0 until c.length / 2).map { c.substring(2 * it, 2 * it + 2).toInt(16) }
        val hx = { l: List<Int> -> l.joinToString(" ") { "%02X".format(it) } }
        val ascii = { t: String -> t.map { it.code } }
        val s = (System.currentTimeMillis() - t0) / 1000.0
        val wave = (kotlin.math.sin(s / 3.0) + 1) / 2
        fun neg(sid: Int, nrc: Int) = hx(listOf(0x7F, sid, nrc))
        val head = if (rxId != 0) "%03X".format(rxId) else "%03X".format(tx + 8)
        val ans: String? = when (tx) {
            0x7E0 -> when {
                r == listOf(0x3E, 0x00) -> "7E 00"
                r == listOf(0x10, 0x81) -> null                              // UDS: 81 = suppress answer
                r.size == 3 && r[0] == 0x22 -> when ((r[1] shl 8) or r[2]) {
                    0xF190 -> hx(listOf(0x62, 0xF1, 0x90) + ascii("KMHBT51DPCU000001"))
                    0xF187 -> hx(listOf(0x62, 0xF1, 0x87) + ascii("39110-03050"))
                    0xF189 -> hx(listOf(0x62, 0xF1, 0x89) + ascii("SIM 1.0"))
                    0xF18C -> hx(listOf(0x62, 0xF1, 0x8C) + ascii("SIM0000001"))
                    0xF197 -> hx(listOf(0x62, 0xF1, 0x97) + ascii("SIMULATOR"))
                    0xF40C -> { val v = ((800 + wave * 5200) * 4).toInt(); hx(listOf(0x62, 0xF4, 0x0C, v shr 8, v and 0xFF)) }
                    0xF40D -> hx(listOf(0x62, 0xF4, 0x0D, (wave * 120).toInt()))
                    0xF405 -> hx(listOf(0x62, 0xF4, 0x05, (40 + minOf(90.0, s / 2)).toInt()))
                    else -> neg(0x22, 0x31)
                }
                r == listOf(0x19, 0x02, 0xFF) -> hx(listOf(0x59, 0x02, 0xFF) +
                    engineDtcs.flatMap { (code, st) -> listOf(code shr 16, (code shr 8) and 0xFF, code and 0xFF, st) })
                r == listOf(0x14, 0xFF, 0xFF, 0xFF) -> { engineDtcs.clear(); "54" }
                r.isNotEmpty() -> neg(r[0], 0x11)
                else -> null
            }
            0x7E1 -> when {
                r == listOf(0x3E, 0x00) -> null                              // KWP ECU: no UDS tester present
                r == listOf(0x10, 0x81) -> "50 81"
                r == listOf(0x1A, 0x90) -> hx(listOf(0x5A, 0x90) + ascii("KMHBT51DPCU000001"))
                r == listOf(0x1A, 0x91) -> hx(listOf(0x5A, 0x91) + ascii("46300-23050"))
                r.size >= 2 && r[0] == 0x18 -> if (gearDtcs) "58 01 07 00 E0" else "58 00"   // P0700, present + MIL
                r == listOf(0x14, 0xFF, 0x00) -> { gearDtcs = false; "54 FF 00" }
                r == listOf(0x21, 0x01) -> {
                    val rpm = (800 + wave * 5200).toInt()
                    hx(listOf(0x61, 0x01, 0x00, 0x00, 0x7E, 0x00, 0x00, 0x00, 0x00, rpm and 0xFF, rpm shr 8,
                        0x00, (wave * 120).toInt(), 0x00, 0x5A, 0x00, 0x00, 0x00, (s.toInt() and 0xFF), 0x00))
                }
                r.isNotEmpty() && r[0] == 0x21 -> neg(0x21, 0x12)
                r.isNotEmpty() -> neg(r[0], 0x11)
                else -> null
            }
            else -> null
        }
        return if (ans == null) "NO DATA" else frame(ans, head)
    }

    /** 43 / 47 / 4A with the CAN count byte, then two bytes per code. */
    private fun dtcs(sid: Int, codes: List<Int>): String {
        if (!kline) return frame((listOf(sid, codes.size) + codes.flatMap { listOf(it shr 8, it and 0xFF) }).joinToString(" ") { "%02X".format(it) })
        // K-line / J1850: no count byte, 3 codes per message, padded with 0000
        val groups = codes.chunked(3).ifEmpty { listOf(emptyList()) }
        return groups.joinToString("\r") { g ->
            serial(listOf(sid) + (g + List(3 - g.size) { 0 }).flatMap { listOf(it shr 8, it and 0xFF) })
        }
    }

    /** One K-line / J1850 message with headers and checksum (ISO 9141 / J1850: 48 6B 10, KWP: 8x F1 10). */
    private fun serial(d: List<Int>): String {
        val h = if (carProto in '4'..'5') listOf(0x80 or d.size, 0xF1, 0x10) else listOf(0x48, 0x6B, 0x10)
        val all = h + d
        val sep = if (spaces) " " else ""
        val b = if (headers) all + (all.sum() and 0xFF) else d
        return b.joinToString(sep) { "%02X".format(it) }
    }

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
    private fun frame(hex: String, head0: String = "7E8"): String {
        val b = hex.split(" ").map { it.toInt(16) }
        if (kline) {
            if (b[0] == 0x49 && b.size > 7) return b.drop(3).chunked(4).mapIndexed { i, g -> serial(listOf(0x49, b[1], i + 1) + g) }.joinToString("\r")
            return serial(b)
        }
        val head = if (carProto == '7' || carProto == '9') head0.replace("7E8", "18DAF110") else head0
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
            (if (headers) "$head$sep" else "") + l.joinToString(sep) { "%02X".format(it) }
        }
    }

    override fun close() {
        monitorJob?.cancel()
        rxChannel.close()
    }
}
