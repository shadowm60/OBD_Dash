package io.obddash.tablet.dash

import android.content.Context
import android.net.Uri
import io.obddash.tablet.Link
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

const val DASH_TILES = 9

/** Warning / alarm limits of a tile (null = not set), as on the dash: wlo whi alo ahi. */
data class Limits(val wlo: Double? = null, val whi: Double? = null, val alo: Double? = null, val ahi: Double? = null) {
    /** 0 normal, 1 warning, 2 alarm; leaving the shown level [cur] needs [h] (hysteresis). */
    fun level(x: Double, cur: Int, h: Double): Int {
        val ha = if (cur >= 2) h else 0.0; val hw = if (cur >= 1) h else 0.0
        if ((ahi != null && x >= ahi - ha) || (alo != null && x <= alo + ha)) return 2
        if ((whi != null && x >= whi - hw) || (wlo != null && x <= wlo + hw)) return 1
        return 0
    }

    fun text() = listOf("wlo" to wlo, "whi" to whi, "alo" to alo, "ahi" to ahi)
        .filter { it.second != null }.joinToString(" ") { "${it.first}=${io.obddash.tablet.diag.fmt(it.second!!)}" }

    companion object {
        fun parse(s: String): Limits {
            val m = s.split(' ').mapNotNull { kv -> kv.split('=').takeIf { it.size == 2 }?.let { it[0] to it[1].toDoubleOrNull() } }.toMap()
            return Limits(m["wlo"], m["whi"], m["alo"], m["ahi"])
        }
    }
}

data class Tile(val signal: String? = null, val limits: Limits = Limits())

data class DashState(
    val files: List<String> = emptyList(),
    val file: String = "",
    val info: String = "",
    val error: String = "",
    val base: Int = 0,                     // bus ID of the DBC's lowest 11-bit ID, 0 = as in the file
    val tiles: List<Tile> = List(DASH_TILES) { Tile() },
    val running: Boolean = false,
    val status: String = "stopped",
    val tick: Long = 0,                    // changes 5x per second while running, for the UI
)

/**
 * Dash page over the adapter (the dash's dash_svc + view_dash): a DBC file, the adapter's
 * monitor mode for the DBC's ID range, 9 tiles with warning / alarm limits. The layout is
 * stored per DBC in the same line format as the dash's /sdcard/db/dash/<dbc>.txt.
 */
class Dash(private val context: Context, private val link: Link) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences("dash", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "dbc").apply { mkdirs() }
    private val _st = MutableStateFlow(DashState())
    val state: StateFlow<DashState> = _st.asStateFlow()
    var dbc: Dbc? = null
        private set
    private var job: Job? = null

    fun refresh() {
        val bundled = context.assets.list("db/dbc")?.filter { it.endsWith(".dbc", true) } ?: emptyList()
        val user = dir.listFiles()?.filter { it.name.endsWith(".dbc", true) }?.map { it.name } ?: emptyList()
        _st.update { it.copy(files = (bundled + user).distinct().sorted()) }
    }

    private fun read(name: String): String {
        val f = File(dir, name)
        return if (f.exists()) f.readText(Charsets.ISO_8859_1)
        else context.assets.open("db/dbc/$name").bufferedReader(Charsets.ISO_8859_1).readText()
    }

    fun select(name: String) {
        stop()
        try {
            val d = Dbc.parse(read(name))
            if (d.signals.isEmpty()) throw IllegalArgumentException("no signals in $name")
            dbc = d
            val base = prefs.getInt("base:$name", 0)
            applyBase(d, base)
            prefs.edit().putString("file", name).apply()
            _st.update { it.copy(file = name, error = "", base = base, tiles = layout(name, d),
                info = "${d.messages.size} messages, ${d.signals.size} signals" + if (d.skipped > 0) ", ${d.skipped} skipped" else "") }
        } catch (e: Exception) {
            dbc = null
            _st.update { it.copy(file = name, error = e.message ?: "error", info = "") }
        }
    }

    fun import(uri: Uri) {
        val name = (uri.lastPathSegment ?: "import.dbc").substringAfterLast('/').substringAfterLast(':')
            .let { if (it.endsWith(".dbc", true)) it else "$it.dbc" }
        try {
            val bytes = context.contentResolver.openInputStream(uri)!!.readBytes()
            if (Dbc.parse(String(bytes, Charsets.ISO_8859_1)).signals.isEmpty()) throw IllegalArgumentException("no signals found")
            File(dir, name).writeBytes(bytes)
            refresh(); select(name)
            link.say("Dash: imported $name")
        } catch (e: Exception) {
            _st.update { it.copy(error = "import failed: ${e.message}") }
        }
    }

    private fun applyBase(d: Dbc, base: Int) { d.idOffset = if (base > 0 && d.baseId >= 0) base - d.baseId else 0 }

    /** Bus ID of the lowest DBC ID (rusEFI: its base ID setting); 0 = IDs as in the file. */
    fun setBase(base: Int) {
        val d = dbc ?: return
        applyBase(d, base)
        prefs.edit().putInt("base:${_st.value.file}", base).apply()
        _st.update { it.copy(base = base) }
        if (_st.value.running) { stop(); start() }
    }

    // ------------------------------------------------------------------ layout

    private val defaults = listOf(listOf("RPM"), listOf("CLT", "COOLANT"), listOf("TPS", "THROTTLE"), listOf("MAP"),
        listOf("LAMBDA", "AFR"), listOf("IAT", "INTAKE"), listOf("VBATT", "BATT", "VOLT"), listOf("SPEED", "VSS"), listOf("OIL"))

    /** "<tile> = <signal> | wlo=.. whi=.. alo=.. ahi=.." per line (the dash's layout file format). */
    private fun layout(name: String, d: Dbc): List<Tile> {
        val txt = prefs.getString("layout:$name", null)
        if (txt != null) {
            val t = MutableList(DASH_TILES) { Tile() }
            for (l in txt.lines()) {
                val n = l.substringBefore('=').trim().toIntOrNull() ?: continue
                if (n !in 1..DASH_TILES) continue
                val rest = l.substringAfter('=')
                t[n - 1] = Tile(rest.substringBefore('|').trim().ifEmpty { null }, Limits.parse(rest.substringAfter('|', "").trim()))
            }
            return t
        }
        val used = HashSet<String>()
        val t = defaults.map { words ->
            d.signals.firstOrNull { s -> s.name !in used && words.any { s.name.contains(it, true) } }?.name?.also { used += it }
        }.toMutableList()
        for (i in t.indices) if (t[i] == null) t[i] = d.signals.firstOrNull { it.name !in used }?.name?.also { used += it }
        return t.map { Tile(it) }
    }

    fun setTile(i: Int, tile: Tile) {
        val tiles = _st.value.tiles.toMutableList().also { it[i] = tile }
        prefs.edit().putString("layout:${_st.value.file}", tiles.withIndex().joinToString("\n") { (n, t) ->
            "${n + 1} = ${t.signal ?: ""}" + t.limits.text().let { if (it.isEmpty()) "" else " | $it" } }).apply()
        _st.update { it.copy(tiles = tiles) }
    }

    // ------------------------------------------------------------------ monitor

    /** Smallest aligned ID block containing the DBC's bus IDs (the dash's dash_svc_id_filter). */
    fun idFilter(): Pair<Int, Int>? {
        val d = dbc ?: return null
        if (d.baseId < 0) return null
        val lo = d.baseId + d.idOffset; val hi = d.lastId + d.idOffset
        if (lo < 0 || hi > 0x7FF) return null
        var bits = 0
        while (bits < 11 && (lo shr bits) != (hi shr bits)) bits++
        val mask = 0x7FF and ((1 shl bits) - 1).inv()
        return (lo and mask) to mask
    }

    fun start() {
        if (job?.isActive == true) return
        val e = link.elm ?: return _st.update { it.copy(status = "connect the adapter first (Adapter page)") }
        val d = dbc ?: return _st.update { it.copy(status = "choose or import a DBC file") }
        val (filter, mask) = idFilter() ?: return _st.update { it.copy(status = "the DBC has no 11-bit IDs (adapter monitor: 11-bit only)") }
        var frames = 0L; var restarts = 0; var other = ""
        var said = 0
        _st.update { it.copy(running = true, status = "starting") }
        link.say("Dash: monitor ${_st.value.file} IDs %03X / mask %03X (offset ${d.idOffset})".format(filter, mask))
        job = scope.launch {
            val ticker = launch {
                var last = 0L; var t0 = System.currentTimeMillis()
                while (true) {
                    delay(200)
                    val now = System.currentTimeMillis()
                    if (now - t0 >= 2000) {
                        val fps = (frames - last) * 1000 / (now - t0); last = frames; t0 = now
                        if (now / 1000 % 10 < 2) link.say("Dash: $fps frames/s, $restarts restarts so far")
                        _st.update { it.copy(status = "monitoring %03X / %03X: $fps frames/s, $restarts restarts".format(filter, mask) +
                            if (other.isNotEmpty()) "  ·  adapter: $other" else "") }
                    }
                    _st.update { it.copy(tick = now) }
                }
            }
            try {
                e.monitor(filter, mask, { id, data -> frames++; d.decode(id, false, data, System.currentTimeMillis()) },
                    { ev -> if (ev == "restart") restarts++ else other = ev
                        if (said++ < 10) link.say("Dash: adapter ${if (ev == "restart") "stopped by itself (BUFFER FULL?), restarted" else "says: $ev"}") })
            } catch (_: CancellationException) {
            } catch (ex: Exception) {
                _st.update { it.copy(status = "monitor: ${ex.message}") }
            } finally {
                ticker.cancel()
                link.say("Dash: monitor stopped ($frames frames, $restarts restarts)")
                _st.update { it.copy(running = false, status = if (it.status.startsWith("monitor:")) it.status else "stopped") }
            }
        }
    }

    fun stop() { job?.cancel(); job = null }

    /** Car profile switched: its DBC (with base ID and tile layout), or none. */
    fun reloadProfile() {
        stop()
        val f = prefs.getString("file", null)
        if (f != null && f in _st.value.files) select(f)
        else { dbc = null; _st.update { it.copy(file = "", info = "", error = "", base = 0, tiles = List(DASH_TILES) { Tile() }) } }
    }

    // last: needs every property above (defaults) initialised
    init { refresh(); prefs.getString("file", null)?.let { select(it) } }
}
