package io.obddash.tablet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState
import io.obddash.tablet.diag.Diag
import io.obddash.tablet.diag.DiagState
import io.obddash.tablet.diag.EcuDtc
import io.obddash.tablet.diag.Hex
import io.obddash.tablet.diag.Proto
import io.obddash.tablet.diag.ReadResult
import io.obddash.tablet.diag.Seen
import io.obddash.tablet.diag.fmt

private val Cyan = Color(0xFF39C5CF)

@Composable
fun DiagPage(link: Link, diag: Diag, importDb: () -> Unit, logger: io.obddash.tablet.logs.Logger) {
    val adapterText = (link.state.collectAsState().value as? LinkState.Ready)?.let { "${it.what}, ${it.elm}" } ?: "not connected"
    val st by diag.state.collectAsState()
    val linkState by link.state.collectAsState()
    val ready = linkState is LinkState.Ready && st.busy.isEmpty() && st.db != null

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().panel().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilePicker(st, diag)
            DashButton("Import file", C.Btn) { importDb() }
            DashButton("Scan ECUs", C.Accent, enabled = ready) { diag.scan(false) }
            DashButton("Scan + DTCs", C.Accent, enabled = ready) { diag.scan(true) }
            DashButton("Save report", C.Btn, enabled = st.scan.isNotEmpty() && st.busy.isEmpty()) { logger.saveReport("scan", diag.scanReport(adapterText)) }
            if (st.busy.isNotEmpty()) DashButton("Stop", C.Danger) { diag.cancel() }
            val info = buildString {
                if (st.busy.isNotEmpty()) append("${st.busy}...") else append(st.message)
                if (st.session.isNotEmpty()) append("  ·  ${st.session}")
                if (linkState !is LinkState.Ready) append("  ·  connect the adapter first (Adapter page)")
            }
            Text(info, color = C.Grey, fontSize = 15.sp, maxLines = 2)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EcuList(st, Modifier.width(360.dp).fillMaxHeight()) { diag.openEcu(it) }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (st.ecu != null) EcuPanel(st, diag, ready) { logger.saveReport(st.ecu!!, diag.ecuReport(adapterText)) } else ScanReport(st)
            }
        }
    }
}

@Composable
private fun FilePicker(st: DiagState, diag: Diag) {
    var open by remember { mutableStateOf(false) }
    Box {
        DashButton("Database: ${st.file.removeSuffix(".txt")}  ▾", C.Btn) { diag.refreshFiles(); open = true }
        DropdownMenu(open, { open = false }) {
            for (f in st.files) DropdownMenuItem({ Text(f) }, { open = false; diag.select(f) })
        }
    }
}

@Composable
private fun EcuList(st: DiagState, modifier: Modifier, open: (String) -> Unit) {
    val db = st.db
    Column(modifier.panel().padding(8.dp)) {
        Text(if (db == null) "Database error: ${st.dbError}" else "ECUs in ${st.file} (tap to open)",
            color = if (db == null) C.Danger else C.Grey, fontSize = 14.sp)
        Spacer(Modifier.height(6.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(db?.ecus ?: emptyList(), key = { it.name }) { e ->
                val s = st.scan[e.name]
                val (txt, col) = when (s?.seen) {
                    null, Seen.UNKNOWN -> "-" to C.Grey
                    Seen.ASKING -> "asking..." to C.Warn
                    Seen.YES -> ("answers" + (s.proto?.let { " (${it.name})" } ?: "") +
                        (s.nrc?.let { " NRC %02X".format(it) } ?: "")) to C.Ok
                    Seen.NO -> "no answer" to C.Grey
                    Seen.ERROR -> "error" to C.Danger
                }
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                    .background(if (st.ecu == e.name) C.Accent else C.Btn).clickable { open(e.name) }.padding(10.dp)) {
                    Row {
                        Text(e.name, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text("%03X / %03X".format(e.tx, e.rx), color = C.Text, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
                    }
                    Row {
                        Text(txt, color = if (st.ecu == e.name) Color.White else col, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        s?.dtcs?.let { Text(if (it.isEmpty()) "no DTCs" else "${it.size} DTC", color = if (it.isEmpty()) C.Text else C.Warn, fontSize = 14.sp) }
                        s?.dtcError?.let { Text("DTCs: ?", color = C.Grey, fontSize = 14.sp) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanReport(st: DiagState) {
    val withDtcs = st.db?.ecus?.filter { st.scan[it.name]?.dtcs?.isNotEmpty() == true } ?: emptyList()
    Column(Modifier.fillMaxSize().panel().padding(12.dp)) {
        Text("Scan report", color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        if (st.db?.sources?.isNotEmpty() == true) Text("Source: " + st.db.sources.joinToString("; "), color = C.Grey, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        if (withDtcs.isEmpty()) Text(if (st.scan.isEmpty()) "Scan ECUs finds the control units of this database file that answer;" +
            " Scan + DTCs also reads their trouble codes. Tap an ECU for identification, DTCs and Read data."
            else "No trouble codes in the scanned ECUs (or DTCs not read: Scan + DTCs).", color = C.Grey, fontSize = 16.sp)
        LazyColumn {
            for (e in withDtcs) {
                item { Text(e.name, color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp)) }
                items(st.scan[e.name]!!.dtcs!!) { DtcRow(it) }
            }
        }
    }
}

@Composable
private fun DtcRow(d: EcuDtc) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).panel().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(d.code, color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(140.dp))
        Text(d.text.ifEmpty { "(no text in the database · SAE group: ${io.obddash.tablet.obd.DtcCodes.group(d.code.take(5)).ifEmpty { "?" }})" },
            color = if (d.text.isEmpty()) C.Grey else C.Text,
            fontSize = 16.sp, modifier = Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.End) {
            for (s in d.statusText) Text(s, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = when (s) {
                "failed now", "present" -> C.Danger; "MIL on" -> C.Warn; "pending", "maturing" -> C.Accent; else -> C.Text })
            Text("status %02X".format(d.status), color = C.Grey, fontSize = 12.sp)
        }
    }
}

private enum class Tab(val title: String) { INFO("Identification"), DTC("DTCs"), DATA("Read data") }

@Composable
private fun EcuPanel(st: DiagState, diag: Diag, ready: Boolean, save: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(Tab.INFO) }
    val ecu = st.db?.ecus?.firstOrNull { it.name == st.ecu } ?: return
    val kwp = st.scan[ecu.name]?.proto?.let { it == Proto.KWP } ?: (ecu.protocol == Proto.KWP)
    Column(Modifier.fillMaxSize().panel().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ecu.name, color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("%03X / %03X  ·  %s".format(ecu.tx, ecu.rx, if (kwp) "KWP" else "UDS"), color = C.Grey, fontSize = 15.sp)
            Spacer(Modifier.weight(1f))
            for (t in Tab.entries) DashButton(t.title, if (t == tab) C.Accent else C.Btn) { tab = t }
            DashButton("Save", C.Btn, enabled = st.ident.isNotEmpty() || st.dtcs != null) { save() }
            DashButton("Close", C.Btn) { diag.openEcu(null) }
        }
        Spacer(Modifier.height(8.dp))
        when (tab) {
            Tab.INFO -> {
                DashButton("Read identification", C.Accent, enabled = ready) { diag.identify() }
                Spacer(Modifier.height(6.dp))
                LazyColumn {
                    items(st.ident) { (n, v) ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text(n, color = C.Grey, fontSize = 16.sp, modifier = Modifier.width(260.dp))
                            Text(v, color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            Tab.DTC -> DtcTab(st, diag, ready)
            Tab.DATA -> DataTab(st, diag, ready, kwp)
        }
    }
}

@Composable
private fun DtcTab(st: DiagState, diag: Diag, ready: Boolean) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        DashButton("Read DTCs", C.Accent, enabled = ready) { diag.readDtcsJob() }
        DashButton("Clear DTCs", C.Danger, enabled = ready) { confirm = true }
        Text(st.dtcMsg, color = C.Grey, fontSize = 15.sp)
    }
    Spacer(Modifier.height(6.dp))
    LazyColumn { items(st.dtcs ?: emptyList()) { DtcRow(it) } }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Clear the DTCs of ${st.ecu}?") },
        text = { Text("Sends 14 FF FF FF (UDS) / 14 FF 00 (KWP) to this ECU only, then reads the codes again.") },
        confirmButton = { TextButton({ confirm = false; diag.clearDtcs() }) { Text("Clear", color = C.Danger) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
        containerColor = C.Panel, titleContentColor = C.Text, textContentColor = C.Text,
    )
}

@Composable
private fun DataTab(st: DiagState, diag: Diag, ready: Boolean, kwp: Boolean) {
    val ecu = st.db!!.ecus.first { it.name == st.ecu }
    var input by rememberSaveable(st.ecu) { mutableStateOf("") }
    var open by remember { mutableStateOf(false) }
    // list: identifiers from the database + blocks that have [field] lines
    val choices: List<Pair<String, String>> = remember(st.db, st.ecu, kwp) {
        val ids = if (kwp) st.db.kwpIdsFor(ecu).map { "1A %02X".format(it.id) to "1A %02X  ${it.name}".format(it.id) }
                  else st.db.didsFor(ecu).map { "22 %04X".format(it.id).let { r -> "${r.take(5)} ${r.drop(5)}" } to "%04X  ${it.name}".format(it.id) }
        val blocks = st.db.blocksFor(ecu).map { b -> Hex.of(b) to "${Hex.of(b)}  block (${st.db.fieldsFor(ecu, b).size} fields)" }
        ids + blocks
    }
    val req = diag.requestFor(input)
    val kb = LocalSoftwareKeyboardController.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box {
            DashButton("List ▾", C.Btn) { open = true }
            DropdownMenu(open, { open = false }) {
                for ((r, label) in choices) DropdownMenuItem({ Text(label) }, { open = false; input = r })
            }
        }
        OutlinedTextField(input, { input = it.uppercase() }, Modifier.width(260.dp), singleLine = true,
            label = { Text(if (kwp) "01 = 21 01, or a request" else "F190 = 22 F190, or a request") },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = C.Text, unfocusedTextColor = C.Text,
                focusedLabelColor = C.Accent, unfocusedLabelColor = C.Grey),
            isError = input.isNotBlank() && req == null)
        DashButton("Read", C.Accent, enabled = ready && req != null) { kb?.hide(); diag.read(req!!) }
        if (st.live) DashButton("Stop live", C.Danger) { diag.stopLive() }
        else DashButton("Live", C.Ok, enabled = ready && req != null) { kb?.hide(); diag.live(req!!) }
        Text(when {
            input.isNotBlank() && req == null -> "not a read request (allowed: 22 / 21 / 1A / 19 / 18 / 09 / 01 / 3E, 10 01 / 03 / 81)"
            req != null -> "sends ${Hex.of(req)}"
            else -> ""
        }, color = C.Grey, fontSize = 14.sp)
    }
    Spacer(Modifier.height(8.dp))
    st.read?.let { ReadView(it, diag.fieldsOf(Hex.parse(it.request)!!)) }
}

@Composable
private fun ReadView(r: ReadResult, fields: List<io.obddash.tablet.diag.Field>) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text("${r.request}  ->  ${if (r.answer.positive) "${r.bytes.size} data bytes" else r.answer.describe()}" +
                "   ·  #${r.count}  ${java.text.SimpleDateFormat("HH:mm:ss.S", java.util.Locale.ROOT).format(java.util.Date(r.timeMs))}",
                color = if (r.answer.positive) C.Text else C.Warn, fontSize = 15.sp)
            if (r.answer.positive) {
                Spacer(Modifier.height(6.dp))
                val table = buildAnnotatedString {
                    withStyle(SpanStyle(color = C.Grey)) { append("     " + (0 until 16).joinToString(" ") { "%2X".format(it) } + "\n") }
                    for (row in 0 until (r.bytes.size + 15) / 16) {
                        withStyle(SpanStyle(color = C.Grey)) { append("%03X  ".format(row * 16)) }
                        for (i in row * 16 until minOf(r.bytes.size, row * 16 + 16)) {
                            val c = when (i) { in r.changedNow -> C.Warn; in r.changedBefore -> Cyan; else -> C.Text }
                            withStyle(SpanStyle(color = c)) { append("%02X".format(r.bytes[i])) }
                            append(" ")
                        }
                        append("\n")
                    }
                }
                Box(Modifier.horizontalScroll(rememberScrollState())) {
                    Text(table, fontFamily = FontFamily.Monospace, fontSize = 17.sp)
                }
                val txt = r.bytes.map { (it.toInt() and 0xFF) }
                if (txt.isNotEmpty() && txt.all { it in 0x20..0x7E || it == 0 || it == 0xFF })
                    Text("text: " + String(r.bytes, Charsets.ISO_8859_1).trimEnd(' ', '\u0000', '\u00FF'), color = C.Text, fontSize = 15.sp)
                Text("amber = changed in the last answer, cyan = changed before (Live)", color = C.Grey, fontSize = 13.sp)
            }
        }
        if (fields.isNotEmpty()) Column(Modifier.width(440.dp)) {
            Text("Fields of this block (? = unverified)", color = C.Grey, fontSize = 14.sp)
            LazyColumn {
                items(fields) { f ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text((if (f.unverified) "? " else "") + f.name, color = C.Grey, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1)
                        Text(if (r.answer.positive) f.format(r.bytes) else "--", color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
