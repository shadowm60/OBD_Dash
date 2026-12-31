package io.obddash.tablet.logs

import android.content.Context
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState
import io.obddash.tablet.obd.Obd
import io.obddash.tablet.obd.Pids
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogFile(val name: String, val size: Long, val modified: Long, val open: Boolean)

data class LogState(
    val logParams: Boolean = false,
    val logCan: Boolean = false,
    val logEvents: Boolean = true,
    val parFile: String = "",
    val parRows: Int = 0,
    val canFile: String = "",
    val canFrames: Long = 0,
    val evtFile: String = "",
    val files: List<LogFile> = emptyList(),
    val message: String = "",
)

/**
 * Log files like the dash's datalog, in the app's folder on the tablet storage
 * (Android/data/io.obddash.tablet/files/logs, also reachable over USB):
 * par_<date>.csv  OBD values every 200 ms while OBD runs (new file per start / selection change),
 *                 with "GPS in logs" on also lat / lon / alt / GPS speed / heading / accuracy columns,
 * can_<date>.log  candump format, every frame the adapter sent / reported (requests, answers, monitor),
 * evt_<date>.txt  what the app did: connect / lose the adapter (with the BLE reason), OBD phases,
 *                 timeouts, NO DATA, adapter errors, 10 s statistics, Diag / Dash jobs (own switch, on by default),
 * dtc_*.txt       reports saved from the DTC and Diag pages.
 * Times: Unix seconds (the tablet's clock), as the dash once its clock is set.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Logger(context: Context, private val link: Link, private val obd: Obd, private val gps: Gps) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val io = Dispatchers.IO.limitedParallelism(1)          // one writer thread, keeps order
    private val prefs = context.getSharedPreferences("logs", Context.MODE_PRIVATE)
    val dir: File = File(context.getExternalFilesDir(null) ?: context.filesDir, "logs").apply { mkdirs() }
    private val _st = MutableStateFlow(LogState(logParams = prefs.getBoolean("par", false), logCan = prefs.getBoolean("can", false),
        logEvents = prefs.getBoolean("evt", true)))
    private val appVersion = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName } catch (_: Exception) { "?" }
    val state: StateFlow<LogState> = _st.asStateFlow()

    /** "_<car profile>" for the file names (set by the app). */
    var tag: () -> String = { "" }

    private var par: BufferedWriter? = null
    private var parCols: List<Int> = emptyList()
    private var parGps = false
    private var parJob: Job? = null
    private var can: BufferedWriter? = null
    private var evt: BufferedWriter? = null

    /** Write on the writer thread; a file closed meanwhile is ignored. */
    private fun put(w: BufferedWriter, text: String) {
        scope.launch(io) { try { w.write(text) } catch (_: java.io.IOException) {} }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
    private fun unix(t: Long) = "%d.%06d".format(t / 1000, (t % 1000) * 1000)

    init {
        link.onSay = { line -> evt?.let { w -> val t = System.currentTimeMillis(); put(w, "(${unix(t)}) $line\n") } }
        link.frameTap = { sent, id, d ->
            can?.let { w ->
                val t = System.currentTimeMillis()
                val line = "(${unix(t)}) can0 %03X#%s\n".format(id, d.joinToString("") { "%02X".format(it) })
                put(w, line)
                _st.update { it.copy(canFrames = it.canFrames + 1) }
            }
            Unit
        }
        if (_st.value.logEvents) openEvt()
        if (_st.value.logCan) openCan()
        // parameter log follows OBD: open on start, close on stop
        scope.launch { obd.running.collect { run -> if (run && _st.value.logParams) openPar() else if (!run) closePar() } }
        // GPS switched on / off while a par_ file is open: new file with / without the GPS columns
        scope.launch { gps.state.collect { g -> if (par != null && g.enabled != parGps) openPar() } }
        // flush every 2 s (the dash syncs every 2 s)
        scope.launch { while (isActive) { delay(2000); val ws = listOfNotNull(par, can, evt); scope.launch(io) { for (w in ws) try { w.flush() } catch (_: java.io.IOException) {} } } }
        refresh()
    }

    fun setLogParams(on: Boolean) {
        prefs.edit().putBoolean("par", on).apply()
        _st.update { it.copy(logParams = on) }
        if (on && obd.running.value) openPar() else if (!on) closePar()
    }

    fun setLogEvents(on: Boolean) {
        prefs.edit().putBoolean("evt", on).apply()
        _st.update { it.copy(logEvents = on) }
        if (on) openEvt() else closeEvt()
    }

    fun setLogCan(on: Boolean) {
        prefs.edit().putBoolean("can", on).apply()
        _st.update { it.copy(logCan = on) }
        if (on) openCan() else closeCan()
    }

    // ------------------------------------------------------------------ par_

    private fun openPar() {
        closePar()
        val cols = Pids.all.filter { it.pid in obd.selected.value && (obd.status.value.supported.isEmpty() || it.pid in obd.status.value.supported) }
        val name = "par_${stamp()}${tag()}.csv"
        val w = File(dir, name).bufferedWriter()
        par = w; parCols = cols.map { it.pid }; parGps = gps.state.value.enabled
        val head = "time_s,local_time" + (if (parGps) Gps.HEADER else "") + cols.joinToString("") { p -> if (p.unit.isNotEmpty()) ",${p.name} [${p.unit}]" else ",${p.name}" } + "\n"
        put(w, head)
        _st.update { it.copy(parFile = name, parRows = 0) }
        link.say("Log: $name")
        val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        parJob = scope.launch {
            var sel = obd.selected.value; var sup = obd.status.value.supported
            while (isActive) {
                delay(200)
                // a new file when the selection (or what the car supports) changes, as on the dash
                if (obd.selected.value != sel || obd.status.value.supported != sup) {
                    sel = obd.selected.value; sup = obd.status.value.supported
                    val now = Pids.all.filter { it.pid in sel && (sup.isEmpty() || it.pid in sup) }.map { it.pid }
                    if (now != parCols) { openPar(); return@launch }
                }
                val t = System.currentTimeMillis()
                val v = obd.values.value
                val row = StringBuilder(unix(t).dropLast(3)).append(',').append(clock.format(Date(t)))
                if (parGps) row.append(Gps.cells(gps.current(t)))
                for (pid in parCols) {
                    row.append(',')
                    val s = v[pid]
                    if (s != null && t - s.timeMs < 10_000) row.append(Pids[pid]!!.format(s.value))
                }
                row.append('\n')
                val text = row.toString()
                put(w, text)
                _st.update { it.copy(parRows = it.parRows + 1) }
            }
        }
        refresh()
    }

    private fun closePar() {
        parJob?.cancel(); parJob = null
        val w = par ?: return
        par = null
        scope.launch(io) { try { w.close() } catch (_: Exception) {} ; scope.launch { refresh() } }
        _st.update { it.copy(parFile = "") }
    }

    // ------------------------------------------------------------------ can_ + evt_

    private fun openCan() {
        closeCan()
        val name = "can_${stamp()}${tag()}.log"
        can = File(dir, name).bufferedWriter()
        _st.update { it.copy(canFile = name, canFrames = 0) }
        link.say("Log: $name (adapter: ${(link.state.value as? LinkState.Ready)?.what ?: "not connected"})")
        refresh()
    }

    private fun closeCan() {
        val c = can ?: return
        can = null
        link.say("Log: ${_st.value.canFile} closed, ${_st.value.canFrames} frames")
        scope.launch(io) { try { c.close() } catch (_: Exception) {}; scope.launch { refresh() } }
        _st.update { it.copy(canFile = "") }
    }

    /** evt_: everything the app reports (status / console / OBD / Diag / Dash lines), from app start. */
    private fun openEvt() {
        closeEvt()
        val name = "evt_${stamp()}${tag()}.txt"
        val e = File(dir, name).bufferedWriter()
        put(e, "# OBD Dash tablet $appVersion event log, time = Unix seconds (same base as can_ logs)\n" +
            "# device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}\n" +
            "# adapter: ${when (val s = link.state.value) { is LinkState.Ready -> "${s.what}, ${s.elm} ${s.detail}"; is LinkState.Failed -> "failed: ${s.why}"; else -> "not connected" }}\n")
        evt = e
        _st.update { it.copy(evtFile = name) }
        refresh()
    }

    private fun closeEvt() {
        val e = evt ?: return
        evt = null
        scope.launch(io) { try { e.close() } catch (_: Exception) {}; scope.launch { refresh() } }
        _st.update { it.copy(evtFile = "") }
    }

    // ------------------------------------------------------------------ reports, files

    /** dtc_<what>_<date>.txt; returns the file name. */
    fun saveReport(what: String, text: String): String = saveText("dtc", what, text)

    /** <prefix>_<what>_<date>.txt (dtc_ reports, seq_ sequence results); returns the file name. */
    fun saveText(prefix: String, what: String, text: String): String {
        val safe = what.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val name = "${prefix}_${safe}_${stamp()}${tag()}.txt"
        File(dir, name).writeText(text)
        link.say("Saved $name")
        refresh()
        _st.update { it.copy(message = "saved $name") }
        return name
    }

    /**
     * Writes everything OBD recorded (obd.recording: all sessions since the last Clear) as obd_<date>.csv:
     * one row per answer time, column "session" = which Start it belongs to (1, 2, ...),
     * a column per PID. Each PID keeps its last value until a new one is read (as log viewers like
     * MegaLogViewer expect), empty only before its first value in a session; a new session starts
     * empty again (no values carried over a Stop). GPS columns likewise hold the last position of
     * the session. Returns the file name.
     */
    suspend fun exportObd(): String? {
        val snap = obd.recording.snapshot()
        if (snap.size == 0) return null
        val cols = Pids.all.filter { it.pid in snap.pids }
        val col = HashMap<Int, Int>().apply { cols.forEachIndexed { i, p -> put(p.pid, i) } }
        val name = "obd_${stamp()}${tag()}.csv"
        val fixes = gps.snapshot()
        val withGps = fixes.isNotEmpty()
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
            File(dir, name).bufferedWriter().use { w ->
                w.write("time_s,local_time,session" + (if (withGps) Gps.HEADER else "") + cols.joinToString("") { p -> if (p.unit.isNotEmpty()) ",${p.name} [${p.unit}]" else ",${p.name}" } + "\n")
                val row = arrayOfNulls<String>(cols.size)
                var i = 0
                var j = -1                                             // latest fix at or before the row
                var session = 0
                var sessStart = 0L
                while (i < snap.size) {
                    val t = snap.time[i]
                    val s = snap.session(t)
                    if (s != session) {                                // new Start: nothing carried over
                        session = s; java.util.Arrays.fill(row, null)
                        sessStart = snap.sessionStarts.getOrNull(s - 1) ?: Long.MIN_VALUE
                    }
                    while (i < snap.size && snap.time[i] == t) {          // one answer = one row
                        val c = col[snap.pid[i].toInt()]!!
                        row[c] = cols[c].format(snap.value[i]); i++
                    }
                    w.write(unix(t).dropLast(3)); w.write(","); w.write(clock.format(Date(t))); w.write(","); w.write(s.toString())
                    if (withGps) {                                     // last position of this session
                        while (j + 1 < fixes.size && fixes[j + 1].timeMs <= t) j++
                        w.write(Gps.cells(if (j >= 0 && fixes[j].timeMs >= sessStart) fixes[j] else null))
                    }
                    for (x in row) { w.write(","); if (x != null) w.write(x) }
                    w.write("\n")
                }
            }
        }
        val from = snap.time.first(); val to = snap.time.last()
        link.say("Exported $name: ${snap.size} values of ${cols.size} PIDs, ${snap.sessionStarts.size} session(s), ${(to - from) / 1000} s" +
            (if (withGps) ", ${fixes.size} GPS positions" else "") +
            if (snap.dropped > 0) ", oldest ${snap.dropped} values dropped (buffer full)" else "")
        refresh()
        _st.update { it.copy(message = "exported $name") }
        return name
    }

    fun refresh() {
        val open = setOf(_st.value.parFile, _st.value.canFile, _st.value.evtFile)
        val l = dir.listFiles()?.filter { it.isFile }?.map { LogFile(it.name, it.length(), it.lastModified(), it.name in open) }
            ?.sortedByDescending { it.modified } ?: emptyList()
        _st.update { it.copy(files = l) }
    }

    fun file(name: String) = File(dir, name)

    /** Deletes files that are not open; returns how many. */
    fun delete(names: Collection<String>): Int {
        val open = setOf(_st.value.parFile, _st.value.canFile, _st.value.evtFile)
        var n = 0
        for (f in names) if (f !in open && File(dir, f).delete()) n++
        refresh()
        _st.update { it.copy(message = "deleted $n file(s)" + if (names.any { it in open }) " (open files kept)" else "") }
        return n
    }

    /** First lines of a file for the viewer. */
    fun preview(name: String, maxLines: Int = 400): String =
        File(dir, name).useLines { s -> s.take(maxLines).joinToString("\n") }
}
