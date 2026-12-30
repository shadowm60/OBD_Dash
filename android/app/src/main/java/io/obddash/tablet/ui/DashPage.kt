package io.obddash.tablet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState
import io.obddash.tablet.dash.Dash
import io.obddash.tablet.dash.DashState
import io.obddash.tablet.dash.Limits
import io.obddash.tablet.dash.Tile
import io.obddash.tablet.obd.Obd

private const val DASH_STALE_MS = 3000L        // as the dash: "--" after 3 s without data
private val Amber = Color(0xFF7A5A00)
private val Red = Color(0xFFA01C1C)
private val RedDim = Color(0xFF4A1010)

@Composable
fun DashPage(link: Link, dash: Dash, obd: Obd, importDbc: () -> Unit) {
    val st by dash.state.collectAsState()
    val linkState by link.state.collectAsState()
    var signals by rememberSaveable { mutableStateOf(false) }
    var edit by remember { mutableIntStateOf(-1) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().panel().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            DbcPicker(st, dash)
            DashButton("Import DBC", C.Btn) { importDbc() }
            BaseField(st, dash)
            if (st.running) DashButton("Stop", C.Danger) { dash.stop() }
            else DashButton("Start", C.Ok, enabled = linkState is LinkState.Ready && dash.dbc != null) { obd.stop(); dash.start() }
            DashButton(if (signals) "Tiles" else "All signals", C.Accent) { signals = !signals }
            Text(buildString {
                append(st.error.ifEmpty { st.status })
                if (st.info.isNotEmpty()) append("  ·  ${st.info}")
                if (linkState !is LinkState.Ready) append("  ·  connect the adapter first (Adapter page)")
            }, color = if (st.error.isNotEmpty()) C.Danger else C.Grey, fontSize = 14.sp, maxLines = 2)
        }
        Spacer(Modifier.height(8.dp))
        if (signals) SignalTable(dash, st) else Tiles(dash, st) { edit = it }
    }
    if (edit >= 0) TileDialog(dash, st, edit) { edit = -1 }
}

@Composable
private fun DbcPicker(st: DashState, dash: Dash) {
    var open by remember { mutableStateOf(false) }
    Box {
        DashButton(if (st.file.isEmpty()) "DBC: none  ▾" else "DBC: ${st.file.removeSuffix(".dbc")}  ▾", C.Btn) { dash.refresh(); open = true }
        DropdownMenu(open, { open = false }) {
            if (st.files.isEmpty()) DropdownMenuItem({ Text("no DBC yet: Import DBC") }, { open = false })
            for (f in st.files) DropdownMenuItem({ Text(f) }, { open = false; dash.select(f) })
        }
    }
}

@Composable
private fun BaseField(st: DashState, dash: Dash) {
    var text by remember(st.file, st.base) { mutableStateOf(if (st.base == 0) "" else "0x%X".format(st.base)) }
    val v = text.trim().let { if (it.isEmpty()) 0 else if (it.startsWith("0x", true)) it.drop(2).toIntOrNull(16) else it.toIntOrNull() }
    OutlinedTextField(text, { text = it }, Modifier.width(150.dp), singleLine = true,
        label = { Text("Base ID") }, isError = v == null || v > 0x7FF,
        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = C.Text, unfocusedTextColor = C.Text,
            focusedLabelColor = C.Accent, unfocusedLabelColor = C.Grey))
    if (v != null && v <= 0x7FF && v != st.base) DashButton("Apply", C.Accent) { dash.setBase(v) }
}

@Composable
private fun Tiles(dash: Dash, st: DashState, onEdit: (Int) -> Unit) {
    val d = dash.dbc
    val levels = remember(st.file) { IntArray(st.tiles.size) }   // level shown per tile (hysteresis), not UI state
    val blinkOff = (st.tick / 400) % 2 == 1L
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in 0 until 3) Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (col in 0 until 3) {
                val i = row * 3 + col
                val t = st.tiles[i]
                val s = t.signal?.let { d?.find(it) }
                val fresh = s != null && s.timeMs > 0 && System.currentTimeMillis() - s.timeMs < DASH_STALE_MS
                if (fresh) {
                    val range = s!!.max - s.min
                    levels[i] = t.limits.level(s.value, levels[i], if (range > 0) range * 0.01 else 0.0)
                } else levels[i] = 0
                val bg = when (levels[i]) { 2 -> if (blinkOff) RedDim else Red; 1 -> Amber; else -> C.Panel }
                Column(Modifier.weight(1f).fillMaxSize().clip(RoundedCornerShape(8.dp)).background(bg)
                    .clickable { onEdit(i) }.padding(14.dp)) {
                    Text(t.signal ?: "(tap to choose a signal)", color = C.Grey, fontSize = 18.sp, maxLines = 1)
                    Spacer(Modifier.weight(1f))
                    Text(if (fresh) "%.${s!!.decimals}f".format(s.value) else if (s != null) "--" else "",
                        color = C.Text, fontSize = 56.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.CenterHorizontally))
                    Spacer(Modifier.weight(1f))
                    Row {
                        Text(s?.unit ?: "", color = C.Grey, fontSize = 18.sp, modifier = Modifier.weight(1f))
                        Text(t.limits.text(), color = C.Grey, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun SignalTable(dash: Dash, st: DashState) {
    val d = dash.dbc ?: return
    @Suppress("UNUSED_VARIABLE") val tick = st.tick           // recompose while running
    val now = System.currentTimeMillis()
    Column(Modifier.fillMaxSize().panel().padding(10.dp)) {
        Text("%d signals  ·  ID offset %+d  ·  bus IDs %03X..%03X".format(d.signals.size, d.idOffset,
            d.baseId + d.idOffset, d.lastId + d.idOffset), color = C.Grey, fontSize = 14.sp)
        LazyColumn {
            items(d.signals) { s ->
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Text(d.messages[s.msg].name, color = C.Grey, fontSize = 14.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(220.dp), maxLines = 1)
                    Text(s.name, color = C.Text, fontSize = 15.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f), maxLines = 1)
                    Text(if (s.timeMs > 0) "%.${s.decimals}f".format(s.value) else "--", color = C.Text, fontSize = 15.sp,
                        fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, modifier = Modifier.width(140.dp))
                    Text(s.unit, color = C.Grey, fontSize = 14.sp, modifier = Modifier.width(80.dp))
                    Text(if (s.timeMs > 0) "%.1f s".format((now - s.timeMs) / 1000.0) else "never", color = C.Grey, fontSize = 14.sp,
                        modifier = Modifier.width(80.dp))
                }
            }
        }
    }
}

@Composable
private fun TileDialog(dash: Dash, st: DashState, i: Int, close: () -> Unit) {
    val t = st.tiles[i]
    var sig by remember { mutableStateOf(t.signal) }
    var filter by remember { mutableStateOf("") }
    val lim = remember { mutableStateListOf(*listOf(t.limits.wlo, t.limits.whi, t.limits.alo, t.limits.ahi)
        .map { it?.let { v -> io.obddash.tablet.diag.fmt(v) } ?: "" }.toTypedArray()) }
    val labels = listOf("warning below", "warning above", "alarm below", "alarm above")
    val parsed = lim.map { it.trim().replace(',', '.').let { s -> if (s.isEmpty()) null else s.toDoubleOrNull() } }
    val ok = lim.indices.all { lim[it].isBlank() || parsed[it] != null }
    val fieldColors = OutlinedTextFieldDefaults.colors(focusedTextColor = C.Text, unfocusedTextColor = C.Text,
        focusedLabelColor = C.Accent, unfocusedLabelColor = C.Grey)
    AlertDialog(
        onDismissRequest = close,
        modifier = Modifier.width(760.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text("Tile ${i + 1}") },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.width(420.dp)) {
                    OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Find signal") }, colors = fieldColors)
                    LazyColumn(Modifier.height(380.dp)) {
                        items(dash.dbc?.signals?.filter { filter.isBlank() || it.name.contains(filter, true) } ?: emptyList()) { s ->
                            Text("${s.name}  ${s.unit}", color = if (s.name == sig) Color.White else C.Text, fontSize = 16.sp,
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp))
                                    .background(if (s.name == sig) C.Accent else Color.Transparent)
                                    .clickable { sig = s.name }.padding(8.dp))
                        }
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(sig ?: "(no signal)", color = C.Text, fontWeight = FontWeight.Bold)
                    for (k in 0 until 4) OutlinedTextField(lim[k], { lim[k] = it }, singleLine = true,
                        label = { Text(labels[k]) }, isError = lim[k].isNotBlank() && parsed[k] == null, colors = fieldColors)
                    Text("Amber = warning, red blinking = alarm.", color = C.Grey, fontSize = 13.sp)
                }
            }
        },
        confirmButton = { TextButton({ dash.setTile(i, Tile(sig, Limits(parsed[0], parsed[1], parsed[2], parsed[3]))); close() },
            enabled = ok) { Text("Save") } },
        dismissButton = { Row {
            TextButton({ dash.setTile(i, Tile(null)); close() }) { Text("Empty tile", color = C.Danger) }
            TextButton(close) { Text("Cancel") } } },
        containerColor = C.Panel, titleContentColor = C.Text, textContentColor = C.Text,
    )
}
