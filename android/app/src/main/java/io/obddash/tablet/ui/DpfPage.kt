package io.obddash.tablet.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState
import io.obddash.tablet.diag.Diag
import io.obddash.tablet.dpf.Dpf
import io.obddash.tablet.dpf.DpfState
import io.obddash.tablet.dpf.Role
import io.obddash.tablet.obd.Pid
import io.obddash.tablet.obd.Rate
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun f1(v: Float?) = v?.let { "%.1f".format(Locale.ROOT, it) } ?: "--"
private fun f0(v: Float?) = v?.let { "%.0f".format(Locale.ROOT, it) } ?: "--"

/** Soot load 0..100 % for the picture: database soot load, else the 8B regen trigger. */
private fun sootPct(s: DpfState): Float? =
    s.maker[Role.SOOT_LOAD]?.value?.toFloat() ?: s.reading.trigger

private fun regenOn(s: DpfState): Boolean = s.reading.regen ?: s.maker[Role.REGEN_STATUS]?.value?.let { it != 0.0 } ?: false

@Composable
fun DpfPage(link: Link, dpf: Dpf, diag: Diag) {
    val linkState by link.state.collectAsState()
    val st by dpf.state.collectAsState()
    val dst by diag.state.collectAsState()
    var sources by rememberSaveable { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().panel().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (st.running) DashButton("Stop", C.Danger) { dpf.stop() }
            else DashButton("Start", C.Ok, enabled = linkState is LinkState.Ready) { dpf.start() }
            DashButton(if (sources) "DPF view" else "Manufacturer values", C.Accent) { sources = !sources }
            val info = buildString {
                append(st.status.ifEmpty { "Start reads the standard diesel PIDs (and database fields) about once a second" })
                if (st.running && st.cycleMs > 0) append("  ·  ${st.cycleMs} ms per round")
                val n = Role.entries.count { dpf.fieldFor(it) != null }
                append("  ·  database ${dst.file}: $n of ${Role.entries.size} manufacturer values")
                if (linkState !is LinkState.Ready && !st.running) append("  ·  connect the adapter first (Adapter page)")
            }
            Text(info, color = C.Grey, fontSize = 15.sp, maxLines = 2)
        }
        Spacer(Modifier.height(8.dp))
        if (sources) Sources(dpf, dst.file) else View(st, dpf, now)
    }
}

@Composable
private fun View(st: DpfState, dpf: Dpf, now: Long) {
    val r = st.reading
    val stale = st.updated == 0L || now - st.updated > 10_000
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1.25f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterPicture(st, stale, now, Modifier.fillMaxWidth().weight(1.3f).panel())
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Graph(GDP, dpf.history("dp"), now, Modifier.weight(1f).fillMaxHeight(), windowMs = 600_000)
                Graph(GT, dpf.history("tin"), now, Modifier.weight(1f).fillMaxHeight(), windowMs = 600_000)
                Graph(GSOOT, dpf.history("soot"), now, Modifier.weight(1f).fillMaxHeight(), windowMs = 600_000)
            }
        }
        val m = st.maker
        val tiles = buildList {
            add(Triple("Δ pressure", f1(r.dpCalc), "kPa"))
            add(Triple("Inlet / outlet pressure", "${f1(r.pIn)} / ${f1(r.pOut)}", "kPa"))
            add(Triple("Inlet / outlet temp", "${f0(r.tIn)} / ${f0(r.tOut)}", "°C"))
            if (r.egt.any { it != null }) add(Triple("Exhaust gas temp", r.egt.filterNotNull().joinToString(" / ") { f0(it) }, "°C"))
            add(m[Role.SOOT_MASS]?.let { Triple("Soot mass", it.text, "") } ?: Triple("Soot mass", "--", "g"))
            add(Triple("Soot load" + if (m[Role.SOOT_LOAD] == null) " (regen trigger)" else "",
                m[Role.SOOT_LOAD]?.text ?: f0(r.trigger), if (m[Role.SOOT_LOAD] == null) "%" else ""))
            add(m[Role.TO_REGEN]?.let { Triple("To next regen", it.text, "") }
                ?: Triple("To next regen (estimate)", r.kmToRegen?.toString() ?: "--", "km"))
            add(m[Role.SINCE_REGEN]?.let { Triple("Since last regen", it.text, "") }
                ?: Triple("Since last regen (seen by app)", if (st.lastRegenOdo >= 0 && r.odometer != null && r.odometer >= st.lastRegenOdo) f0((r.odometer - st.lastRegenOdo).toFloat()) else "--", "km"))
            add(Triple("Average between regens", "${r.avgKm?.toString() ?: "--"} km / ${r.avgMin?.toString() ?: "--"} min", ""))
            m[Role.REGEN_COUNT]?.let { add(Triple("Regen count", it.text, "")) }
            m[Role.ASH]?.let { add(Triple("Ash", it.text, "")) }
            add(m[Role.ADBLUE]?.let { Triple("AdBlue level", it.text, "") } ?: Triple("AdBlue level", f0(r.reagentLevel), "%"))
            m[Role.ADBLUE_RANGE]?.let { add(Triple("AdBlue range", it.text, "")) }
            r.reagentUse?.let { add(Triple("AdBlue use", "%.2f".format(Locale.ROOT, it), "l/h")) }
            add(Triple("rpm / speed / coolant", "${f0(r.rpm)} / ${f0(r.speed)} / ${f0(r.coolant)}", ""))
        }
        LazyVerticalGrid(GridCells.Fixed(2), Modifier.width(620.dp).fillMaxHeight(),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(tiles, key = { it.first }) { (name, value, unit) ->
                Column(Modifier.fillMaxWidth().height(84.dp).panel().padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text(name, color = C.Grey, fontSize = 14.sp, maxLines = 1)
                    Spacer(Modifier.weight(1f))
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(if (stale) "--" else value, color = C.Text, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        if (unit.isNotEmpty()) Text(" $unit", color = C.Grey, fontSize = 15.sp, modifier = Modifier.padding(bottom = 4.dp))
                    }
                }
            }
        }
    }
}

private val GDP = Pid(0, 0, Rate.SLOW, "Δp", "kPa", 0f, 20f, 1) { 0f }
private val GT = Pid(0, 0, Rate.SLOW, "Inlet temp", "°C", 0f, 700f, 0) { 0f }
private val GSOOT = Pid(0, 0, Rate.SLOW, "Soot", "", 0f, 100f, 0) { 0f }

/** The filter: pipe in, canister filling up dark with soot, pipe out; glows while regenerating. */
@Composable
private fun FilterPicture(st: DpfState, stale: Boolean, now: Long, modifier: Modifier) {
    val r = st.reading
    val soot = sootPct(st)?.coerceIn(0f, 100f)
    val regen = !stale && regenOn(st)
    val glow by rememberInfiniteTransition(label = "regen").animateFloat(0.35f, 1f,
        infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "glow")
    Box(modifier.padding(12.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val txt = android.graphics.Paint().apply { color = C.Text.toArgb(); textSize = 17.dp.toPx(); isAntiAlias = true }
            val grey = android.graphics.Paint(txt).apply { color = C.Grey.toArgb(); textSize = 14.dp.toPx() }
            val big = android.graphics.Paint(txt).apply { textSize = 26.dp.toPx(); isFakeBoldText = true; textAlign = android.graphics.Paint.Align.CENTER }
            val nc = drawContext.canvas.nativeCanvas
            val w = size.width; val h = size.height
            val cy = h * 0.48f
            val canL = w * 0.27f; val canR = w * 0.73f
            val canH = h * 0.46f
            val pipeH = canH * 0.28f
            // pipes + cones
            val pipe = Color(0xFF55606C)
            drawRect(pipe, Offset(0f, cy - pipeH / 2), Size(canL - 40.dp.toPx(), pipeH))
            drawRect(pipe, Offset(canR + 40.dp.toPx(), cy - pipeH / 2), Size(w - canR - 40.dp.toPx(), pipeH))
            for (left in listOf(true, false)) {
                val p = Path()
                if (left) { p.moveTo(canL - 40.dp.toPx(), cy - pipeH / 2); p.lineTo(canL, cy - canH / 2); p.lineTo(canL, cy + canH / 2); p.lineTo(canL - 40.dp.toPx(), cy + pipeH / 2) }
                else { p.moveTo(canR + 40.dp.toPx(), cy - pipeH / 2); p.lineTo(canR, cy - canH / 2); p.lineTo(canR, cy + canH / 2); p.lineTo(canR + 40.dp.toPx(), cy + pipeH / 2) }
                p.close(); drawPath(p, pipe)
            }
            // flow arrows
            for (x0 in listOf(w * 0.06f, w * 0.86f)) {
                val a = Path(); a.moveTo(x0, cy - 8.dp.toPx()); a.lineTo(x0 + 22.dp.toPx(), cy); a.lineTo(x0, cy + 8.dp.toPx()); a.close()
                drawPath(a, C.Text.copy(alpha = 0.7f))
            }
            // canister: clean = light, full of soot = black
            val load = (soot ?: 0f) / 100f
            val body = lerp(Color(0xFFB8C0C8), Color(0xFF15171A), load)
            val cr = CornerRadius(18.dp.toPx())
            drawRoundRect(body, Offset(canL, cy - canH / 2), Size(canR - canL, canH), cr)
            // honeycomb channels
            val ch = lerp(Color(0xFF8E979F), Color(0xFF2A2E33), load)
            var x = canL + 14.dp.toPx()
            while (x < canR - 10.dp.toPx()) { drawLine(ch, Offset(x, cy - canH / 2 + 10.dp.toPx()), Offset(x, cy + canH / 2 - 10.dp.toPx()), 2.dp.toPx()); x += 12.dp.toPx() }
            val edge = when {
                regen -> Color(0xFFFF7A1A).copy(alpha = glow)
                soot == null -> C.Border
                soot >= 90 -> C.Danger
                soot >= 70 -> C.Warn
                else -> C.Ok
            }
            drawRoundRect(edge, Offset(canL, cy - canH / 2), Size(canR - canL, canH), cr, style = Stroke(if (regen) 7.dp.toPx() else 4.dp.toPx()))
            if (regen) drawRoundRect(Color(0xFFFF7A1A).copy(alpha = 0.18f * glow), Offset(canL, cy - canH / 2), Size(canR - canL, canH), cr)
            // centre text
            val label = when {
                stale -> "no data"
                regen -> "REGENERATING" + (r.regenActive?.let { if (it) " (active)" else " (passive)" } ?: "")
                soot != null -> "soot ${soot.toInt()} %"
                else -> "soot: no value"
            }
            val lp = android.graphics.Paint(big).apply { color = (if (load > 0.55f || regen) C.Text else Color(0xFF15171A)).toArgb() }
            nc.drawText(label, (canL + canR) / 2, cy + big.textSize / 3, lp)
            if (regen && st.regenSince > 0) nc.drawText("for ${(now - st.regenSince) / 1000 / 60} min ${(now - st.regenSince) / 1000 % 60} s",
                (canL + canR) / 2, cy + big.textSize * 1.4f, android.graphics.Paint(grey).apply { color = C.Text.toArgb(); textAlign = android.graphics.Paint.Align.CENTER })
            // Δp above the canister
            nc.drawText("Δp ${if (stale) "--" else f1(r.dpCalc)} kPa", (canL + canR) / 2, cy - canH / 2 - 14.dp.toPx(), big)
            // inlet / outlet values
            val yv = cy + pipeH / 2 + 30.dp.toPx()
            nc.drawText("IN", 4.dp.toPx(), cy - pipeH / 2 - 12.dp.toPx(), grey)
            nc.drawText("${if (stale) "--" else f0(r.tIn)} °C", 4.dp.toPx(), yv, txt)
            nc.drawText("${if (stale) "--" else f1(r.pIn)} kPa", 4.dp.toPx(), yv + 24.dp.toPx(), txt)
            val rx = w - 4.dp.toPx()
            val rp = android.graphics.Paint(txt).apply { textAlign = android.graphics.Paint.Align.RIGHT }
            val rg = android.graphics.Paint(grey).apply { textAlign = android.graphics.Paint.Align.RIGHT }
            nc.drawText("OUT", rx, cy - pipeH / 2 - 12.dp.toPx(), rg)
            nc.drawText("${if (stale) "--" else f0(r.tOut)} °C", rx, yv, rp)
            nc.drawText("${if (stale) "--" else f1(r.pOut)} kPa", rx, yv + 24.dp.toPx(), rp)
            // soot bar under the canister, regen threshold at 100 %
            val by = cy + canH / 2 + 26.dp.toPx(); val bh = 14.dp.toPx()
            drawRoundRect(C.Border, Offset(canL, by), Size(canR - canL, bh), CornerRadius(bh / 2))
            if (soot != null && !stale) drawRoundRect(edge.copy(alpha = 1f), Offset(canL, by), Size((canR - canL) * load, bh), CornerRadius(bh / 2))
            nc.drawText("soot load towards the next regen" + if (st.maker[Role.SOOT_LOAD] == null) " (OBD regen trigger)" else "",
                canL, by + bh + 18.dp.toPx(), grey)
            // last regen (seen by the app)
            val last = if (st.lastRegenEnd > 0) "last regen seen: " + SimpleDateFormat("dd.MM. HH:mm", Locale.ROOT).format(Date(st.lastRegenEnd)) +
                ", ${st.lastRegenMin} min" else "no regen seen by the app yet"
            nc.drawText(last, canL, by + bh + 40.dp.toPx(), grey)
        }
    }
}

/** Which database field fills each manufacturer value (soot mass, AdBlue, ...). */
@Composable
private fun Sources(dpf: Dpf, file: String) {
    var tick by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize().panel().padding(12.dp)) {
        Text("Values standard OBD does not have come from [field] lines of the Diag database ($file). " +
            "Each is filled by the first field whose name fits, or the one you pick here (per database). " +
            "Choose the database on the Diag page; fields come from the OBDb import or your own findings.",
            color = C.Grey, fontSize = 15.sp)
        Spacer(Modifier.height(10.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(Role.entries, key = { it.name + tick }) { role ->
                var open by remember { mutableStateOf(false) }
                val cur = dpf.fieldFor(role)
                Row(Modifier.fillMaxWidth().background(C.Bg).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(role.label, color = C.Text, fontSize = 16.sp, modifier = Modifier.width(260.dp))
                    Text(cur?.let { "${it.ecu}  ${it.request.joinToString(" ") { b -> "%02X".format(b) }}  ${it.name}" + if (it.unverified) " (unverified)" else "" } ?: "none",
                        color = if (cur != null) C.Text else C.Grey, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1)
                    Box {
                        DashButton("Change") { open = true }
                        DropdownMenu(open, { open = false }) {
                            DropdownMenuItem({ Text("none") }, { open = false; dpf.choose(role, null); tick++ })
                            for (f in dpf.candidates(role).take(200))
                                DropdownMenuItem({ Text("${f.ecu}  ${f.request.joinToString(" ") { b -> "%02X".format(b) }}  ${f.name}") },
                                    { open = false; dpf.choose(role, f); tick++ })
                        }
                    }
                }
            }
        }
    }
}
