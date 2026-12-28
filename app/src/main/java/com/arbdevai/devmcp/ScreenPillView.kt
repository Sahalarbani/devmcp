package com.arbdevai.devmcp

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.arbdevai.devmcp.core.ScreenIndicatorState

/**
 * Pill indikator kendali layar (varian A): titik berdenyut +
 * label keadaan, di atas tengah di bawah status bar. Hanya
 * disentuh main thread (pemilik: ScreenIndicator). Tap pill =
 * jeda/lanjut kendali layar; sentuhan di luar pill tembus ke
 * aplikasi di bawah (FLAG_NOT_TOUCH_MODAL, tanpa fokus).
 */
class ScreenPillView(
    private val context: Context,
    onTap: () -> Unit,
) {
    private val bg = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(20).toFloat()
        setColor(Color.argb(235, 0x10, 0x14, 0x1A))
        setStroke(dp(1), ACCENT)
    }
    private val dotBg = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(ACCENT)
    }
    private val dot = View(context).apply { background = dotBg }
    private val label = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        maxLines = 1
    }

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = bg
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener { onTap() }
        addView(
            dot,
            LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                rightMargin = dp(7)
            },
        )
        addView(label)
    }

    private var lastText = ""
    private var dotAnimator: ObjectAnimator? = null

    /** Gambar keadaan terkini; teks sama tidak digambar ulang. */
    fun render(state: ScreenIndicatorState, text: String) {
        if (text != lastText) {
            label.text = text
            lastText = text
        }
        val accent = when (state) {
            ScreenIndicatorState.PAUSED -> Color.rgb(0xFF, 0x5A, 0x5A)
            ScreenIndicatorState.THINKING -> Color.rgb(0x8A, 0x9A, 0x6B)
            else -> ACCENT
        }
        bg.setStroke(dp(1), accent)
        dotBg.setColor(accent)
        view.alpha = if (state == ScreenIndicatorState.THINKING) {
            0.82f
        } else {
            1f
        }
        val pulse = state == ScreenIndicatorState.ACTIVE ||
            state == ScreenIndicatorState.THINKING
        if (pulse) startDotPulse() else stopDotPulse()
    }

    /** Pill lepas dari window: hentikan denyut, lupakan teks. */
    fun onDetached() {
        stopDotPulse()
        lastText = ""
    }

    fun layoutParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.y = statusBarHeight() + dp(8)
        return params
    }

    private fun startDotPulse() {
        if (dotAnimator?.isStarted == true) return
        dotAnimator = ObjectAnimator.ofFloat(dot, "alpha", 1f, 0.25f)
            .apply {
                duration = 550
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
    }

    private fun stopDotPulse() {
        dotAnimator?.cancel()
        dotAnimator = null
        dot.alpha = 1f
    }

    private fun statusBarHeight(): Int {
        val id = context.resources.getIdentifier(
            "status_bar_height", "dimen", "android"
        )
        return if (id > 0) {
            context.resources.getDimensionPixelSize(id)
        } else {
            dp(24)
        }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private companion object {
        val ACCENT: Int = Color.rgb(0xC6, 0xF1, 0x35)
    }
}
