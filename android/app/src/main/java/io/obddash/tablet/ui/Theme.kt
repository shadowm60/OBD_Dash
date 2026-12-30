package io.obddash.tablet.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Colours of the dash's dark sidebar layout (tools/obd_ui.py). */
object C {
    val Bg = Color(0xFF0E1116)
    val Sidebar = Color(0xFF161B22)
    val Panel = Color(0xFF1B222B)
    val Border = Color(0xFF2B3440)
    val Btn = Color(0xFF2A3441)
    val Accent = Color(0xFF2F80ED)
    val Ok = Color(0xFF3FB950)
    val Warn = Color(0xFFFFB000)
    val Danger = Color(0xFFD9534F)
    val Text = Color(0xFFE6EDF3)
    val Grey = Color(0xFF8B949E)
}

@Composable
fun DashTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(primary = C.Accent, background = C.Bg, surface = C.Panel,
            onBackground = C.Text, onSurface = C.Text),
        content = content,
    )
}
