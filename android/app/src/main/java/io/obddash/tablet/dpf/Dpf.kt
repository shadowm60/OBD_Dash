package io.obddash.tablet.dpf

import android.content.Context
import io.obddash.tablet.Link
import io.obddash.tablet.diag.Diag
import io.obddash.tablet.diag.Field
import io.obddash.tablet.diag.fmt
import io.obddash.tablet.obd.CanText
import io.obddash.tablet.obd.Obd
import io.obddash.tablet.obd.Point
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Values that standard OBD does not have, taken from [field] lines of the chosen Diag
 * database (manufacturer data, e.g. VW 22 xx xx, Hyundai 21 xx). Each role is filled by a field
 * whose name matches [pattern] unless the user picked another one (or none) on the page.
 */
enum class Role(val label: String, val pattern: Regex) {
    SOOT_MASS("Soot mass", Regex("soot.*(mass|gram|calc|meas)|ru(ss|ß).*masse|particulate.*mass", RegexOption.IGNORE_CASE)),
    SOOT_LOAD("Soot load", Regex("soot.*(load|level|%|percent)|(dpf|filter).*load", RegexOption.IGNORE_CASE)),
    ASH("Ash", Regex("\\bash\\b|ash.*(mass|load)|asche", RegexOption.IGNORE_CASE)),
    SINCE_REGEN("Distance since last regen", Regex("(distance|km|mileage).*(since|after|last).*regen", RegexOption.IGNORE_CASE)),
    TO_REGEN("Distance to next regen", Regex("(distance|km).*(to|until|next).*regen", RegexOption.IGNORE_CASE)),
    REGEN_STATUS("Regen status", Regex("regen.*(status|state|active|request|running)", RegexOption.IGNORE_CASE)),
    REGEN_COUNT("Regen count", Regex("regen.*(count|number|cycles)|number.*regen", RegexOption.IGNORE_CASE)),
    ADBLUE("AdBlue level", Regex("adblue|\\bdef\\b.*(level|tank)|urea.*level|reagent.*level", RegexOption.IGNORE_CASE)),
    ADBLUE_RANGE("AdBlue range", Regex("(adblue|def|urea|reagent).*(range|distance|km)", RegexOption.IGNORE_CASE)),
}

data class MakerValue(val field: Field, val value: Double?, val text: String, val error: String? = null)

data class DpfState(
    val running: Boolean = false,
    val status: String = "",
    val supported: Set<Int> = emptySet(),
    val reading: DpfReading = DpfReading(),
    val maker: Map<Role, MakerValue> = emptyMap(),
    val updated: Long = 0,
    val cycleMs: Long = 0,
    val regenSince: Long = 0,           // wall time the running regen started (seen by the app), 0 = none
    val lastRegenEnd: Long = 0,         // wall time the last regen ended (seen by the app)
    val lastRegenOdo: Double = -1.0,    // odometer at that moment (A6), -1 = unknown
    val lastRegenMin: Int = 0,          // its duration
)

/**
 * DPF page: polls the standard diesel PIDs one per request (they are 5-10 bytes each) and the
 * database fields of the roles, about once a second, while the page's Start is on. Stops OBD
 * polling (same adapter); a Dash monitor or Diag request stops this one's turn automatically.
 * Regen start / end are noticed from 8B (or the regen status field) and written to evt_.
 */
class Dpf(context: Context, private val link: Link, private val obd: Obd, private val diag: Diag) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences("dpf", Context.MODE_PRIVATE)
    private val _st = MutableStateFlow(DpfState(lastRegenEnd = prefs.getLong("lastEnd", 0),
        lastRegenOdo = prefs.getFloat("lastOdo", -1f).toDouble(), lastRegenMin = prefs.getInt("lastMin", 0)))
    val state: StateFlow<DpfState> = _st.asStateFlow()
    private var job: Job? = null

    // 10 minute history for the graphs (wall time as axis)
    private val hist = HashMap<String, ArrayDeque<Point>>()
    fun history(key: String): List<Point> = synchronized(hist) { hist[key]?.toList() ?: emptyList() }
    private fun keep(key: String, t: Long, v: Float?) {
        if (v == null) return
        synchronized(hist) {
            val q = hist.getOrPut(key) { ArrayDeque() }
            q.addLast(Point(t, v))
            while (q.isNotEmpty() && t - q.first().axisMs > 600_000) q.removeFirst()
        }
    }

    // ------------------------------------------------------------------ roles -> fields

    private fun key(f: Field) = "${f.ecu}|${f.request.joinToString("") { "%02X".format(it) }}|${f.name}"

    /** Fields of the chosen database that can fill [role]: name matches first, then all. */
    fun candidates(role: Role): List<Field> {
        val all = diag.state.value.db?.fields ?: return emptyList()
        return all.filter { role.pattern.containsMatchIn(it.name) } + all.filterNot { role.pattern.containsMatchIn(it.name) }
    }

    /** The field used for [role]: the user's choice, else the first name match, null = none. */
    fun fieldFor(role: Role): Field? {
        val all = diag.state.value.db?.fields ?: return null
        val chosen = prefs.getString("role:${role.name}:${diag.state.value.file}", null)
        if (chosen == "-") return null
        if (chosen != null) all.firstOrNull { key(it) == chosen }?.let { return it }
        return all.firstOrNull { role.pattern.containsMatchIn(it.name) }
    }

    fun choose(role: Role, f: Field?) {
        prefs.edit().putString("role:${role.name}:${diag.state.value.file}", f?.let { key(it) } ?: "-").apply()
        _st.update { it.copy(maker = it.maker - role) }
    }

    // ------------------------------------------------------------------ polling

    fun start() {
        if (job?.isActive == true) return
        val e = link.elm ?: return _st.update { it.copy(status = "connect the adapter first (Adapter page)") }
        if (obd.running.value) { obd.stop(); link.say("DPF: OBD polling stopped (same adapter)") }
        diag.stopLive()
        _st.update { it.copy(running = true, status = "reading supported PIDs") }
        link.say("DPF: started")
        job = scope.launch {
            try {
                val sup = obd.supportedPids(e)              // same list as the OBD page (read once per connection)
                val ask = DpfPids.PIDS.filter { it in sup }
                val diesel = ask.filter { it in DpfPids.DIESEL }
                link.say("DPF: car supports ${if (diesel.isEmpty()) "none" else diesel.joinToString(" ") { "%02X".format(it) }} of the standard DPF / exhaust PIDs")
                _st.update { it.copy(supported = sup, status = if (sup.isEmpty()) "no answer to 01 00 (ignition on?)"
                    else if (diesel.isEmpty()) "the car answers none of the standard DPF PIDs: only database fields" else "running") }
                while (currentCoroutineContext().isActive && !e.closed) {
                    val t0 = System.currentTimeMillis()
                    var r = _st.value.reading
                    for (pid in ask) {
                        val d = one(e, pid) ?: continue
                        r = DpfPids.decode(pid, d, r)
                    }
                    val maker = readMaker()
                    val t = System.currentTimeMillis()
                    keep("dp", t, r.dpCalc); keep("tin", t, r.tIn ?: r.egt.firstOrNull { it != null })
                    keep("soot", t, maker[Role.SOOT_MASS]?.value?.toFloat() ?: maker[Role.SOOT_LOAD]?.value?.toFloat() ?: r.trigger)
                    regenWatch(r, maker, t)
                    _st.update { it.copy(reading = r, maker = maker, updated = t, cycleMs = t - t0) }
                    delay(maxOf(100L, 1000 - (System.currentTimeMillis() - t0)))
                }
            } finally {
                link.say(if (e.closed) "DPF: stopped, adapter connection lost" else "DPF: stopped")
                _st.update { it.copy(running = false, status = if (e.closed) "adapter lost" else "stopped") }
            }
        }
    }

    fun stop() { job?.cancel(); job = null }

    /** Car profile switched: its last regen; the field choices are read from prefs when used. */
    fun reloadProfile() {
        stop()
        _st.update { it.copy(lastRegenEnd = prefs.getLong("lastEnd", 0), lastRegenOdo = prefs.getFloat("lastOdo", -1f).toDouble(),
            lastRegenMin = prefs.getInt("lastMin", 0)) }
    }

    /** 01 pid -> its data bytes (after 41 pid), null = no / bad answer. */
    private suspend fun one(e: io.obddash.tablet.elm.Elm327, pid: Int): IntArray? {
        val r = try { e.request(0x7DF, 0, "01%02X".format(pid), 1500) } catch (ex: IOException) {
            if (e.closed) throw ex
            currentCoroutineContext().ensureActive()
            delay(20); return null
        }
        for (p in CanText.messages(r.lines, e.protocol).values)
            if (p.size >= 3 && p[0] == 0x41 && p[1] == pid) return p.copyOfRange(2, p.size)
        return null
    }

    private suspend fun readMaker(): Map<Role, MakerValue> {
        val roles = Role.entries.mapNotNull { r -> fieldFor(r)?.let { r to it } }
        if (roles.isEmpty()) return emptyMap()
        val out = HashMap<Role, MakerValue>()
        // one request per block, however many roles use it
        for ((blk, list) in roles.groupBy { it.second.ecu to it.second.request }) {
            val (data, err) = diag.readBlock(blk.first, blk.second)
            for ((role, f) in list) {
                val v = data?.let { f.value(it) }
                out[role] = MakerValue(f, v, if (v != null) "${fmt(v)} ${f.unit}".trim() else "--", err ?: if (data != null && v == null) "not in the answer" else null)
            }
        }
        return out
    }

    private fun regenWatch(r: DpfReading, maker: Map<Role, MakerValue>, t: Long) {
        val on = r.regen ?: maker[Role.REGEN_STATUS]?.value?.let { it != 0.0 } ?: return
        val s = _st.value
        if (on && s.regenSince == 0L) {
            _st.update { it.copy(regenSince = t) }
            link.say("DPF: regeneration started" + (r.regenActive?.let { if (it) " (active)" else " (passive)" } ?: "") +
                (r.tIn?.let { ", inlet ${it.toInt()} °C" } ?: "") + (r.trigger?.let { ", trigger ${it.toInt()} %" } ?: ""))
        } else if (!on && s.regenSince != 0L) {
            val min = ((t - s.regenSince) / 60_000).toInt()
            val odo = r.odometer ?: -1.0
            prefs.edit().putLong("lastEnd", t).putFloat("lastOdo", odo.toFloat()).putInt("lastMin", min).apply()
            _st.update { it.copy(regenSince = 0, lastRegenEnd = t, lastRegenOdo = odo, lastRegenMin = min) }
            link.say("DPF: regeneration ended after ${(t - s.regenSince) / 1000} s" + (r.dpCalc?.let { ", Δp ${"%.1f".format(java.util.Locale.ROOT, it)} kPa" } ?: ""))
        }
    }
}
