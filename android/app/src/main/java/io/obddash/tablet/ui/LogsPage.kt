package io.obddash.tablet.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import io.obddash.tablet.logs.Gps
import io.obddash.tablet.logs.Logger
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogsPage(logger: Logger, gps: Gps, askGps: () -> Unit) {
    val st by logger.state.collectAsState()
    val g by gps.state.collectAsState()
    val ctx = LocalContext.current
    val sel = remember { mutableStateListOf<String>() }
    var view by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { while (true) { logger.refresh(); delay(2000) } }      // sizes grow while logging

    fun share(names: List<String>) = shareLogs(ctx, logger, names)

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().panel().padding(horizontal = 10.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(st.logParams, { logger.setLogParams(it) }, colors = CheckboxDefaults.colors(checkedColor = C.Accent, uncheckedColor = C.Grey))
                Text("Log parameters (par_ .csv while OBD runs)", color = C.Text, fontSize = 16.sp, modifier = Modifier.clickable { logger.setLogParams(!st.logParams) })
                Spacer(Modifier.width(24.dp))
                Checkbox(st.logCan, { logger.setLogCan(it) }, colors = CheckboxDefaults.colors(checkedColor = C.Accent, uncheckedColor = C.Grey))
                Text("Log raw CAN (can_ .log)", color = C.Text, fontSize = 16.sp, modifier = Modifier.clickable { logger.setLogCan(!st.logCan) })
                Spacer(Modifier.width(24.dp))
                Checkbox(st.logEvents, { logger.setLogEvents(it) }, colors = CheckboxDefaults.colors(checkedColor = C.Accent, uncheckedColor = C.Grey))
                Text("Log events (evt_ .txt)", color = C.Text, fontSize = 16.sp, modifier = Modifier.clickable { logger.setLogEvents(!st.logEvents) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(g.enabled, { on -> if (on && !gps.hasPermission()) askGps() else gps.setEnabled(on) },
                    colors = CheckboxDefaults.colors(checkedColor = C.Accent, uncheckedColor = C.Grey))
                Text("GPS in logs (position columns in par_ and the OBD export)", color = C.Text, fontSize = 16.sp,
                    modifier = Modifier.clickable { if (!g.enabled && !gps.hasPermission()) askGps() else gps.setEnabled(!g.enabled) })
                Spacer(Modifier.width(16.dp))
                Text("every", color = C.Grey, fontSize = 15.sp)
                for (s in listOf(1, 2, 5, 10)) {
                    Spacer(Modifier.width(6.dp))
                    DashButton("$s s", if (g.intervalS == s) C.Accent else C.Btn, enabled = g.enabled) { gps.setInterval(s) }
                }
                Spacer(Modifier.width(16.dp))
                val now = System.currentTimeMillis()
                Text(when {
                    !g.enabled -> "GPS off (no battery used)"
                    g.problem != null -> "GPS: ${g.problem}"
                    !g.active -> "GPS: starts with OBD Start"
                    g.last == null -> "GPS: waiting for a fix (${g.satsUsed}/${g.satsSeen} satellites)"
                    now - g.last!!.timeMs > gps.maxAge() -> "GPS: fix lost (${g.satsUsed}/${g.satsSeen} satellites)"
                    else -> "GPS: %.5f, %.5f  ±%s  ·  %d/%d satellites".format(java.util.Locale.ROOT, g.last!!.lat, g.last!!.lon,
                        g.last!!.accM?.let { "%.0f m".format(it) } ?: "?", g.satsUsed, g.satsSeen)
                }, color = if (g.problem != null && g.enabled) C.Warn else C.Grey, fontSize = 14.sp)
            }
            Text(buildString {
                if (st.parFile.isNotEmpty()) append("REC ${st.parFile}: ${st.parRows} rows   ")
                else if (st.logParams) append("parameters: waiting for OBD Start   ")
                if (st.canFile.isNotEmpty()) append("REC ${st.canFile}: ${st.canFrames} frames   ")
                if (st.evtFile.isNotEmpty()) append("REC ${st.evtFile}   ")
                if (st.message.isNotEmpty()) append(" ·  ${st.message}")
            }.ifEmpty { "not logging" }, color = if (st.parFile.isNotEmpty() || st.canFile.isNotEmpty()) C.Danger else C.Grey, fontSize = 14.sp,
                modifier = Modifier.padding(start = 12.dp, bottom = 4.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.width(560.dp).fillMaxHeight().panel().padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DashButton("Share (${sel.size})", C.Accent, enabled = sel.isNotEmpty()) { share(sel.toList()) }
                    DashButton("Delete", C.Danger, enabled = sel.isNotEmpty()) { confirm = true }
                    DashButton(if (sel.isEmpty()) "Select all" else "Select none", C.Btn) {
                        if (sel.isEmpty()) sel.addAll(st.files.filter { !it.open }.map { it.name }) else sel.clear() }
                }
                Text("${st.files.size} files in ${logger.dir.path.substringAfter("/emulated/0/")}  ·  tap = view",
                    color = C.Grey, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
                val fmt = remember { SimpleDateFormat("dd.MM HH:mm", Locale.ROOT) }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    items(st.files, key = { it.name }) { f ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(if (view == f.name) C.Accent else C.Btn)
                            .clickable { view = f.name }.padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(f.name in sel, { on -> if (on) sel.add(f.name) else sel.remove(f.name) },
                                colors = CheckboxDefaults.colors(checkedColor = C.Accent, uncheckedColor = C.Grey))
                            Text(f.name, color = C.Text, fontSize = 15.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f), maxLines = 1)
                            if (f.open) Text("REC ", color = C.Danger, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text(size(f.size), color = C.Grey, fontSize = 13.sp, modifier = Modifier.width(70.dp))
                            Text(fmt.format(Date(f.modified)), color = C.Grey, fontSize = 13.sp)
                        }
                    }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight().panel().padding(10.dp)) {
                val v = view
                if (v == null) Text("Tap a file to view its first lines. Share sends files to another app (mail, Drive, Bluetooth, ...). " +
                    "The folder is also on the tablet's storage over USB (Android/data/io.obddash.tablet/files/logs).", color = C.Grey, fontSize = 15.sp)
                else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(v, color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        DashButton("Share", C.Accent) { share(listOf(v)) }
                    }
                    val text = remember(v, st.files) { try { logger.preview(v) } catch (_: Exception) { "(cannot read)" } }
                    Text(text, color = C.Text, fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()))
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Delete ${sel.size} file(s)?") },
        text = { Text(sel.take(8).joinToString("\n") + if (sel.size > 8) "\n..." else "") },
        confirmButton = { TextButton({ confirm = false; logger.delete(sel.toList()); if (view in sel) view = null; sel.clear() }) { Text("Delete", color = C.Danger) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
        containerColor = C.Panel, titleContentColor = C.Text, textContentColor = C.Text,
    )
}

/** Android share sheet for log files (mail, Drive, Bluetooth, ...). */
fun shareLogs(ctx: android.content.Context, logger: Logger, names: List<String>) {
    val uris = ArrayList(names.map { FileProvider.getUriForFile(ctx, "io.obddash.tablet.files", logger.file(it)) })
    val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    i.type = "text/plain"
    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    ctx.startActivity(Intent.createChooser(i, "Share logs"))
}

private fun size(n: Long) = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
    else -> "%.1f MB".format(n / 1048576.0)
}
