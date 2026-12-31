package io.obddash.tablet.obd

import android.content.Context
import io.obddash.tablet.Link
import io.obddash.tablet.elm.Elm327
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/** How a selected PID is shown on the OBD page. */
enum class PidView(val title: String) { TILE("Tile"), DIAL("Dial"), GRAPH("Graph") }

/** One decoded value: when it came and how long since the one before (for the needle animation). */
data class Sample(val value: Float, val timeMs: Long, val intervalMs: Long)

data class ObdStatus(
    val phase: String = "stopped",
    val supported: Set<Int> = emptySet(),
    val valuesPerSec: Int = 0,
    val msPerRequest: Int = 0,
    val pidsPerRequest: Int = 0,
    val note: String = "",
)

/**
 * Service 01 live data over the adapter (the dash's comsm + obd_client for the ELM link):
 * reads the supported PIDs, then polls the selected and supported ones back to back,
 * several per request as long as the answer fits one frame.
 */
class Obd(context: Context, private val link: Link) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences("obd", Context.MODE_PRIVATE)

    private val _status = MutableStateFlow(ObdStatus())
    val status: StateFlow<ObdStatus> = _status.asStateFlow()
    private val _values = MutableStateFlow<Map<Int, Sample>>(emptyMap())
    val values: StateFlow<Map<Int, Sample>> = _values.asStateFlow()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()
    private val _selected = MutableStateFlow(
        prefs.getStringSet("sel", null)?.mapNotNull { it.toIntOrNull(16) }?.toSet() ?: Pids.defaults)
    val selected: StateFlow<Set<Int>> = _selected.asStateFlow()

    private var job: Job? = null

    private val _views = MutableStateFlow(Pids.all.associate { p ->
        p.pid to (prefs.getString("view:%02X".format(p.pid), null)?.let { runCatching { PidView.valueOf(it) }.getOrNull() }
            ?: if (p.pid == 0x0C || p.pid == 0x0D) PidView.DIAL else PidView.TILE) })
    val views: StateFlow<Map<Int, PidView>> = _views.asStateFlow()

    fun setView(pid: Int, v: PidView) {
        prefs.edit().putString("view:%02X".format(pid), v.name).apply()
        _views.update { it + (pid to v) }
    }

    /** Everything read since the last Start, kept after Stop for "Export". */
    val recording = Recording()
    private val _recorded = MutableStateFlow(0)
    /** Number of values in [recording] (updated at most every second). */
    val recorded: StateFlow<Int> = _recorded.asStateFlow()
    private var recordedAt = 0L

    /** Last 2 minutes of every PID, for the graphs. */
    private val history = HashMap<Int, ArrayDeque<Sample>>()
    fun history(pid: Int): List<Sample> = synchronized(history) { history[pid]?.toList() ?: emptyList() }

    private fun keep(pid: Int, s: Sample) = synchronized(history) {
        val q = history.getOrPut(pid) { ArrayDeque() }
        q.addLast(s)
        recording.add(pid, s.timeMs, s.value)
        if (s.timeMs - recordedAt >= 1000) { recordedAt = s.timeMs; _recorded.value = recording.size }
        while (q.isNotEmpty() && (s.timeMs - q.first().timeMs > HISTORY_MS || q.size > 3000)) q.removeFirst()
    }

    fun toggle(pid: Int) {
        _selected.update { if (pid in it) it - pid else it + pid }
        prefs.edit().putStringSet("sel", _selected.value.map { "%02X".format(it) }.toSet()).apply()
        if (pid !in _selected.value) _values.update { it - pid }     // deselect invalidates at once
    }

    fun start() {
        if (job?.isActive == true) return
        val e = link.elm ?: return link.say("OBD: adapter not connected")
        _running.value = true
        recording.clear(); _recorded.value = 0
        job = scope.launch {
            try {
                run(e)
            } finally {
                link.say(if (e.closed) "OBD: stopped, adapter connection lost" else "OBD: stopped")
                saidPhase = ""
                _running.value = false
                _recorded.value = recording.size
                _values.value = emptyMap()
                synchronized(history) { history.clear() }
                _status.update { it.copy(phase = if (e.closed) "adapter lost" else "stopped", valuesPerSec = 0) }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private var saidPhase = ""
    private fun phase(p: String, note: String? = null) {
        _status.update { it.copy(phase = p, note = note ?: it.note) }
        val key = p.substringBefore(" (")                     // "no answer (3)" -> "no answer"
        if (key != saidPhase) { saidPhase = key; link.say("OBD: $p") }
    }

    // event log: the first few of each kind, the rest counted in the 10 s statistics
    private val saidCount = HashMap<String, Int>()
    private fun event(kind: String, text: String) {
        val n = (saidCount[kind] ?: 0) + 1
        saidCount[kind] = n
        if (n <= 5) link.say("OBD: $text" + if (n == 5) "  (more of these only counted in the statistics)" else "")
    }

    /** Adapter text that is not a CAN frame: CAN ERROR, BUS INIT...ERROR, UNABLE TO CONNECT, BUFFER FULL, ?, ... */
    private fun adapterErrors(lines: List<String>) = lines.filter { l ->
        val h = l.replace(" ", "")
        !(h.length >= 5 && h.all { it.uppercaseChar() in "0123456789ABCDEF" }) && l != "NO DATA" && l != "OK" }

    private suspend fun run(e: Elm327) {
        _status.value = ObdStatus(phase = "reading supported PIDs")
        var supported = emptySet<Int>()
        while (supported.isEmpty()) {
            supported = discover(e)
            if (supported.isEmpty() && link.autoProtocol && !e.protocolFound) {
                phase("searching the protocol")
                if (link.search(e)) { supported = discover(e) }
            }
            if (supported.isEmpty()) {
                phase("no answer to 01 00 (ignition on?), retrying")
                delay(2000)
            }
            if (e.closed) return
        }
        _status.update { it.copy(supported = supported) }
        val proto = e.protocol
        link.say("OBD: ${supported.size} PIDs supported${proto?.let { " on ${it.name}" } ?: ""}")

        val sched = Scheduler()
        // several PIDs per request only over CAN (ISO 15765-4); K-line / J1850: one at a time
        var maxPids = if (proto == null || proto.can) 6 else 1
        var countDigit = proto == null || proto.can          // "010C0D1": answer after the first frame, no waiting
        var quiet = 0
        var reqs = 0; var reqMs = 0L; var nvals = 0; var npids = 0
        var tick = System.currentTimeMillis()
        // 10 s statistics for the event log
        var sReq = 0; var sMs = 0L; var sMax = 0L; var sVals = 0; var sTimeouts = 0; var sNoData = 0; var sErr = 0
        var sTick = tick
        saidCount.clear()
        phase("running")
        while (scope.isActive && !e.closed) {
            val pids = Pids.all.filter { it.pid in _selected.value && it.pid in supported }
            val now = System.currentTimeMillis()
            if (now - tick >= 1000) {
                _status.update {
                    it.copy(valuesPerSec = (nvals * 1000 / (now - tick)).toInt(),
                        msPerRequest = if (reqs > 0) (reqMs / reqs).toInt() else 0,
                        pidsPerRequest = if (reqs > 0) (npids + reqs / 2) / reqs else 0)
                }
                tick = now; reqs = 0; reqMs = 0; nvals = 0; npids = 0
            }
            if (now - sTick >= 10_000) {
                link.say("OBD stats 10 s: $sReq requests, avg ${if (sReq > 0) sMs / sReq else 0} ms, max $sMax ms, " +
                    "${sVals / 10} values/s, $sTimeouts timeouts, $sNoData NO DATA, $sErr adapter errors, ${maxPids} PIDs/request max")
                sReq = 0; sMs = 0; sMax = 0; sVals = 0; sTimeouts = 0; sNoData = 0; sErr = 0; sTick = now
            }
            val batch = sched.batch(pids, now, maxPids)
            if (batch.isEmpty()) {
                phase(if (pids.isEmpty()) "nothing selected that the car supports" else "running")
                delay(100); continue
            }
            val cmd = "01" + batch.joinToString("") { it.hex } + if (countDigit) "1" else ""
            val r = try {
                e.request(0x7DF, 0, cmd, 2000)
            } catch (ex: IOException) {
                if (e.closed) { link.say("OBD: adapter connection lost during $cmd"); return }
                sTimeouts++; event("timeout", "$cmd: ${ex.message}")
                quiet++; phase("no answer ($quiet)"); continue
            }
            sReq++; sMs += r.ms; if (r.ms > sMax) sMax = r.ms
            adapterErrors(r.lines).takeIf { it.isNotEmpty() }?.let { errs ->
                sErr++; event("adapter:" + errs.first().take(12), "$cmd -> adapter: ${errs.joinToString(" | ")}")
            }
            if (r.lines.any { it == "NO DATA" }) { sNoData++; event("nodata", "$cmd -> NO DATA") }
            if (countDigit && r.lines.any { it == "?" }) {
                countDigit = false; link.say("OBD: adapter refuses the response count, sending without"); continue
            }
            reqs++; reqMs += r.ms; npids += batch.size
            val got = HashMap<Int, IntArray>()
            for (payload in CanText.messages(r.lines, proto).values) got += Pids.splitAnswer(payload)
            if (got.isEmpty()) {
                if (batch.size > 1) {
                    maxPids = 1
                    phase("running", "ECU accepts 1 PID per request")
                    link.say("OBD: no answer to $cmd, falling back to 1 PID per request")
                } else {
                    quiet++; phase("no answer ($quiet)")
                    if (quiet >= 8) delay(1000)
                }
                continue
            }
            if (quiet > 0) { quiet = 0; phase("running") }
            val t = System.currentTimeMillis()
            _values.update { old ->
                val m = old.toMutableMap()
                for ((pid, d) in got) {
                    val p = Pids[pid] ?: continue
                    if (pid !in _selected.value) continue
                    val prev = old[pid]
                    val smp = Sample(p.decode(d), t, if (prev != null) (t - prev.timeMs).coerceIn(30, 2000) else 300)
                    m[pid] = smp
                    keep(pid, smp)
                    nvals++; sVals++
                }
                m
            }
        }
    }

    /** 01 00, 01 20, .. as long as the bitmap says the next range exists; all ECUs together. */
    private suspend fun discover(e: Elm327): Set<Int> {
        val s = HashSet<Int>()
        var base = 0
        while (base <= 0xC0) {
            val r = try { e.request(0x7DF, 0, "01%02X".format(base), 5000) } catch (_: IOException) { break }
            var any = false
            for (payload in CanText.messages(r.lines, e.protocol).values) {
                val d = Pids.splitAnswer(payload)[base] ?: continue
                s += Pids.bitmap(base, d); any = true
            }
            if (!any || (base + 0x20) !in s) break
            base += 0x20
        }
        return s.filter { it % 0x20 != 0 }.toSet()
    }
}

const val HISTORY_MS = 120_000L
