package com.arbdevai.devmcp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View

/**
 * Canvas ripple: lingkaran mengembang di titik tap; untuk
 * swipe, titik berjalan mengikuti jejak geser. Ringan: hanya
 * invalidate selama animasi (<1,5 detik), window dilepas
 * sesudahnya.
 */
internal class ScreenRippleView(
    context: Context,
    private val onEmpty: () -> Unit,
) : View(context) {

    private class Ripple(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val startUptimeMs: Long,
        val durationMs: Long,
        val swipe: Boolean,
    )

    private val ripples = mutableListOf<Ripple>()
    private val ringPaint = Paint().apply {
        color = Color.rgb(0xC6, 0xF1, 0x35)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        isAntiAlias = true
    }
    private val dotPaint = Paint().apply {
        color = Color.rgb(0xC6, 0xF1, 0x35)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val density = context.resources.displayMetrics.density

    fun add(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
        swipe: Boolean,
    ) {
        ripples.add(
            Ripple(
                x1.toFloat(), y1.toFloat(),
                x2.toFloat(), y2.toFloat(),
                SystemClock.uptimeMillis(), durationMs, swipe,
            )
        )
        invalidate()
    }

    fun clear() {
        ripples.clear()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        val iterator = ripples.iterator()
        while (iterator.hasNext()) {
            val r = iterator.next()
            val progress =
                ((now - r.startUptimeMs).toFloat() / r.durationMs)
                    .coerceIn(0f, 1f)
            if (progress >= 1f) {
                iterator.remove()
                continue
            }
            val fade = (1f - progress)
            if (r.swipe) {
                val cx = r.x1 + (r.x2 - r.x1) * progress
                val cy = r.y1 + (r.y2 - r.y1) * progress
                ringPaint.alpha = (170 * fade).toInt()
                ringPaint.strokeWidth = 3f * density
                canvas.drawLine(r.x1, r.y1, cx, cy, ringPaint)
                dotPaint.alpha = 255
                canvas.drawCircle(cx, cy, 7f * density, dotPaint)
                // Cincin awal geser.
                ringPaint.alpha = (200 * fade).toInt()
                ringPaint.strokeWidth = 2.5f * density
                canvas.drawCircle(
                    r.x1, r.y1,
                    (10f + 16f * progress) * density, ringPaint,
                )
            } else {
                ringPaint.alpha = (230 * fade).toInt()
                ringPaint.strokeWidth = 2.5f * density
                canvas.drawCircle(
                    r.x1, r.y1,
                    (10f + 26f * progress) * density, ringPaint,
                )
                dotPaint.alpha = (255 * fade).toInt()
                canvas.drawCircle(r.x1, r.y1, 6f * density, dotPaint)
            }
        }
        if (ripples.isNotEmpty()) {
            postInvalidateOnAnimation()
        } else {
            // Lepas window di luar onDraw supaya tidak
            // removeView di tengah gambar.
            post { onEmpty() }
        }
    }
}

