package io.obddash.tablet.ui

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
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState
import io.obddash.tablet.obd.DtcKind
import io.obddash.tablet.obd.Dtcs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DtcPage(link: Link, dtcs: Dtcs, logger: io.obddash.tablet.logs.Logger, learnText: (code: String, text: String) -> Unit) {
    var editing by remember { mutableStateOf<io.obddash.tablet.obd.Dtc?>(null) }
    val st by dtcs.state.collectAsState()
    val linkState by link.state.collectAsState()
    val ready = linkState is LinkState.Ready && st.busy.isEmpty()
    var confirm by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().panel().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            DashButton("Read DTCs", C.Accent, enabled = ready) { dtcs.read() }
            DashButton("Freeze frame", C.Btn, enabled = ready) { dtcs.freezeFrame() }
            DashButton("Clear DTCs", C.Danger, enabled = ready) { confirm = true }
            DashButton("Save report", C.Btn, enabled = st.readAt > 0) {
                logger.saveReport("obd", dtcs.report((linkState as? LinkState.Ready)?.let { "${it.what}, ${it.elm}" } ?: "not connected")) }
            val info = buildString {
                if (st.busy.isNotEmpty()) append("${st.busy}...")
                else if (st.message.isNotEmpty()) append(st.message)
                if (linkState !is LinkState.Ready) append("  ·  connect the adapter first (Adapter page)")
            }
            Text(info, color = C.Grey, fontSize = 15.sp, maxLines = 2)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight().panel().padding(12.dp)) {
                val mil = when (st.mil) {
                    null -> "MIL: not read"
                    true -> "MIL ON  ·  ${st.milCount} stored code(s) reported"
                    false -> "MIL off  ·  ${st.milCount} stored code(s) reported"
                }
                Text(mil, color = if (st.mil == true) C.Warn else C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (st.readAt > 0) Text("read ${SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(st.readAt))}",
                    color = C.Grey, fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                if (st.readAt > 0 && st.codes.isEmpty()) Text("No trouble codes.", color = C.Ok, fontSize = 20.sp)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(st.codes) { d ->
                        Row(Modifier.fillMaxWidth().panel().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(d.code, color = C.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace, modifier = Modifier.width(110.dp))
                            Column(Modifier.weight(1f)) {
                                Text(d.text.ifEmpty { "(no text)" }, color = C.Text, fontSize = 17.sp)
                                Text(d.ecu, color = C.Grey, fontSize = 14.sp)
                            }
                            TextButton({ editing = d }) { Text("Edit text", color = C.Accent, fontSize = 14.sp) }
                            Column(horizontalAlignment = Alignment.End) {
                                for (k in d.kinds) Text(k.title, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                    color = when (k) { DtcKind.STORED -> C.Warn; DtcKind.PENDING -> C.Accent; DtcKind.PERMANENT -> C.Danger })
                            }
                        }
                    }
                }
            }
            Column(Modifier.width(420.dp).fillMaxHeight().panel().padding(12.dp)) {
                Text(if (st.freezeDtc != null) "Freeze frame  ·  ${st.freezeDtc}" else "Freeze frame",
                    color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(if (st.freezeDtc != null) dtcs.textFor(st.freezeDtc!!) else "values when the first code was stored",
                    color = C.Grey, fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                LazyColumn {
                    items(st.freeze) { v ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text(v.name, color = C.Grey, fontSize = 16.sp, modifier = Modifier.weight(1f))
                            Text("${v.value} ${v.unit}", color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Clear trouble codes?") },
        text = { Text("Clears the codes, the freeze frame and the readiness monitors in every emission-related " +
            "ECU (Service 04). Engine off, ignition on. Permanent codes stay until the ECU has checked the fault again.") },
        confirmButton = { TextButton({ confirm = false; dtcs.clear() }) { Text("Clear", color = C.Danger) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
        containerColor = C.Panel, titleContentColor = C.Text, textContentColor = C.Text,
    )
    editing?.let { d -> DtcTextDialog(d.code, d.text, { editing = null }) { t -> learnText(d.code, t); editing = null } }
}

/** Own text for a trouble code, saved in the car's learned data. */
@Composable
fun DtcTextDialog(code: String, current: String, dismiss: () -> Unit, save: (String) -> Unit) {
    var t by remember(code) { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Text for $code (this car)") },
        text = { androidx.compose.material3.OutlinedTextField(t, { t = it }, singleLine = true, label = { Text("text") }) },
        confirmButton = { TextButton({ save(t) }, enabled = t.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
        containerColor = C.Panel, titleContentColor = C.Text, textContentColor = C.Text,
    )
}
