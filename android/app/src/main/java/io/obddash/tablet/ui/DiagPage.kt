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
import androidx.compose.foundation.verticalScroll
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
                if (st.ecu != null) EcuPanel(st, diag, ready, { logger.saveText("seq", st.seqRun?.name ?: "sequence", diag.sequenceReport(adapterText)) }) { logger.saveReport(st.ecu!!, diag.ecuReport(adapterText)) } else ScanReport(st, diag)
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
private fun ScanReport(st: DiagState, diag: Diag) {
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
                items(st.scan[e.name]!!.dtcs!!) { DtcRow(it, e.name, diag) }
            }
        }
    }
}

@Composable
private fun DtcRow(d: EcuDtc, ecu: String, diag: Diag) {
    var edit by remember { mutableStateOf(false) }
    if (edit) DtcTextDialog(d.code, d.text, { edit = false }) { t -> diag.learnDtcText(ecu, d.code, t); edit = false }
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).panel().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(d.code, color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(140.dp))
        Text(d.text.ifEmpty { "(no text in the database · SAE group: ${io.obddash.tablet.obd.DtcCodes.group(d.code.take(5)).ifEmpty { "?" }})" },
            color = if (d.text.isEmpty()) C.Grey else C.Text,
            fontSize = 16.sp, modifier = Modifier.weight(1f))
        TextButton({ edit = true }) { Text(if (d.text.isEmpty()) "Add text" else "Edit text", color = C.Accent, fontSize = 14.sp) }
        Column(horizontalAlignment = Alignment.End) {
            for (s in d.statusText) Text(s, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = when (s) {
                "failed now", "present" -> C.Danger; "MIL on" -> C.Warn; "pending", "maturing" -> C.Accent; else -> C.Text })
            Text("status %02X".format(d.status), color = C.Grey, fontSize = 12.sp)
        }
    }
}

private enum class Tab(val title: String) { INFO("Info"), DTC("DTCs"), DATA("Read data"), SEQ("Sequences") }

@Composable
private fun EcuPanel(st: DiagState, diag: Diag, ready: Boolean, saveSeq: () -> Unit, save: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(Tab.INFO) }
    val ecu = st.db?.ecus?.firstOrNull { it.name == st.ecu } ?: return
    val kwp = st.scan[ecu.name]?.proto?.let { it == Proto.KWP } ?: (ecu.protocol == Proto.KWP)
    Column(Modifier.fillMaxSize().panel().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column {
                Text(ecu.name, color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text("%03X / %03X  ·  %s".format(ecu.tx, ecu.rx, if (kwp) "KWP" else "UDS"), color = C.Grey, fontSize = 13.sp)
            }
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
            Tab.SEQ -> SeqTab(st, diag, ready, kwp, saveSeq)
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
    LazyColumn { items(st.dtcs ?: emptyList()) { DtcRow(it, st.ecu!!, diag) } }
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
    st.read?.let { ReadView(it, diag.fieldsOf(Hex.parse(it.request)!!), diag) }
}

@Composable
private fun ReadView(r: ReadResult, fields: List<io.obddash.tablet.diag.Field>, diag: Diag) {
  Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
        if (fields.isNotEmpty()) Column(Modifier.width(380.dp)) {
            Text("Fields of this block (? = unverified; tap OK? when the value is right on this car)", color = C.Grey, fontSize = 14.sp)
            Column {
                for (f in fields) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text((if (f.unverified) "? " else "") + f.name, color = C.Grey, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1)
                        Text(if (r.answer.positive) f.format(r.bytes) else "--", color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        if (f.unverified && r.answer.positive) Text("  OK?", color = C.Accent, fontSize = 14.sp,
                            modifier = Modifier.clickable { diag.confirmField(f) })
                    }
                }
            }
        }
    }
    if (r.answer.positive) Teach(r, diag)
  }
}

/**
 * Teach the car's learned data from the answer on screen: a 22 hh ll / 1A ll request as an
 * identifier (name + type), a value inside a 21 ll / 22 hh ll block as a field (byte offset after
 * the echo, length, sign, byte order, scale / offset / unit). Preview from the bytes shown.
 */
@Composable
private fun Teach(r: ReadResult, diag: Diag) {
    val req = Hex.parse(r.request)?.map { it.toInt() and 0xFF } ?: return
    val canId = (req.size == 3 && req[0] == 0x22) || (req.size == 2 && req[0] == 0x1A)
    val canField = (req.size == 2 && req[0] == 0x21) || (req.size == 3 && req[0] == 0x22)
    if (!canId && !canField || r.bytes.isEmpty()) return
    var asField by rememberSaveable(r.request) { mutableStateOf(!canId) }
    var name by rememberSaveable(r.request) { mutableStateOf("") }
    var type by rememberSaveable(r.request) { mutableStateOf(if (r.bytes.all { (it.toInt() and 0xFF) in 0x20..0x7E }) "ascii" else "hex") }
    var byte by rememberSaveable(r.request) { mutableStateOf("0") }
    var len by rememberSaveable(r.request) { mutableStateOf(1) }
    var signed by rememberSaveable(r.request) { mutableStateOf(false) }
    var le by rememberSaveable(r.request) { mutableStateOf(false) }
    var scale by rememberSaveable(r.request) { mutableStateOf("1") }
    var offset by rememberSaveable(r.request) { mutableStateOf("0") }
    var unit by rememberSaveable(r.request) { mutableStateOf("") }
    val sc = scale.toDoubleOrNull(); val of = offset.toDoubleOrNull(); val b = byte.toIntOrNull()
    val ok = name.isNotBlank() && sc != null && of != null && (!asField || (b != null && b >= 0 && b + len <= r.bytes.size))
    val preview = when {
        !ok -> ""
        asField -> io.obddash.tablet.diag.Field("", req, name, b!! * 8, len * 8, le, signed, false, sc!!, of!!, unit).format(r.bytes)
        else -> io.obddash.tablet.diag.DataId("", 0, name, type, sc!!, of!!, unit).decode(r.bytes)
    }
    Spacer(Modifier.height(12.dp))
    Column(Modifier.fillMaxWidth().panel().padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Save for this car:", color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            if (canId) DashButton("as identifier", if (!asField) C.Accent else C.Btn) { asField = false }
            if (canField) DashButton("a value in it (field)", if (asField) C.Accent else C.Btn) { asField = true }
        }
        val colors = OutlinedTextFieldDefaults.colors(focusedTextColor = C.Text, unfocusedTextColor = C.Text,
            focusedLabelColor = C.Accent, unfocusedLabelColor = C.Grey)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, Modifier.width(240.dp), singleLine = true, label = { Text("name") }, colors = colors)
            if (asField) {
                OutlinedTextField(byte, { byte = it.filter(Char::isDigit) }, Modifier.width(90.dp), singleLine = true, label = { Text("byte") }, colors = colors)
                for (n in listOf(1, 2, 4)) DashButton("$n B", if (len == n) C.Accent else C.Btn) { len = n }
            } else {
                var open by remember { mutableStateOf(false) }
                Box {
                    DashButton("type: $type ▾", C.Btn) { open = true }
                    DropdownMenu(open, { open = false }) {
                        for (t in listOf("hex", "ascii", "u8", "u16", "u32", "s8", "s16", "s32")) DropdownMenuItem({ Text(t) }, { type = t; open = false })
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(scale, { scale = it }, Modifier.width(110.dp), singleLine = true, label = { Text("scale") }, colors = colors)
            OutlinedTextField(offset, { offset = it }, Modifier.width(110.dp), singleLine = true, label = { Text("offset") }, colors = colors)
            OutlinedTextField(unit, { unit = it }, Modifier.width(110.dp), singleLine = true, label = { Text("unit") }, colors = colors)
            if (asField) {
                androidx.compose.material3.Checkbox(signed, { signed = it }); Text("signed", color = C.Text, fontSize = 14.sp)
                if (len > 1) { androidx.compose.material3.Checkbox(le, { le = it }); Text("little endian", color = C.Text, fontSize = 14.sp) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DashButton("Save", C.Accent, enabled = ok) {
                if (asField) diag.learnField(name, b!!, len, signed, le, sc!!, of!!, unit) else diag.learnId(name, type, sc!!, of!!, unit)
                name = ""
            }
            Text(if (preview.isNotEmpty()) "now: $preview" else "value = raw x scale + offset", color = C.Grey, fontSize = 14.sp)
        }
    }
}

/**
 * Saved read sequences of this car for the open ECU: list (Run / Edit / Delete), editor (one
 * request per line, "| label" optional; F190 / 01 shortcuts as on Read data), results of the run.
 */
@Composable
private fun SeqTab(st: DiagState, diag: Diag, ready: Boolean, kwp: Boolean, saveReport: () -> Unit) {
    val ecu = st.ecu ?: return
    val mine = st.sequences.filter { it.ecu == ecu }
    var editing by remember(ecu) { mutableStateOf<io.obddash.tablet.diag.Sequence?>(null) }
    var creating by remember(ecu) { mutableStateOf(false) }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.width(380.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
            if (creating || editing != null) SeqEditor(ecu, editing, kwp, diag) { creating = false; editing = null }
            else {
                DashButton("New sequence", C.Accent) { creating = true }
                Spacer(Modifier.height(6.dp))
                if (mine.isEmpty()) Text("A sequence runs several read requests on this ECU with one button, e.g. 10 03, then 22 F1 90, " +
                    "then 21 01, once or repeated. Saved for this car. Only read requests are allowed.", color = C.Grey, fontSize = 14.sp)
                for (s in mine) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp).panel().padding(8.dp)) {
                        Text(s.name, color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text("${s.steps.size} requests" + if (s.repeatS > 0) ", every ${s.repeatS} s" else ", once",
                            color = C.Grey, fontSize = 13.sp)
                        Text(s.steps.joinToString("  ·  ") { Hex.of(it.request) }, color = C.Grey, fontSize = 13.sp, maxLines = 2)
                        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val running = st.seqRun?.running == true && st.seqRun.name == s.name
                            if (running) DashButton("Stop", C.Danger) { diag.stopLive() }
                            else DashButton("Run", C.Ok, enabled = ready) { diag.runSequence(s) }
                            DashButton("Edit", C.Btn) { editing = s }
                            TextButton({ diag.deleteSequence(s) }) { Text("Delete", color = C.Danger, fontSize = 14.sp) }
                        }
                    }
                }
            }
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
            val r = st.seqRun?.takeIf { it.ecu == ecu }
            if (r == null) { Text("Results show here.", color = C.Grey, fontSize = 15.sp); return@Column }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(r.name, color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text((if (r.running) "running · " else "") + "round ${r.round} · " +
                        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(r.timeMs)), color = C.Grey, fontSize = 14.sp)
                }
                if (r.running) DashButton("Stop", C.Danger) { diag.stopLive() }
                DashButton("Save", C.Btn, enabled = r.results.isNotEmpty()) { saveReport() }
            }
            LazyColumn(Modifier.padding(top = 6.dp)) {
                items(r.results) { x ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp).panel().padding(8.dp)) {
                        Row {
                            Text(x.request, color = C.Text, fontSize = 15.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(110.dp))
                            Text(x.label, color = C.Grey, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1)
                        }
                        Text(x.answer, color = if (x.ok) C.Grey else C.Warn, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 3)
                        for (l in x.lines) Text(l, color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SeqEditor(ecu: String, old: io.obddash.tablet.diag.Sequence?, kwp: Boolean, diag: Diag, done: () -> Unit) {
    var name by remember(old) { mutableStateOf(old?.name ?: "") }
    var repeat by remember(old) { mutableStateOf((old?.repeatS ?: 0).toString()) }
    var lines by remember(old) { mutableStateOf(old?.steps?.joinToString("\n") { Hex.of(it.request) + if (it.label.isNotEmpty()) " | ${it.label}" else "" }
        ?: if (kwp) "10 81 | KWP session\n21 01 | block 1" else "10 03 | extended session\n22 F1 90 | VIN") }
    var err by remember(old) { mutableStateOf("") }
    val colors = OutlinedTextFieldDefaults.colors(focusedTextColor = C.Text, unfocusedTextColor = C.Text,
        focusedLabelColor = C.Accent, unfocusedLabelColor = C.Grey)
    Text(if (old == null) "New sequence for $ecu" else "Edit ${old.name}", color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("name") }, colors = colors)
    OutlinedTextField(repeat, { repeat = it.filter(Char::isDigit).take(4) }, Modifier.width(220.dp), singleLine = true,
        label = { Text("repeat every s (0 = once)") }, colors = colors)
    OutlinedTextField(lines, { lines = it }, Modifier.fillMaxWidth().height(220.dp),
        label = { Text("one request per line, | label") }, colors = colors,
        textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 15.sp))
    if (err.isNotEmpty()) Text(err, color = C.Warn, fontSize = 14.sp)
    Text("Read requests only: 22 / 21 / 1A / 19 / 18 / 09 / 01 / 3E, sessions 10 01 / 03 / 81. Session requests run once, also when repeating.",
        color = C.Grey, fontSize = 13.sp)
    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DashButton("Save", C.Accent) {
            val e = diag.saveSequence(name, ecu, repeat.toIntOrNull() ?: 0, lines, old?.name)
            if (e == null) done() else err = e
        }
        DashButton("Cancel", C.Btn) { done() }
    }
}
