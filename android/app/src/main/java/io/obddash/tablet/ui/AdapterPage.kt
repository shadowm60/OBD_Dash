package io.obddash.tablet.ui

import io.obddash.tablet.elm.Protocols
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.remember
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState
import io.obddash.tablet.bt.Found
import io.obddash.tablet.bt.Kind

/** Scan / connect on the left, the ELM327 console on the right (the dash's BLE page + console). */
@Composable
fun AdapterPage(link: Link, problem: String?, fixProblem: () -> Unit) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        DevicePanel(link, problem, fixProblem, Modifier.width(380.dp).fillMaxHeight())
        ConsolePanel(link, Modifier.fillMaxSize())
    }
}

@Composable
private fun DevicePanel(link: Link, problem: String?, fixProblem: () -> Unit, modifier: Modifier) {
    val devices by link.devices.collectAsState()
    val scanning by link.scanning.collectAsState()
    val state by link.state.collectAsState()
    val busy = state is LinkState.Connecting
    Column(modifier.panel().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (problem != null) {
            Text(problem, color = C.Warn, fontSize = 15.sp)
            DashButton("Fix", C.Accent) { fixProblem() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DashButton(if (scanning) "Stop scan" else "Scan", C.Accent, enabled = problem == null && !busy) {
                if (scanning) link.stopScan() else link.scan()
            }
            if (state is LinkState.Ready || busy) DashButton("Disconnect", C.Danger) { link.disconnect() }
        }
        link.last?.let { (kind, addr, name) ->
            DashButton("Connect last: $name (${kind.name.lowercase()})", enabled = problem == null && !busy) {
                link.connect(kind, addr, name)
            }
        }
        DashButton("Simulated adapter (no Bluetooth)", enabled = !busy) { link.connectSimulator() }
        ProtocolPicker(link)
        Text(if (scanning) "Scanning (Classic + BLE)..." else "Devices: tap to connect", color = C.Grey, fontSize = 14.sp)
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(devices, key = { it.key }) { d -> DeviceRow(d, enabled = problem == null && !busy) {
                link.connect(d.kind, d.address, d.name)
            } }
        }
    }
}

/** Protocol: automatic search (default) or one fixed protocol. */
@Composable
private fun ProtocolPicker(link: Link) {
    val sel by link.protoSetting.collectAsState()
    var open by remember { mutableStateOf(false) }
    val label = Protocols[sel[0]]?.label ?: "Auto: CAN 500 > K-line > J1850 > CAN 250"
    Box {
        DashButton("Protocol: $label") { open = true }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text("Auto: CAN 500 > K-line > J1850 > CAN 250 (last working first)") },
                { open = false; link.setProtocolSetting("A") })
            for (p in Protocols.all) DropdownMenuItem({ Text(p.label) }, { open = false; link.setProtocolSetting(p.id.toString()) })
        }
    }
}

@Composable
private fun DeviceRow(d: Found, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(if (d.likelyObd) C.Btn else C.Bg)
            .clickable(enabled = enabled, onClick = onClick).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(d.name, color = C.Text, fontSize = 17.sp, maxLines = 1)
            Text("${d.address}${if (d.bonded) "  paired" else ""}", color = C.Grey, fontSize = 12.sp)
        }
        Text((if (d.kind == Kind.BLE) "BLE" else "Classic") + (d.rssi?.let { "  $it dBm" } ?: ""),
            color = if (d.kind == Kind.BLE) C.Accent else C.Ok, fontSize = 13.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConsolePanel(link: Link, modifier: Modifier) {
    val lines by link.console.collectAsState()
    val state by link.state.collectAsState()
    val ready = state is LinkState.Ready
    var cmd by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(lines.size) { if (lines.isNotEmpty()) list.scrollToItem(lines.size - 1) }
    Column(modifier.panel().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (c in listOf("ATZ", "ATI", "ATRV", "ATDP", "0100", "010C", "0902")) {
                DashButton(c, enabled = ready) { link.send(c) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                cmd, { cmd = it.uppercase() }, Modifier.weight(1f), singleLine = true,
                label = { Text("Command (AT... or hex request)") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { link.send(cmd) }),
            )
            DashButton("Send", C.Accent, enabled = ready && cmd.isNotBlank()) { link.send(cmd) }
        }
        LazyColumn(Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)).background(Color(0xFF0A0D12)).padding(8.dp),
            state = list) {
            items(lines) { Text(it, color = C.Text, fontSize = 14.sp, fontFamily = FontFamily.Monospace) }
        }
    }
}

@Composable
fun DashButton(text: String, color: Color = C.Btn, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick, enabled = enabled, shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = Color.White)) {
        Text(text, fontSize = 15.sp, maxLines = 1)
    }
}
