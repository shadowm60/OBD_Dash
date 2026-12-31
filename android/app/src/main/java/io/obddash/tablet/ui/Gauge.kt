package io.obddash.tablet.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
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
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
      val d = minOf(maxWidth, maxHeight)                              // square that fits both ways
      Box(Modifier.size(d).padding(8.dp), contentAlignment = Alignment.Center) {
        val h = d - 16.dp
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
            var v = kotlin.math.ceil(pid.min / major) * major           // ticks on multiples of the step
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
}

/** Tick step for a dial: 1 / 2 / 5 x 10^n giving about 8 steps; labels / 1000 when they get long. */
fun dialScale(pid: Pid): Pair<Float, Float> {
    val raw = (pid.max - pid.min) / 8f
    val p = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(raw.toDouble()))).toFloat()
    val step = listOf(1f, 2f, 5f, 10f).map { it * p }.first { it >= raw }
    return step to if (pid.max >= 2000f) 1000f else 1f
}

/** Line graph of the last [windowMs] of one PID, y range from the data (at least 2 % of the PID's range). */
@Composable
fun Graph(pid: Pid, history: List<io.obddash.tablet.obd.Point>, now: Long, modifier: Modifier = Modifier,
          windowMs: Long = 60_000, separators: List<Long> = emptyList()) {
    // now = right edge on the running-time axis (stands still after Stop, so the last values stay)
    val pts = history.filter { now - it.axisMs <= windowMs }
    val last = pts.lastOrNull()?.takeIf { now - it.axisMs < 10_000 }
    Column(modifier.panel().padding(horizontal = 12.dp, vertical = 8.dp)) {
        androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.Bottom) {
            Text(pid.name, color = C.Grey, fontSize = 16.sp, modifier = Modifier.weight(1f), maxLines = 1)
            Text(if (last != null) pid.format(last.value) else "--", color = C.Text, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text(" ${pid.unit}", color = C.Grey, fontSize = 15.sp)
        }
        var lo = pts.minOfOrNull { it.value } ?: pid.min
        var hi = pts.maxOfOrNull { it.value } ?: pid.max
        val minSpan = (pid.max - pid.min) * 0.02f
        if (hi - lo < minSpan) { val c = (hi + lo) / 2; lo = c - minSpan / 2; hi = c + minSpan / 2 }
        val pad = (hi - lo) * 0.08f; lo -= pad; hi += pad
        Canvas(Modifier.fillMaxSize().padding(top = 4.dp)) {
            val paint = android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(0x8B, 0x94, 0x9E); textSize = 11.dp.toPx(); isAntiAlias = true
            }
            val left = 48.dp.toPx()
            val w = size.width - left; val h = size.height
            for (k in 0..2) {
                val y = h * k / 2f
                drawLine(C.Border, Offset(left, y), Offset(size.width, y), strokeWidth = 1f)
                drawContext.canvas.nativeCanvas.drawText(pid.format(hi - (hi - lo) * k / 2f), 0f,
                    (y + paint.textSize / 3).coerceIn(paint.textSize, h), paint)
            }
            for (q in if (w < 260.dp.toPx()) listOf(2) else listOf(1, 2, 3)) {         // narrow graph: middle label only
                val ago = windowMs * q / 4
                val x = left + w * (1 - ago.toFloat() / windowMs)
                drawLine(C.Border, Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
                drawContext.canvas.nativeCanvas.drawText(if (ago >= 60_000) "-" + (if (ago % 60_000 == 0L) "${ago / 60_000}" else "%.1f".format(java.util.Locale.ROOT, ago / 60_000.0)) + "min" else "-${ago / 1000}s", x + 3, h - 3, paint)
            }
            // separator: dashed amber line where OBD was started again (the stopped time is cut out)
            val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))
            for (sep in separators) {
                if (now - sep > windowMs || sep > now) continue
                val x = left + w * (1 - (now - sep).toFloat() / windowMs)
                drawLine(C.Warn, Offset(x, 0f), Offset(x, h), strokeWidth = 2.dp.toPx(), pathEffect = dash)
                drawContext.canvas.nativeCanvas.drawText("Start", x + 4, paint.textSize + 2, paint)
            }
            if (pts.size >= 2) {
                val path = androidx.compose.ui.graphics.Path()
                var prev = Long.MIN_VALUE
                pts.forEachIndexed { i, s ->
                    val x = left + w * (1 - (now - s.axisMs).toFloat() / windowMs)
                    val y = h * (1 - (s.value - lo) / (hi - lo))
                    val gap = separators.any { it > prev && it <= s.axisMs }       // no line across a separator
                    if (i == 0 || gap) path.moveTo(x, y) else path.lineTo(x, y)
                    prev = s.axisMs
                }
                drawPath(path, C.Accent, style = Stroke(2.dp.toPx()))
            }
        }
    }
}
