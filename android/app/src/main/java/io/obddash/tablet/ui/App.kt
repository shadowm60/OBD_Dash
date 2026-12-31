package io.obddash.tablet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState

enum class Page(val title: String, val step: String?) {
    CAR("Car", null),
    ADAPTER("Adapter", null),
    OBD("OBD", null),
    DTC("DTCs", null),
    DIAG("Diag", null),
    DASH("Dash", null),
    DPF("DPF", null),
    LOGS("Logs", null),
}

@Composable
fun App(link: Link, obd: io.obddash.tablet.obd.Obd, dtcs: io.obddash.tablet.obd.Dtcs, diag: io.obddash.tablet.diag.Diag, importDb: () -> Unit, dash: io.obddash.tablet.dash.Dash, importDbc: () -> Unit, logger: io.obddash.tablet.logs.Logger, dpf: io.obddash.tablet.dpf.Dpf, gps: io.obddash.tablet.logs.Gps, askGps: () -> Unit, profiles: io.obddash.tablet.profile.Profiles, problem: String?, fixProblem: () -> Unit) {
    DashTheme {
        var page by rememberSaveable { mutableStateOf(Page.ADAPTER) }
        Row(Modifier.fillMaxSize().background(C.Bg).systemBarsPadding()) {
            Sidebar(page) { page = it }
            Column(Modifier.fillMaxSize().padding(10.dp)) {
                StatusLine(link, profiles)
                VinBanner(profiles) { page = Page.CAR }
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxSize()) {
                    when (page) {
                        Page.ADAPTER -> AdapterPage(link, problem, fixProblem)
                        Page.OBD -> ObdPage(link, obd, logger)
                        Page.DTC -> DtcPage(link, dtcs, logger) { c, t -> diag.learnDtcText("*", c, t); dtcs.retext() }
                        Page.DIAG -> DiagPage(link, diag, importDb, logger)
                        Page.DASH -> DashPage(link, dash, obd, importDbc)
                        Page.DPF -> DpfPage(link, dpf, diag)
                        Page.LOGS -> LogsPage(logger, gps, askGps)
                        Page.CAR -> CarPage(profiles, obd, diag, dash, dpf, logger)
                    }
                }
            }
        }
    }
}

@Composable
private fun Sidebar(current: Page, onSelect: (Page) -> Unit) {
    Column(Modifier.width(130.dp).fillMaxHeight().background(C.Sidebar).verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        Text("OBD Dash", color = C.Grey, fontSize = 14.sp, modifier = Modifier.padding(12.dp))
        for (p in Page.entries) {
            val sel = p == current
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp).clip(RoundedCornerShape(8.dp))
                    .background(if (sel) C.Accent else Color.Transparent).clickable { onSelect(p) }
                    .padding(horizontal = 12.dp, vertical = 14.dp),
            ) {
                Text(p.title, color = if (sel) Color.White else if (p.step == null) C.Text else C.Grey,
                    fontSize = 18.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun StatusLine(link: Link, profiles: io.obddash.tablet.profile.Profiles) {
    val st by link.state.collectAsState()
    val car by profiles.state.collectAsState()
    val proto by link.protocol.collectAsState()
    val (dot, text0) = when (val s = st) {
        LinkState.Idle -> C.Grey to "Adapter: not connected"
        is LinkState.Connecting -> C.Warn to "Adapter: connecting ${s.what}..."
        is LinkState.Ready -> C.Ok to "Adapter: ${s.what}  -  ${s.elm}${if (s.detail.isNotEmpty()) "  (${s.detail})" else ""}"
        is LinkState.Failed -> C.Danger to "Adapter: ${s.why}"
    }
    val text = if (st is LinkState.Ready && proto.isNotEmpty()) "$text0  -  $proto" else text0
    Row(Modifier.fillMaxWidth().panel().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(12.dp).height(12.dp).clip(RoundedCornerShape(6.dp)).background(dot))
        Spacer(Modifier.width(10.dp))
        Text(text, color = C.Text, fontSize = 16.sp, maxLines = 1, modifier = Modifier.weight(1f))
        car.active?.let { Text("Car: ${it.name}", color = C.Accent, fontSize = 16.sp, maxLines = 1, modifier = Modifier.padding(start = 12.dp)) }
    }
}

/** Unknown VIN read at connect: whose car is it? */
@Composable
private fun VinBanner(profiles: io.obddash.tablet.profile.Profiles, openCar: () -> Unit) {
    val st by profiles.state.collectAsState()
    val pr = st.prompt ?: return
    val cur = st.active?.name ?: "?"
    Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(8.dp)).background(C.Btn)
        .border(1.dp, C.Warn, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val what = listOfNotNull(pr.make, pr.year?.let { "model year $it?" }).joinToString(", ")
        Text("New car: VIN ${pr.vin}" + (if (what.isNotEmpty()) " ($what)" else "") +
            if (pr.currentHasOther) ".  \"$cur\" has another VIN." else ".", color = C.Text, fontSize = 15.sp, modifier = Modifier.weight(1f))
        if (!pr.currentHasOther) DashButton("This is \"$cur\"", C.Accent) { profiles.vinToCurrent() }
        DashButton("New profile for this car", if (pr.currentHasOther) C.Accent else C.Btn) { profiles.vinToNew(); openCar() }
        DashButton("Later", C.Btn) { profiles.dismissPrompt() }
    }
}

fun Modifier.panel(): Modifier = this.clip(RoundedCornerShape(8.dp)).background(C.Panel)
    .border(1.dp, C.Border, RoundedCornerShape(8.dp))
