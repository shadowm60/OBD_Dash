package io.obddash.tablet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import io.obddash.tablet.Link
import io.obddash.tablet.logs.Logger
import kotlinx.coroutines.launch
import io.obddash.tablet.LinkState
import io.obddash.tablet.obd.Obd
import io.obddash.tablet.obd.PidView
import io.obddash.tablet.obd.Pids
import io.obddash.tablet.obd.Sample
import kotlinx.coroutines.delay

private const val STALE_MS = 10_000L      // as the dash: "--" when older than 10 s

@Composable
fun ObdPage(link: Link, obd: Obd, logger: Logger) {
    val ctx = LocalContext.current
    val uiScope = rememberCoroutineScope()
    val recorded by obd.recorded.collectAsState()
    var exported by remember { mutableStateOf("") }
    var lastExport by rememberSaveable { mutableStateOf("") }
    val linkState by link.state.collectAsState()
    val running by obd.running.collectAsState()
    val st by obd.status.collectAsState()
    val values by obd.values.collectAsState()
    val selected by obd.selected.collectAsState()
    val views by obd.views.collectAsState()
    var choosing by rememberSaveable { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(500); now = System.currentTimeMillis() } }
    LaunchedEffect(linkState is LinkState.Ready) { if (linkState is LinkState.Ready) obd.prefetch() }   // supported PIDs before Start
    fun fresh(pid: Int): Sample? = values[pid]?.takeIf { now - it.timeMs < STALE_MS }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().panel().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (running) DashButton("Stop", C.Danger) { obd.stop() }
            else DashButton("Start", C.Ok, enabled = linkState is LinkState.Ready) { obd.start() }
            DashButton(if (choosing) "Live view" else "Select parameters", C.Accent) { choosing = !choosing; if (choosing) obd.prefetch() }
            // everything recorded (all sessions since the last Clear) -> obd_<date>.csv, then the share sheet
            DashButton("Export", C.Accent, enabled = recorded > 0) {
                uiScope.launch {
                    val name = try { logger.exportObd() } catch (e: Exception) { exported = ""; null }
                    if (name != null) { exported = name; lastExport = name }
                }
            }
            if (lastExport.isNotEmpty()) DashButton("Share", C.Btn) { shareLogs(ctx, logger, listOf(lastExport)) }
            DashButton("Clear", C.Danger, enabled = !running && recorded > 0) { obd.clearRecording(); exported = ""; lastExport = "" }
            val info = buildString {
                append(st.phase)
                if (st.supported.isNotEmpty()) append("  ·  ${st.supported.size} PIDs supported")
                if (running && st.msPerRequest > 0)
                    append("  ·  ${st.valuesPerSec} values/s  ·  ${st.msPerRequest} ms/request  ·  ${st.pidsPerRequest} PIDs/request")
                if (st.note.isNotEmpty()) append("  ·  ${st.note}")
                if (recorded > 0) append("  ·  $recorded values recorded" +
                    obd.recording.sessionCount.let { n -> if (n > 1) " ($n sessions)" else "" })
                if (exported.isNotEmpty()) append("  ·  saved $exported in the logs folder (Logs page)")
                if (linkState !is LinkState.Ready && !running) append("  ·  connect the adapter first (Adapter page)")
            }
            Text(info, color = C.Grey, fontSize = 15.sp, maxLines = 2)
        }
        Spacer(Modifier.height(8.dp))
        if (choosing) Selection(selected, st.supported, views, { obd.toggle(it) }, { pid, v -> obd.setView(pid, v) })
        else Live(selected, views, ::fresh, obd, now)
    }
}

@Composable
private fun Live(selected: Set<Int>, views: Map<Int, PidView>, fresh: (Int) -> Sample?, obd: Obd, now: Long) {
    val shown = Pids.all.filter { it.pid in selected }
    val dials = shown.filter { views[it.pid] == PidView.DIAL }
    val graphs = shown.filter { views[it.pid] == PidView.GRAPH }
    val tiles = shown.filter { views[it.pid] == PidView.TILE }
    if (shown.isEmpty()) {
        Box(Modifier.fillMaxSize().panel(), contentAlignment = Alignment.Center) {
            Text("Nothing selected: Select parameters", color = C.Grey, fontSize = 20.sp)
        }
        return
    }
    @Composable
    fun DialRow(row: List<io.obddash.tablet.obd.Pid>, modifier: Modifier) {
        Row(modifier.fillMaxWidth().panel(), verticalAlignment = Alignment.CenterVertically) {
            for (g in row) {
                val (step, div) = dialScale(g)
                Gauge(g, fresh(g.pid), Modifier.weight(1f), redFrom = if (g.pid == 0x0C) 6500f else null, major = step, labelDiv = div)
            }
        }
    }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (dials.isNotEmpty() || graphs.isNotEmpty()) {
            val rows = dials.chunked(3)
            if (rows.size <= 1 && graphs.size <= 2) {                  // fits: share the height, no scrolling
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (r in rows) DialRow(r, Modifier.weight(if (graphs.isEmpty()) 1f else 1.4f))
                    for (g in graphs) Graph(g, obd.history(g.pid), obd.axisNow(now), Modifier.fillMaxWidth().weight(1f), separators = obd.separators())
                }
            } else if (graphs.isEmpty()) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (r in rows) DialRow(r, Modifier.weight(1f))
                }
            } else {
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (r in rows) DialRow(r, Modifier.height(if (rows.size == 1 && graphs.size <= 2) 330.dp else 260.dp))
                    for (g in graphs) Graph(g, obd.history(g.pid), obd.axisNow(now), separators = obd.separators(), modifier = Modifier.fillMaxWidth()
                        .height(if (dials.isEmpty() && graphs.size <= 3) (600 / graphs.size).dp else 190.dp))
                }
            }
        }
        if (tiles.isNotEmpty()) LazyVerticalGrid(GridCells.Adaptive(200.dp),
            if (dials.isEmpty() && graphs.isEmpty()) Modifier.fillMaxSize() else Modifier.width(420.dp).fillMaxHeight(),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(tiles, key = { it.pid }) { p ->
                val s = fresh(p.pid)
                Column(Modifier.fillMaxWidth().height(130.dp).panel().padding(12.dp)) {
                    Text(p.name, color = C.Grey, fontSize = 16.sp, maxLines = 1)
                    Spacer(Modifier.weight(1f))
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(if (s != null) p.format(s.value) else "--", color = C.Text, fontSize = 40.sp,
                            fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(6.dp))
                        Text(p.unit, color = C.Grey, fontSize = 18.sp, modifier = Modifier.padding(bottom = 6.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun Selection(selected: Set<Int>, supported: Set<Int>, views: Map<Int, PidView>, toggle: (Int) -> Unit,
                      setView: (Int, PidView) -> Unit) {
    Column(Modifier.fillMaxSize().panel().padding(10.dp)) {
        Text((if (supported.isEmpty()) "Supported by the car: unknown until Start." else "Grey = not supported by this car (not polled).") +
            "  Tile / Dial / Graph = how a selected value is shown (graph: last 60 s).", color = C.Grey, fontSize = 15.sp)
        Spacer(Modifier.height(6.dp))
        LazyVerticalGrid(GridCells.Adaptive(520.dp), Modifier.fillMaxSize()) {
            items(Pids.all, key = { it.pid }) { p ->
                val sup = supported.isEmpty() || p.pid in supported
                val on = p.pid in selected
                Row(Modifier.fillMaxWidth().padding(2.dp).clip(RoundedCornerShape(6.dp))
                    .background(if (on) C.Btn else C.Panel).clickable { toggle(p.pid) }
                    .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(on, { toggle(p.pid) },
                        colors = CheckboxDefaults.colors(checkedColor = C.Accent, uncheckedColor = C.Grey))
                    Column(Modifier.weight(1f)) {
                        Text("${p.hex}  ${p.name}", color = if (sup) C.Text else C.Grey, fontSize = 16.sp, maxLines = 1)
                        Text("${p.unit}  ${p.rate.name.lowercase()}".trim(), color = C.Grey, fontSize = 12.sp)
                    }
                    if (on) for (v in PidView.entries) {
                        val cur = views[p.pid] == v
                        Text(v.title, color = if (cur) androidx.compose.ui.graphics.Color.White else C.Grey, fontSize = 14.sp,
                            fontWeight = if (cur) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.padding(start = 4.dp).clip(RoundedCornerShape(5.dp))
                                .background(if (cur) C.Accent else C.Panel).clickable { setView(p.pid, v) }
                                .padding(horizontal = 10.dp, vertical = 6.dp))
                    }
                }
            }
        }
    }
}
