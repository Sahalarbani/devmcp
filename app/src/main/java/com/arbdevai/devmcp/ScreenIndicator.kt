package com.arbdevai.devmcp

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.arbdevai.devmcp.core.ScreenIndicatorState
import com.arbdevai.devmcp.core.ScreenLease
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.Settings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Indikator kendali layar varian A (v0.7.5, acc user 2026-12-28):
 * pill kecil di atas tengah + ripple di titik sentuh, HANYA saat
 * agen memerlukan layar HP (klasifikasi di core/ScreenAction.kt).
 * Kerja latar belakang tidak memunculkan apa pun.
 *
 * Bukan service: dua window overlay dari applicationContext, izin
 * sama dengan panel arahan. Proses mati = window ikut hilang.
 *
 * Aturan keras: indikator tidak boleh menggagalkan tool apa pun
 * (WindowManager try/catch; izin belum ada = log sekali, tool
 * tetap jalan). Window hanya disentuh main thread; lease di-lock
 * (server multi-thread). Pill FLAG_NOT_FOCUSABLE +
 * FLAG_NOT_TOUCH_MODAL (sentuhan luar tembus, hanya pill bisa
 * ditap untuk jeda); ripple FLAG_NOT_TOUCHABLE. Screencap
 * menyembunyikan indikator sesaat; screenrecord pill tetap tampil.
 */
object ScreenIndicator {

    private val lock = Any()
    private val lease = ScreenLease()
    private val handler = Handler(Looper.getMainLooper())
    private val permissionWarned = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var settings: Settings? = null

    // Di bawah ini hanya disentuh main thread.
    private var windowManager: WindowManager? = null
    private var pillView: LinearLayout? = null
    private var pillBg: GradientDrawable? = null
    private var pillDot: View? = null
    private var pillDotBg: GradientDrawable? = null
    private var pillText: TextView? = null
    private var pillAttached = false
    private var lastPillText = ""
    private var dotAnimator: ObjectAnimator? = null
    private var rippleView: ScreenRippleView? = null
    private var rippleAttached = false
    private var ticking = false

    /** >0 selama screencap: indikator disembunyikan sesaat. */
    private var captureHideCount = 0

    /** Keadaan terakhir yang digambar (main thread), deteksi
     * transisi lease habis -> DONE untuk restore rotasi. */
    private var lastDrawnState = ScreenIndicatorState.IDLE

    /** Pencatat commands.log dari Tools, diteruskan ke guard rotasi. */
    var commandLogger: ((String) -> Unit)?
        get() = RotationGuard.commandLogger
        set(value) {
            RotationGuard.commandLogger = value
        }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val state = updateUi()
            if (state != ScreenIndicatorState.IDLE) {
                // Jeda bisa lama: tick santai, pill tetap tampil.
                val delay = if (
                    state == ScreenIndicatorState.PAUSED
                ) {
                    1_000L
                } else {
                    TICK_MS
                }
                handler.postDelayed(this, delay)
            } else {
                ticking = false
            }
        }
    }

    // ------------------------------------------------------------------
    // API dari thread tool (server MCP)
    // ------------------------------------------------------------------

    /** User sedang menjeda kendali layar? Dibaca Tools.call. */
    fun isPaused(): Boolean = synchronized(lock) { lease.paused }

    /** Nama keadaan terkini untuk respons tool overlay status. */
    fun stateName(context: Context): String {
        init(context)
        return synchronized(lock) {
            lease.stateAt(System.currentTimeMillis()).name.lowercase()
        }
    }

    fun isEnabled(context: Context): Boolean {
        init(context)
        return settings?.screenIndicatorEnabled ?: true
    }

    /** Tool layar mulai: toggle mati = tanpa sesi; izin overlay
     * belum ada = sesi dicatat, pill tidak tampil, log sekali. */
    fun toolStarted(context: Context, label: String) {
        init(context)
        if (!isEnabled(context)) return
        synchronized(lock) {
            val openedNew =
                lease.onToolStarted(System.currentTimeMillis(), label)
            if (openedNew) {
                RotationGuard.onSessionOpened(context)
            }
        }
        warnIfNoPermission()
        handler.post { ensureTicking() }
    }

    fun toolFinished(context: Context) {
        init(context)
        synchronized(lock) {
            lease.onToolFinished(System.currentTimeMillis())
        }
        handler.post { ensureTicking() }
    }

    /** Ripple lingkaran di titik tap persis (koordinat layar). */
    fun ripple(context: Context, x: Int, y: Int) {
        init(context)
        if (!isEnabled(context) || !canDraw()) return
        handler.post { addRipple(x, y, x, y, RIPPLE_MS, swipe = false) }
    }

    /** Jejak geser dari titik awal ke titik akhir. */
    fun swipeTrail(
        context: Context,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
    ) {
        init(context)
        if (!isEnabled(context) || !canDraw()) return
        val visualMs = durationMs.coerceIn(200, 1500).toLong()
        handler.post { addRipple(x1, y1, x2, y2, visualMs, swipe = true) }
    }

    /** Agen selesai kerja layar (overlay session_end). Return
     * keadaan sesudahnya: done / paused (jeda tetap) / idle. */
    fun sessionEnd(context: Context): String {
        init(context)
        var ended = false
        val state = synchronized(lock) {
            ended = lease.sessionEnd(System.currentTimeMillis())
            lease.stateAt(System.currentTimeMillis())
        }
        if (ended) RotationGuard.onSessionEnded()
        handler.post { ensureTicking() }
        return state.name.lowercase()
    }

    /**
     * Sembunyikan pill + ripple selama screencap, tunggu sampai
     * benar-benar lepas dari WindowManager sebelum capture jalan.
     * Wajib dipasangkan restoreAfterCapture di finally.
     */
    fun hideForCapture(context: Context) {
        init(context)
        synchronized(lock) { captureHideCount++ }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateUi()
            detachRipple()
            return
        }
        val latch = CountDownLatch(1)
        handler.post {
            try {
                updateUi()
                detachRipple()
            } finally {
                latch.countDown()
            }
        }
        try {
            // Capture tidak boleh menggantung selamanya gara-gara
            // indikator; lewat batas ini capture jalan apa adanya.
            latch.await(600, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun restoreAfterCapture(context: Context) {
        init(context)
        synchronized(lock) {
            if (captureHideCount > 0) captureHideCount--
            lease.extendLease(System.currentTimeMillis())
        }
        handler.post { ensureTicking() }
    }

    /** Toggle Pengaturan: mati = pill hilang + jeda dicabut;
     * nyala = berlaku mulai aksi layar berikutnya. */
    fun applyEnabled(context: Context, enabled: Boolean) {
        init(context)
        if (!enabled) {
            val wasPaused = synchronized(lock) {
                val paused = lease.paused
                lease.clearPauseAndSession()
                captureHideCount = 0
                paused
            }
            // User menjeda = dia ambil alih, rotasi tidak
            // dikembalikan paksa. Selain itu sesi berakhir di
            // sini, rotasi dikembalikan seperti akhir sesi biasa.
            if (!wasPaused) {
                RotationGuard.onSessionEnded()
            } else {
                RotationGuard.onUserTakeover()
            }
            handler.post {
                updateUi()
                detachRipple()
            }
        }
    }

    /**
     * Server Stop / service mati: lepas SEMUA window indikator,
     * hentikan tick, bersihkan sesi. Indikator tidak boleh hidup
     * tanpa lease aktif (keluhan user: floating panduan suka
     * lupa dimatikan). Idempoten, aman dipanggil kapan pun.
     */
    fun forceStop() {
        val wasPaused = synchronized(lock) {
            val paused = lease.paused
            lease.clearPauseAndSession()
            captureHideCount = 0
            paused
        }
        if (!wasPaused) {
            RotationGuard.onSessionEnded()
        } else {
            RotationGuard.onUserTakeover()
        }
        handler.post {
            handler.removeCallbacks(tickRunnable)
            ticking = false
            lastDrawnState = ScreenIndicatorState.IDLE
            detachPill()
            detachRipple()
        }
    }

    // ------------------------------------------------------------------
    // Keadaan + izin
    // ------------------------------------------------------------------

    private fun init(context: Context) {
        if (appContext != null) return
        synchronized(lock) {
            if (appContext == null) {
                val app = context.applicationContext
                appContext = app
                settings = Settings(app)
            }
        }
    }

    private fun canDraw(): Boolean {
        val ctx = appContext ?: return false
        return try {
            AndroidSettings.canDrawOverlays(ctx)
        } catch (e: Exception) {
            false
        }
    }

    private fun warnIfNoPermission() {
        if (canDraw()) {
            permissionWarned.set(false)
            return
        }
        if (permissionWarned.compareAndSet(false, true)) {
            ServerState.log(
                "indikator kendali layar tidak tampil: izin tampil " +
                    "di atas aplikasi lain belum aktif (tool tetap " +
                    "jalan; aktifkan di Pengaturan > Panel arahan)"
            )
        }
    }

    // ------------------------------------------------------------------
    // Penggambaran (main thread saja)
    // ------------------------------------------------------------------

    private fun ensureTicking() {
        updateUi()
        if (!ticking) {
            val state = synchronized(lock) {
                lease.stateAt(System.currentTimeMillis())
            }
            if (state != ScreenIndicatorState.IDLE) {
                ticking = true
                handler.postDelayed(tickRunnable, TICK_MS)
            }
        }
    }

    /** Gambar ulang pill sesuai keadaan; return keadaan terkini. */
    private fun updateUi(): ScreenIndicatorState {
        val now = System.currentTimeMillis()
        val snapshot = synchronized(lock) {
            Snapshot(
                state = lease.stateAt(now),
                label = lease.lastLabel,
                remainingSec = lease.remainingSeconds(now),
                hiddenForCapture = captureHideCount > 0,
            )
        }
        val stateEnum = snapshot.state
        if (stateEnum == ScreenIndicatorState.DONE &&
            (lastDrawnState == ScreenIndicatorState.ACTIVE ||
                lastDrawnState == ScreenIndicatorState.THINKING)
        ) {
            // Lease habis sendiri (agen lupa session_end): sesi
            // berakhir di sini, guard rotasi tetap jalan.
            RotationGuard.onSessionEnded()
        }
        lastDrawnState = stateEnum
        val label = snapshot.label
        val remaining = snapshot.remainingSec
        val show = stateEnum != ScreenIndicatorState.IDLE &&
            !snapshot.hiddenForCapture &&
            (settings?.screenIndicatorEnabled ?: true) &&
            canDraw()
        if (!show) {
            detachPill()
            return stateEnum
        }
        val ctx = appContext ?: return stateEnum
        val pill = pillView ?: buildPill(ctx).also { pillView = it }
        if (!pillAttached) {
            try {
                wm(ctx).addView(pill, pillParams(ctx))
                pillAttached = true
                lastPillText = ""
            } catch (e: Exception) {
                // Izin dicabut di tengah / window ditolak sistem:
                // indikator menyerah diam-diam, tool tidak kena.
                pillAttached = false
                return stateEnum
            }
        }
        val text = when (stateEnum) {
            ScreenIndicatorState.ACTIVE ->
                "Pablo lagi pakai HP · $label"
            ScreenIndicatorState.THINKING ->
                "Pablo masih pegang HP · $label · ${remaining} dtk"
            ScreenIndicatorState.DONE -> "Selesai · HP bebas"
            ScreenIndicatorState.PAUSED ->
                "Kendali layar dijeda · tap buat lanjut"
            ScreenIndicatorState.IDLE -> ""
        }
        if (text != lastPillText) {
            pillText?.text = text
            lastPillText = text
        }
        val accent = when (stateEnum) {
            ScreenIndicatorState.PAUSED -> Color.rgb(0xFF, 0x5A, 0x5A)
            ScreenIndicatorState.THINKING -> Color.rgb(0x8A, 0x9A, 0x6B)
            else -> Color.rgb(0xC6, 0xF1, 0x35)
        }
        pillBg?.setStroke(dp(ctx, 1), accent)
        pillDotBg?.setColor(accent)
        pill.alpha = if (stateEnum == ScreenIndicatorState.THINKING) {
            0.82f
        } else {
            1f
        }
        val pulse = stateEnum == ScreenIndicatorState.ACTIVE ||
            stateEnum == ScreenIndicatorState.THINKING
        if (pulse) startDotPulse() else stopDotPulse()
        return stateEnum
    }

    private fun detachPill() {
        stopDotPulse()
        val pill = pillView ?: return
        if (!pillAttached) return
        try {
            appContext?.let { wm(it).removeView(pill) }
        } catch (e: Exception) {
            // Sudah lepas (izin dicabut sistem); abaikan.
        }
        pillAttached = false
        lastPillText = ""
    }

    private fun startDotPulse() {
        val dot = pillDot ?: return
        if (dotAnimator?.isStarted == true) return
        dotAnimator = ObjectAnimator.ofFloat(dot, "alpha", 1f, 0.25f).apply {
            duration = 550
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopDotPulse() {
        dotAnimator?.cancel()
        dotAnimator = null
        pillDot?.alpha = 1f
    }

    private fun buildPill(ctx: Context): LinearLayout {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 20).toFloat()
            setColor(Color.argb(235, 0x10, 0x14, 0x1A))
            setStroke(dp(ctx, 1), Color.rgb(0xC6, 0xF1, 0x35))
        }
        pillBg = bg
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
            setOnClickListener { onPillTap() }
        }
        val dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(0xC6, 0xF1, 0x35))
        }
        pillDotBg = dotBg
        val dot = View(ctx).apply { background = dotBg }
        pillDot = dot
        root.addView(
            dot,
            LinearLayout.LayoutParams(dp(ctx, 8), dp(ctx, 8)).apply {
                rightMargin = dp(ctx, 7)
            },
        )
        val text = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
        }
        pillText = text
        root.addView(text)
        return root
    }

    private fun onPillTap() {
        val paused = synchronized(lock) {
            val result =
                lease.togglePause(System.currentTimeMillis())
            if (result == true) {
                // User ambil alih: perubahan rotasi sesudah ini
                // keputusannya, jangan dikembalikan paksa.
                RotationGuard.onUserTakeover()
            } else if (result == false) {
                // Lanjut lagi: snapshot rotasi dari titik ini.
                appContext?.let { RotationGuard.onSessionResumed(it) }
            }
            result
        } ?: return
        ServerState.log(
            if (paused) {
                "kendali layar dijeda user lewat pill indikator"
            } else {
                "kendali layar dilanjutkan user lewat pill indikator"
            }
        )
        ensureTicking()
    }

    private fun pillParams(ctx: Context): WindowManager.LayoutParams {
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
        params.y = statusBarHeight(ctx) + dp(ctx, 8)
        return params
    }

    private fun statusBarHeight(ctx: Context): Int {
        val id = ctx.resources.getIdentifier(
            "status_bar_height", "dimen", "android"
        )
        return if (id > 0) {
            ctx.resources.getDimensionPixelSize(id)
        } else {
            dp(ctx, 24)
        }
    }

    // ------------------------------------------------------------------
    // Layer ripple (main thread saja)
    // ------------------------------------------------------------------

    private fun addRipple(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
        swipe: Boolean,
    ) {
        val ctx = appContext ?: return
        if (synchronized(lock) { captureHideCount > 0 }) return
        val view = rippleView ?: ScreenRippleView(ctx) { detachRipple() }
            .also { rippleView = it }
        if (!rippleAttached) {
            try {
                wm(ctx).addView(view, rippleParams())
                rippleAttached = true
            } catch (e: Exception) {
                rippleAttached = false
                return
            }
        }
        view.add(x1, y1, x2, y2, durationMs, swipe)
    }

    private fun detachRipple() {
        val view = rippleView ?: return
        view.clear()
        if (!rippleAttached) return
        try {
            appContext?.let { wm(it).removeView(view) }
        } catch (e: Exception) {
            // Sudah lepas; abaikan.
        }
        rippleAttached = false
    }

    private fun rippleParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = Gravity.TOP or Gravity.START
        return params
    }

    private fun wm(ctx: Context): WindowManager =
        windowManager ?: ctx.getSystemService(WindowManager::class.java)
            .also { windowManager = it }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private data class Snapshot(
        val state: ScreenIndicatorState,
        val label: String,
        val remainingSec: Long,
        val hiddenForCapture: Boolean,
    )

    private const val TICK_MS = 200L
    private const val RIPPLE_MS = 650L
}
