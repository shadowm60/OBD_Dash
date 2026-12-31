package io.obddash.tablet.obd

import android.content.Context
import io.obddash.tablet.Link
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

data class FreezeValue(val name: String, val value: String, val unit: String)

data class DtcState(
    val busy: String = "",                  // job running, "" = idle
    val readAt: Long = 0,                   // 0 = never read
    val mil: Boolean? = null,
    val milCount: Int? = null,
    val codes: List<Dtc> = emptyList(),
    val freezeDtc: String? = null,
    val freeze: List<FreezeValue> = emptyList(),
    val message: String = "",
)

/** Service 03 / 07 / 0A (read), 04 (clear), 02 (freeze frame) over the adapter, all ECUs. */
class Dtcs(context: Context, private val link: Link) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val texts = DtcTexts.load(context)
    private val _state = MutableStateFlow(DtcState())
    val state: StateFlow<DtcState> = _state.asStateFlow()

    /** Set by the app: text from the car's learned data / chosen Diag database (wins over generic.txt). */
    var extraText: (String) -> String? = { null }

    fun textFor(code: String) = extraText(code) ?: texts[code] ?: DtcCodes.group(code)

    /** After an own text was saved: the shown codes get it. */
    fun retext() { _state.value = _state.value.copy(codes = _state.value.codes.map { it.copy(text = textFor(it.code)) }) }

    private fun job(name: String, block: suspend () -> Unit) {
        if (_state.value.busy.isNotEmpty()) return
        if (link.elm == null) { _state.value = _state.value.copy(message = "connect the adapter first (Adapter page)"); return }
        _state.value = _state.value.copy(busy = name, message = "")
        scope.launch {
            try {
                block()
            } catch (e: IOException) {
                _state.value = _state.value.copy(message = "${e.message}")
            } finally {
                _state.value = _state.value.copy(busy = "")
            }
        }
    }

    /** Request -> payloads per sender (empty on NO DATA). */
    private suspend fun ask(cmd: String, timeoutMs: Long = 5000): Map<String, IntArray> {
        val e = link.elm ?: throw IOException("adapter not connected")
        return CanText.messages(e.request(0x7DF, 0, cmd, timeoutMs).lines, e.protocol)
    }

    fun read() = job("reading") { readNow() }

    private suspend fun readNow() {
        var mil: Boolean? = null; var cnt: Int? = null
        for (p in ask("0101").values) {
            val d = Pids.splitAnswer(p)[0x01] ?: continue
            mil = (mil ?: false) || (d[0] and 0x80) != 0
            cnt = (cnt ?: 0) + (d[0] and 0x7F)
        }
        val found = LinkedHashMap<Pair<String, String>, MutableSet<DtcKind>>()     // (ecu, code) -> kinds
        for (k in DtcKind.entries) {
            for ((head, p) in ask("%02X".format(k.service))) {
                if (p.isEmpty() || p[0] != k.service + 0x40) continue
                for (c in DtcCodes.parse(p)) found.getOrPut(DtcCodes.ecuName(head) to c) { sortedSetOf() } += k
            }
        }
        val list = found.map { (key, kinds) -> Dtc(key.second, kinds, key.first, textFor(key.second)) }
        _state.value = _state.value.copy(readAt = System.currentTimeMillis(), mil = mil, milCount = cnt,
            codes = list.sortedWith(compareBy({ it.kinds.min() }, { it.ecu }, { it.code })),
            message = if (list.isEmpty()) "no trouble codes" else "${list.size} code(s)")
        link.say("DTC: ${list.joinToString { "${it.code} ${it.kinds.joinToString("/") { k -> k.title }}" }.ifEmpty { "none" }}")
    }

    /** Text for dtc_obd_<date>.txt (Logs page). */
    fun report(adapter: String): String {
        val st = _state.value
        val b = StringBuilder("OBD Dash tablet - OBD trouble codes (Service 03 / 07 / 0A)\n")
        b.append("Date: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(st.readAt))}\n")
        b.append("Adapter: $adapter\n")
        b.append("MIL: ${when (st.mil) { true -> "on"; false -> "off"; null -> "not read" }}, ${st.milCount ?: "?"} stored code(s) reported\n\n")
        if (st.codes.isEmpty()) b.append("No trouble codes.\n")
        for (d in st.codes) b.append("%-6s %-26s %-13s %s\n".format(d.code, d.kinds.joinToString(", ") { it.title }, d.ecu, d.text))
        if (st.freezeDtc != null) {
            b.append("\nFreeze frame of ${st.freezeDtc}:\n")
            for (v in st.freeze) b.append("  %-24s %s %s\n".format(v.name, v.value, v.unit))
        }
        return b.toString()
    }

    /** Service 04: clears codes, freeze frame and readiness in every emission ECU. */
    fun clear() = job("clearing") {
        val r = ask("04", 10_000)
        val ok = r.values.any { it.isNotEmpty() && it[0] == 0x44 }
        val nrc = r.values.firstOrNull { it.size >= 3 && it[0] == 0x7F }?.get(2)
        link.say("DTC: clear ${if (ok) "OK" else "refused${nrc?.let { " (NRC %02X)".format(it) } ?: ""}"}")
        readNow()
        if (ok) _state.value = _state.value.copy(freezeDtc = null, freeze = emptyList())
        _state.value = _state.value.copy(message = if (ok) "cleared, read again: ${_state.value.message}"
            else "clear refused${if (nrc == 0x22) " (conditions not correct: engine off, ignition on)" else ""}")
    }

    /** Service 02 frame 0: the DTC that stored it (PID 02), then every supported PID we can decode. */
    fun freezeFrame() = job("reading freeze frame") {
        var dtc: String? = null
        for (p in ask("020200").values) {
            if (p.size >= 5 && p[0] == 0x42 && p[1] == 0x02) {
                val c = (p[3] shl 8) or p[4]
                if (c != 0) dtc = DtcCodes.format(c)
            }
        }
        if (dtc == null) {
            _state.value = _state.value.copy(freezeDtc = null, freeze = emptyList(), message = "no freeze frame stored")
            return@job
        }
        val sup = HashSet<Int>()
        var base = 0
        while (base <= 0xC0) {
            var more = false
            for (p in ask("02%02X00".format(base)).values) {
                if (p.size >= 7 && p[0] == 0x42 && p[1] == base) {
                    sup += Pids.bitmap(base, p.copyOfRange(3, 7)); more = (base + 0x20) in sup
                }
            }
            if (!more) break
            base += 0x20
        }
        val vals = ArrayList<FreezeValue>()
        for (pid in Pids.all) {
            if (pid.pid !in sup || pid.pid == 0x01) continue
            for (p in ask("02%02X00".format(pid.pid)).values) {
                if (p.size >= 3 + pid.len && p[0] == 0x42 && p[1] == pid.pid) {
                    vals += FreezeValue(pid.name, pid.format(pid.decode(p.copyOfRange(3, 3 + pid.len))), pid.unit)
                    break
                }
            }
        }
        _state.value = _state.value.copy(freezeDtc = dtc, freeze = vals,
            message = "freeze frame of $dtc: ${vals.size} values")
    }
}
