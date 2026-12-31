package io.obddash.tablet.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.obddash.tablet.dash.Dash
import io.obddash.tablet.diag.Diag
import io.obddash.tablet.dpf.Dpf
import io.obddash.tablet.elm.Protocols
import io.obddash.tablet.obd.Obd
import io.obddash.tablet.obd.PidView
import io.obddash.tablet.profile.Profile
import io.obddash.tablet.profile.Profiles

/** Car profiles: list + switch, new / delete, the current car's details and what it keeps. */
@Composable
fun CarPage(profiles: Profiles, obd: Obd, diag: Diag, dash: Dash, dpf: Dpf, logger: io.obddash.tablet.logs.Logger) {
    val st by profiles.state.collectAsState()
    val obdRun by obd.running.collectAsState()
    val dashSt by dash.state.collectAsState()
    val dpfSt by dpf.state.collectAsState()
    val diagSt by diag.state.collectAsState()
    val sel by obd.selected.collectAsState()
    val views by obd.views.collectAsState()
    val busy = obdRun || dashSt.running || dpfSt.running
    var newName by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<Profile?>(null) }
    val cur = st.active ?: return

    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // ---------------------------------------------------------------- list
        Column(Modifier.width(440.dp).fillMaxHeight().panel().padding(10.dp)) {
            Text("Car profiles", color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            OutlinedTextField(newName, { newName = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("New profile name") }, colors = fieldColors())
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DashButton("New (copy settings)", C.Accent, enabled = !busy) { profiles.create(newName, copyCurrent = true); newName = "" }
                DashButton("New (empty)", C.Btn, enabled = !busy) { profiles.create(newName, copyCurrent = false); newName = "" }
            }
            if (st.message.isNotEmpty()) Text(st.message, color = C.Grey, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(8.dp))
            Text(if (busy) "Stop OBD / Dash / DPF to switch the car" else "tap = switch to that car (its settings are loaded)",
                color = if (busy) C.Warn else C.Grey, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(st.list, key = { it.id }) { p ->
                    val active = p.id == st.current
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(if (active) C.Accent else C.Btn)
                        .clickable(enabled = !active && !busy) { profiles.switchTo(p.id) }.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name, color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            val sub = listOf(p.make, p.model, p.year, p.engine).filter { it.isNotBlank() }.joinToString(" ")
                            if (sub.isNotEmpty()) Text(sub, color = C.Text, fontSize = 13.sp, maxLines = 1)
                        }
                        if (active) Text("active", color = C.Text, fontSize = 13.sp)
                        else TextButton({ deleting = p }) { Text("Delete", color = C.Danger, fontSize = 13.sp) }
                    }
                }
            }
        }

        // ---------------------------------------------------------------- current car
        Column(Modifier.weight(1f).fillMaxHeight().panel().padding(12.dp).verticalScroll(rememberScrollState())) {
            var e by remember(cur) { mutableStateOf(cur) }
            Text("Current car", color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("Name", e.name, Modifier.weight(1f)) { e = e.copy(name = it) }
                Field("VIN", e.vin, Modifier.weight(1f)) { e = e.copy(vin = it.uppercase()) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("Make", e.make, Modifier.weight(1f)) { e = e.copy(make = it) }
                Field("Model", e.model, Modifier.weight(1f)) { e = e.copy(model = it) }
                Field("Year", e.year, Modifier.width(120.dp)) { e = e.copy(year = it) }
                Field("Engine", e.engine, Modifier.weight(1f)) { e = e.copy(engine = it) }
            }
            Field("Notes", e.notes, Modifier.fillMaxWidth(), single = false) { e = e.copy(notes = it) }
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(st.autoVin, { profiles.setAutoVin(it) }, colors = CheckboxDefaults.colors(checkedColor = C.Accent, uncheckedColor = C.Grey))
                Text("Recognise the car by its VIN when the adapter connects", color = C.Text, fontSize = 15.sp,
                    modifier = Modifier.clickable { profiles.setAutoVin(!st.autoVin) })
                Spacer(Modifier.width(12.dp))
                DashButton("Read VIN", C.Btn) { profiles.readVinNow() }
            }
            if (st.vinStatus.isNotEmpty()) Text(st.vinStatus, color = C.Grey, fontSize = 13.sp, modifier = Modifier.padding(start = 12.dp))
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                DashButton("Save", C.Accent, enabled = e != cur && e.name.isNotBlank()) { profiles.update(e) }
                Spacer(Modifier.width(12.dp))
                Text("log files get \"_${e.slug}\" at the end of their name", color = C.Grey, fontSize = 13.sp)
            }

            Spacer(Modifier.height(16.dp))
            Text("Settings kept for this car", color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            val ctx = LocalContext.current
            val link = remember(st.current) { ctx.getSharedPreferences("link", Context.MODE_PRIVATE) }
            val proto = link.getString("proto", "A")!!
            val last = link.getString("lastProto", null)?.firstOrNull()?.let { Protocols[it]?.name }
            val shown = sel.groupBy { views[it] ?: PidView.TILE }
            Info("Protocol", if (proto == "A") "Auto search" + (last?.let { ", last found: $it (tried first)" } ?: "")
                             else (Protocols[proto[0]]?.name ?: proto) + " (fixed, no search)")
            Info("OBD parameters", "${sel.size} selected: ${shown[PidView.DIAL]?.size ?: 0} dials, ${shown[PidView.GRAPH]?.size ?: 0} graphs, " +
                "${shown[PidView.TILE]?.size ?: 0} tiles")
            Info("Diag database", diagSt.file.ifEmpty { "-" } + if (diagSt.message.isNotEmpty()) "  (${diagSt.message})" else "")
            Info("Dash DBC", dashSt.file.ifEmpty { "none" } + if (dashSt.info.isNotEmpty()) "  (${dashSt.info})" else "")
            Info("DPF", if (dpfSt.lastRegenEnd > 0) "last regen seen: " + java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.ROOT)
                .format(java.util.Date(dpfSt.lastRegenEnd)) else "no regen seen yet")
            Info("Learned on this car", diagSt.learnedInfo)
            Info("Read sequences", if (diagSt.sequences.isEmpty()) "none (Diag > ECU > Sequences)" else
                diagSt.sequences.joinToString(", ") { "${it.name} (${it.ecu})" })
            val anything = diagSt.learnedInfo != "nothing learned yet" || diagSt.sequences.isNotEmpty()
            var forget by remember { mutableStateOf(false) }
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(170.dp))
                DashButton("Export learned file", C.Btn, enabled = anything) {
                    val n = diag.exportLearned(logger.dir, "learned_${cur.slug}.txt"); logger.refresh()
                    if (n != null) profiles.note("saved $n in the logs folder (Logs page: Share)")
                }
                DashButton("Delete learned data", C.Danger, enabled = anything) { forget = true }
            }
            if (forget) AlertDialog(
                onDismissRequest = { forget = false },
                title = { Text("Delete what was learned on ${cur.name}?") },
                text = { Text("ECU protocols, saved identifiers / fields, confirmed fields, own DTC texts and read sequences of this car. The database files stay.") },
                confirmButton = { TextButton({ diag.forgetLearned(); forget = false }) { Text("Delete", color = C.Danger) } },
                dismissButton = { TextButton({ forget = false }) { Text("Cancel") } },
                containerColor = C.Panel, titleContentColor = C.Text, textContentColor = C.Text,
            )
            Text("Learned: the protocol an ECU really answers (Diag scan), identifiers / fields saved and fields confirmed on Read data, " +
                "own DTC texts (DTCs and Diag pages). Kept per car on top of the chosen database file.", color = C.Grey, fontSize = 13.sp,
                modifier = Modifier.padding(top = 4.dp))
            Text("Change these on their pages (Adapter: Protocol, OBD: Select parameters, Diag, Dash); they are stored for this car. " +
                "Shared by all cars: the adapter, the log switches, GPS, imported files.", color = C.Grey, fontSize = 13.sp,
                modifier = Modifier.padding(top = 8.dp))
        }
    }

    deleting?.let { p ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete profile \"${p.name}\"?") },
            text = { Text("Its settings (PID selection, layout, protocol, database / DBC choice, Dash tiles) are deleted. Log files stay.") },
            confirmButton = { TextButton({ profiles.delete(p.id); deleting = null }) { Text("Delete", color = C.Danger) } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } },
            containerColor = C.Panel, titleContentColor = C.Text, textContentColor = C.Text,
        )
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(focusedTextColor = C.Text, unfocusedTextColor = C.Text,
    focusedLabelColor = C.Accent, unfocusedLabelColor = C.Grey)

@Composable
private fun Field(label: String, value: String, modifier: Modifier, single: Boolean = true, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, modifier.padding(top = 4.dp), singleLine = single, minLines = if (single) 1 else 2,
        label = { Text(label) }, colors = fieldColors())
}

@Composable
private fun Info(label: String, value: String) {
    Row(Modifier.padding(top = 6.dp)) {
        Text(label, color = C.Grey, fontSize = 15.sp, modifier = Modifier.width(170.dp))
        Text(value, color = C.Text, fontSize = 15.sp)
    }
}
