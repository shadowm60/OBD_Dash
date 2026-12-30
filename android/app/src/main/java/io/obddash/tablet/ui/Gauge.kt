package io.obddash.tablet.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.obddash.tablet.obd.Pid
import io.obddash.tablet.obd.Sample
import kotlin.math.cos
import kotlin.math.sin

/**
 * Round gauge, 270 degree scale. The needle moves linearly over the measured sample
 * interval (like the dash's needle animation), so it glides instead of jumping.
 * [redFrom] = start of the red zone (null = none). [label] divides tick labels (rpm: 1000).
 */
@Composable
fun Gauge(pid: Pid, sample: Sample?, modifier: Modifier = Modifier, redFrom: Float? = null,
          major: Float = 1000f, labelDiv: Float = 1f) {
    val needle = remember(pid.pid) { Animatable(pid.min) }
    LaunchedEffect(sample?.timeMs) {
        val v = (sample?.value ?: pid.min).coerceIn(pid.min, pid.max)
        needle.animateTo(v, tween((sample?.intervalMs ?: 300).toInt(), easing = LinearEasing))
    }
    BoxWithConstraints(modifier.aspectRatio(1f).padding(8.dp), contentAlignment = Alignment.Center) {
        val h = maxHeight
        val big = (h.value * 0.11f).sp
        Canvas(Modifier.fillMaxSize()) {
            val start = 135f; val sweep = 270f
            val stroke = size.minDimension * 0.035f
            val r = size.minDimension / 2 - stroke
            val c = Offset(size.width / 2, size.height / 2)
            val tl = Offset(c.x - r, c.y - r)
            fun ang(v: Float) = start + sweep * (v - pid.min) / (pid.max - pid.min)
            drawArc(C.Border, start, sweep, false, tl, Size(2 * r, 2 * r), style = Stroke(stroke))
            if (redFrom != null) drawArc(C.Danger, ang(redFrom), start + sweep - ang(redFrom), false, tl,
                Size(2 * r, 2 * r), style = Stroke(stroke))
            drawArc(C.Accent, start, ang(needle.value) - start, false, tl, Size(2 * r, 2 * r),
                style = Stroke(stroke, cap = StrokeCap.Round))
            // ticks + labels
            val paint = android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(0x8B, 0x94, 0x9E); textSize = size.minDimension * 0.065f
                textAlign = android.graphics.Paint.Align.CENTER; isAntiAlias = true
            }
            var v = pid.min
            while (v <= pid.max + 0.001f) {
                val a = Math.toRadians(ang(v).toDouble())
                val p1 = Offset(c.x + (r - stroke * 1.5f) * cos(a).toFloat(), c.y + (r - stroke * 1.5f) * sin(a).toFloat())
                val p2 = Offset(c.x + (r - stroke * 3.5f) * cos(a).toFloat(), c.y + (r - stroke * 3.5f) * sin(a).toFloat())
                drawLine(C.Grey, p1, p2, strokeWidth = stroke * 0.4f)
                val lr = r - stroke * 6.5f
                drawContext.canvas.nativeCanvas.drawText("%.0f".format(v / labelDiv),
                    c.x + lr * cos(a).toFloat(), c.y + lr * sin(a).toFloat() + paint.textSize / 3, paint)
                v += major
            }
            rotate(ang(needle.value), c) {
                drawLine(Color.White, c, Offset(c.x + r * 0.78f, c.y), strokeWidth = stroke * 0.6f, cap = StrokeCap.Round)
            }
            drawCircle(C.Btn, stroke * 1.4f, c)
        }
        Column(Modifier.padding(top = h * 0.62f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (sample != null) pid.format(sample.value) else "--", color = C.Text, fontSize = big,
                fontWeight = FontWeight.Bold)
            Text(pid.unit, color = C.Grey, fontSize = (h.value * 0.045f).sp)
        }
    }
}
