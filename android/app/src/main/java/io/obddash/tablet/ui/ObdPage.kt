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
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState
import io.obddash.tablet.obd.Obd
import io.obddash.tablet.obd.Pids
import io.obddash.tablet.obd.Sample
import kotlinx.coroutines.delay

private const val STALE_MS = 10_000L      // as the dash: "--" when older than 10 s

@Composable
fun ObdPage(link: Link, obd: Obd) {
    val linkState by link.state.collectAsState()
    val running by obd.running.collectAsState()
    val st by obd.status.collectAsState()
    val values by obd.values.collectAsState()
    val selected by obd.selected.collectAsState()
    var choosing by rememberSaveable { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(500); now = System.currentTimeMillis() } }
    fun fresh(pid: Int): Sample? = values[pid]?.takeIf { now - it.timeMs < STALE_MS }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().panel().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (running) DashButton("Stop", C.Danger) { obd.stop() }
            else DashButton("Start", C.Ok, enabled = linkState is LinkState.Ready) { obd.start() }
            DashButton(if (choosing) "Live view" else "Select parameters", C.Accent) { choosing = !choosing }
            val info = buildString {
                append(st.phase)
                if (st.supported.isNotEmpty()) append("  ·  ${st.supported.size} PIDs supported")
                if (running && st.msPerRequest > 0)
                    append("  ·  ${st.valuesPerSec} values/s  ·  ${st.msPerRequest} ms/request  ·  ${st.pidsPerRequest} PIDs/request")
                if (st.note.isNotEmpty()) append("  ·  ${st.note}")
                if (linkState !is LinkState.Ready && !running) append("  ·  connect the adapter first (Adapter page)")
            }
            Text(info, color = C.Grey, fontSize = 15.sp, maxLines = 2)
        }
        Spacer(Modifier.height(8.dp))
        if (choosing) Selection(selected, st.supported) { obd.toggle(it) }
        else Live(selected, ::fresh)
    }
}

@Composable
private fun Live(selected: Set<Int>, fresh: (Int) -> Sample?) {
    val rpm = Pids[0x0C]!!; val speed = Pids[0x0D]!!
    val gauges = listOfNotNull(rpm.takeIf { it.pid in selected }, speed.takeIf { it.pid in selected })
    val tiles = Pids.all.filter { it.pid in selected && it !in gauges }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (gauges.isNotEmpty()) {
            Row(Modifier.weight(1f).fillMaxHeight().panel(), verticalAlignment = Alignment.CenterVertically) {
                for (g in gauges) {
                    if (g === rpm) Gauge(g, fresh(g.pid), Modifier.weight(1f), redFrom = 6500f, major = 1000f, labelDiv = 1000f)
                    else Gauge(g, fresh(g.pid), Modifier.weight(1f), major = 40f)
                }
            }
        }
        if (tiles.isEmpty() && gauges.isEmpty()) {
            Box(Modifier.fillMaxSize().panel(), contentAlignment = Alignment.Center) {
                Text("Nothing selected: Select parameters", color = C.Grey, fontSize = 20.sp)
            }
        } else LazyVerticalGrid(GridCells.Adaptive(200.dp),
            if (gauges.isEmpty()) Modifier.fillMaxSize() else Modifier.width(420.dp).fillMaxHeight(),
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
private fun Selection(selected: Set<Int>, supported: Set<Int>, toggle: (Int) -> Unit) {
    Column(Modifier.fillMaxSize().panel().padding(10.dp)) {
        Text(if (supported.isEmpty()) "Supported by the car: unknown until Start"
             else "Grey = not supported by this car (not polled)", color = C.Grey, fontSize = 15.sp)
        Spacer(Modifier.height(6.dp))
        LazyVerticalGrid(GridCells.Adaptive(300.dp), Modifier.fillMaxSize()) {
            items(Pids.all, key = { it.pid }) { p ->
                val sup = supported.isEmpty() || p.pid in supported
                Row(Modifier.fillMaxWidth().padding(2.dp).clip(RoundedCornerShape(6.dp))
                    .background(if (p.pid in selected) C.Btn else C.Panel).clickable { toggle(p.pid) }
                    .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(p.pid in selected, { toggle(p.pid) },
                        colors = CheckboxDefaults.colors(checkedColor = C.Accent, uncheckedColor = C.Grey))
                    Text("${p.hex}  ${p.name}", color = if (sup) C.Text else C.Grey, fontSize = 16.sp, maxLines = 1)
                    Spacer(Modifier.weight(1f))
                    Text("${p.unit}  ${p.rate.name.lowercase()}", color = C.Grey, fontSize = 13.sp)
                }
            }
        }
    }
}
