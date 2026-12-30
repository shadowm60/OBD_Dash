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
    ADAPTER("Adapter", null),
    OBD("OBD", null),
    DTC("DTCs", null),
    DIAG("Diag", null),
    DASH("Dash", null),
    LOGS("Logs", "step 6: parameter / CAN logs, share as files"),
}

@Composable
fun App(link: Link, obd: io.obddash.tablet.obd.Obd, dtcs: io.obddash.tablet.obd.Dtcs, diag: io.obddash.tablet.diag.Diag, importDb: () -> Unit, dash: io.obddash.tablet.dash.Dash, importDbc: () -> Unit, problem: String?, fixProblem: () -> Unit) {
    DashTheme {
        var page by rememberSaveable { mutableStateOf(Page.ADAPTER) }
        Row(Modifier.fillMaxSize().background(C.Bg).systemBarsPadding()) {
            Sidebar(page) { page = it }
            Column(Modifier.fillMaxSize().padding(10.dp)) {
                StatusLine(link)
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxSize()) {
                    when (page) {
                        Page.ADAPTER -> AdapterPage(link, problem, fixProblem)
                        Page.OBD -> ObdPage(link, obd)
                        Page.DTC -> DtcPage(link, dtcs)
                        Page.DIAG -> DiagPage(link, diag, importDb)
                        Page.DASH -> DashPage(link, dash, obd, importDbc)
                        else -> Placeholder(page)
                    }
                }
            }
        }
    }
}

@Composable
private fun Sidebar(current: Page, onSelect: (Page) -> Unit) {
    Column(Modifier.width(130.dp).fillMaxHeight().background(C.Sidebar).padding(vertical = 8.dp)) {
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
private fun StatusLine(link: Link) {
    val st by link.state.collectAsState()
    val (dot, text) = when (val s = st) {
        LinkState.Idle -> C.Grey to "Adapter: not connected"
        is LinkState.Connecting -> C.Warn to "Adapter: connecting ${s.what}..."
        is LinkState.Ready -> C.Ok to "Adapter: ${s.what}  -  ${s.elm}${if (s.detail.isNotEmpty()) "  (${s.detail})" else ""}"
        is LinkState.Failed -> C.Danger to "Adapter: ${s.why}"
    }
    Row(Modifier.fillMaxWidth().panel().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(12.dp).height(12.dp).clip(RoundedCornerShape(6.dp)).background(dot))
        Spacer(Modifier.width(10.dp))
        Text(text, color = C.Text, fontSize = 16.sp, maxLines = 1)
    }
}

@Composable
private fun Placeholder(p: Page) {
    Column(Modifier.fillMaxSize().panel().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(p.title, color = C.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("Not built yet: ${p.step}", color = C.Grey, fontSize = 18.sp)
    }
}

fun Modifier.panel(): Modifier = this.clip(RoundedCornerShape(8.dp)).background(C.Panel)
    .border(1.dp, C.Border, RoundedCornerShape(8.dp))
