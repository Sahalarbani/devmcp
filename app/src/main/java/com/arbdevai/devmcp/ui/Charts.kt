package com.arbdevai.devmcp.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max

/**
 * Chart custom Canvas v0.7.0 (ring gauge, sparkline, area dua seri,
 * batang): tanpa library chart, ringan di Helio G35, gaya persis
 * referensi dashboard ungu yang dipilih user.
 */

@Composable
fun RingGauge(
    fraction: Float,
    color: Color,
    trackColor: Color,
    iconRes: Int,
    centerText: String,
    modifier: Modifier = Modifier,
) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(700),
        label = "ring",
    )
    Box(modifier = modifier.size(76.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 11.dp.toPx()
            val inset = stroke / 2
            val arcSize = Size(size.width - stroke, size.height - stroke)
            drawArc(
                color = trackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            if (animated > 0f) {
                // Glow lembut di belakang arc aktif.
                drawArc(
                    color = color.copy(alpha = 0.22f),
                    startAngle = -90f,
                    sweepAngle = 360f * animated,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke * 1.9f, cap = StrokeCap.Round),
                )
                drawArc(
                    brush = Brush.sweepGradient(
                        listOf(color.copy(alpha = 0.55f), color),
                        center = center,
                    ),
                    startAngle = -90f,
                    sweepAngle = 360f * animated,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(22.dp),
            )
            Text(
                centerText,
                color = Color(0xFFEEF0FF),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/** Garis halus lewat titik tengah (kurva kuadratik antar titik). */
private fun smoothPath(points: List<Offset>): Path {
    val path = Path()
    if (points.isEmpty()) return path
    path.moveTo(points.first().x, points.first().y)
    if (points.size == 1) {
        path.lineTo(points.first().x + 1f, points.first().y)
        return path
    }
    for (i in 1 until points.size) {
        val prev = points[i - 1]
        val cur = points[i]
        val mid = Offset((prev.x + cur.x) / 2, (prev.y + cur.y) / 2)
        path.quadraticBezierTo(prev.x, prev.y, mid.x, mid.y)
    }
    path.lineTo(points.last().x, points.last().y)
    return path
}

private fun seriesPoints(
    values: List<Float>,
    width: Float,
    height: Float,
    maxValue: Float,
): List<Offset> {
    if (values.isEmpty()) return emptyList()
    val pad = height * 0.08f
    val usable = height - pad * 2
    val stepX = if (values.size > 1) width / (values.size - 1) else width
    return values.mapIndexed { i, v ->
        val frac = if (maxValue > 0f) (v / maxValue).coerceIn(0f, 1f) else 0f
        Offset(i * stepX, pad + usable * (1f - frac))
    }
}

@Composable
fun Sparkline(
    values: List<Float>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        if (values.size < 2) {
            // Belum ada riwayat: garis datar redup, bukan data palsu.
            drawLine(
                color = color.copy(alpha = 0.35f),
                start = Offset(0f, size.height * 0.8f),
                end = Offset(size.width, size.height * 0.8f),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
            return@Canvas
        }
        val maxV = max(values.max(), 0.001f)
        val pts = seriesPoints(values, size.width, size.height, maxV)
        val line = smoothPath(pts)
        val fill = Path().apply {
            addPath(line)
            lineTo(size.width, size.height)
            lineTo(0f, size.height)
            close()
        }
        drawPath(
            fill,
            brush = Brush.verticalGradient(
                listOf(color.copy(alpha = 0.30f), Color.Transparent)
            ),
        )
        drawPath(
            line,
            color = color,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

/** Chart area dua seri (download biru, upload ungu) gaya referensi. */
@Composable
fun AreaChart2(
    down: List<Float>,
    up: List<Float>,
    downColor: Color,
    upColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        // Garis grid horizontal halus.
        for (i in 1..3) {
            val y = size.height * i / 4f
            drawLine(
                color = Color.White.copy(alpha = 0.05f),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1.dp.toPx(),
            )
        }
        val maxV = max(max(down.maxOrNull() ?: 0f, up.maxOrNull() ?: 0f), 0.001f)
        fun drawSeries(values: List<Float>, color: Color) {
            if (values.size < 2) return
            val pts = seriesPoints(values, size.width, size.height, maxV)
            val line = smoothPath(pts)
            val fill = Path().apply {
                addPath(line)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
                close()
            }
            drawPath(
                fill,
                brush = Brush.verticalGradient(
                    listOf(color.copy(alpha = 0.35f), color.copy(alpha = 0.02f))
                ),
            )
            drawPath(
                line,
                color = color,
                style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
            )
            drawCircle(color, radius = 3.5.dp.toPx(), center = pts.last())
        }
        drawSeries(up, upColor)
        drawSeries(down, downColor)
    }
}

/** Chart batang membulat (perintah per jam). */
@Composable
fun BarChart(
    values: List<Float>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        if (values.isEmpty()) return@Canvas
        val maxV = max(values.max(), 0.001f)
        val slot = size.width / values.size
        val barW = slot * 0.58f
        values.forEachIndexed { i, v ->
            val frac = (v / maxV).coerceIn(0f, 1f)
            val h = max(size.height * frac, 3.dp.toPx())
            val alpha = 0.35f + 0.65f * frac
            drawRoundRect(
                brush = Brush.verticalGradient(
                    listOf(color.copy(alpha = alpha), color.copy(alpha = alpha * 0.45f))
                ),
                topLeft = Offset(i * slot + (slot - barW) / 2, size.height - h),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2, barW / 2),
            )
        }
    }
}
