package com.arbdevai.devmcp

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.WindowManager
import com.arbdevai.devmcp.core.RecordIndicatorMode
import com.arbdevai.devmcp.core.ScreenIndicatorState
import com.arbdevai.devmcp.core.ScreenLease
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.Settings
import com.arbdevai.devmcp.core.recordIndicatorMode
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
 * menyembunyikan indikator sesaat. Screenrecord (v0.7.6): pill
 * sembunyi penuh supaya tidak ikut terekam di video, diganti
 * notifikasi ongoing status bar yang hilang sendiri sesudah
 * rekaman; izin notifikasi ditolak = pill tetap tampil
 * (fallback, jangan rekam diam-diam tanpa tanda).
 */
object ScreenIndicator {

    private val lock = Any()
    private val lease = ScreenLease()
    private val handler = Handler(Looper.getMainLooper())
    private val permissionWarned = AtomicBoolean(false)
    private val recordFallbackWarned = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var settings: Settings? = null

    // Di bawah ini hanya disentuh main thread.
    private var windowManager: WindowManager? = null
    private var pill: ScreenPillView? = null
    private var pillAttached = false
    private var rippleView: ScreenRippleView? = null
    private var rippleAttached = false
    private var ticking = false

    /** >0 selama screencap: indikator disembunyikan sesaat. */
    private var captureHideCount = 0

    /**
     * >0 selama rekaman mode notifikasi: pill+ripple sembunyi,
     * tanda di status bar. Terpisah dari captureHideCount supaya
     * screencap di tengah rekaman tidak mengacaukan hitungan.
     * Rekaman fallback (izin notif ditolak) tidak menambah ini:
     * pill tetap tampil.
     */
    private var recordingHideCount = 0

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
        detachIndicatorAndWait()
    }

    /**
     * Lepas pill+ripple di main thread dan tunggu selesai, supaya
     * capture/rekaman tidak menangkap indikator. Batas tunggu:
     * tool tidak boleh menggantung selamanya gara-gara indikator.
     */
    private fun detachIndicatorAndWait() {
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

    /**
     * Rekaman layar mulai: pill+ripple sembunyi dan notifikasi
     * status bar tampil, ditunggu sampai pill benar-benar lepas
     * sebelum frame pertama terekam. Izin notifikasi ditolak =
     * fallback pill tetap tampil + log sekali. Return true bila
     * pill disembunyikan (mode notifikasi); wajib diteruskan ke
     * [recordingFinished] di finally/callback selesai job.
     */
    fun recordingStarted(context: Context, durationSec: Int?): Boolean {
        init(context)
        if (!isEnabled(context)) return false
        val now = System.currentTimeMillis()
        synchronized(lock) { lease.onRecordingStarted(now) }
        val mode = recordIndicatorMode(
            ScreenRecordNotification.notificationsEnabled(context)
        )
        val shown = mode == RecordIndicatorMode.NOTIFICATION &&
            ScreenRecordNotification.show(context, now, durationSec)
        if (!shown) {
            if (recordFallbackWarned.compareAndSet(false, true)) {
                val line = "peringatan: izin notifikasi DevMCP " +
                    "tidak aktif, pill indikator tetap tampil " +
                    "selama rekam layar (dan ikut terekam) supaya " +
                    "rekaman tidak diam-diam tanpa tanda; " +
                    "aktifkan notifikasi DevMCP untuk mode " +
                    "status bar"
                commandLogger?.invoke(line) ?: ServerState.log(line)
            }
            handler.post { ensureTicking() }
            return false
        }
        recordFallbackWarned.set(false)
        synchronized(lock) { recordingHideCount++ }
        detachIndicatorAndWait()
        return true
    }

    /**
     * Rekaman selesai/gagal/timeout: notifikasi dibatalkan (bila
     * tidak ada rekaman mode notifikasi lain yang jalan), pill
     * kembali tampil dengan lease diperpanjang. Sesi yang sudah
     * ditutup session_end di tengah rekaman tidak dihidupkan lagi.
     */
    fun recordingFinished(context: Context, hidPill: Boolean) {
        init(context)
        val cancelNotification = synchronized(lock) {
            lease.onRecordingFinished(System.currentTimeMillis())
            if (hidPill && recordingHideCount > 0) {
                recordingHideCount--
            }
            hidPill && recordingHideCount == 0
        }
        if (cancelNotification) {
            ScreenRecordNotification.cancel(context)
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
                recordingHideCount = 0
                paused
            }
            appContext?.let { ScreenRecordNotification.cancel(it) }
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
            recordingHideCount = 0
            paused
        }
        appContext?.let { ScreenRecordNotification.cancel(it) }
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
                hidden = captureHideCount > 0 || recordingHideCount > 0,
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
            !snapshot.hidden &&
            (settings?.screenIndicatorEnabled ?: true) &&
            canDraw()
        if (!show) {
            detachPill()
            return stateEnum
        }
        val ctx = appContext ?: return stateEnum
        val pillView = pill ?: ScreenPillView(ctx) { onPillTap() }
            .also { pill = it }
        if (!pillAttached) {
            try {
                wm(ctx).addView(pillView.view, pillView.layoutParams())
                pillAttached = true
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
        pillView.render(stateEnum, text)
        return stateEnum
    }

    private fun detachPill() {
        val pillView = pill ?: return
        pillView.onDetached()
        if (!pillAttached) return
        try {
            appContext?.let { wm(it).removeView(pillView.view) }
        } catch (e: Exception) {
            // Sudah lepas (izin dicabut sistem); abaikan.
        }
        pillAttached = false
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
        if (synchronized(lock) {
                captureHideCount > 0 || recordingHideCount > 0
            }
        ) return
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


    private data class Snapshot(
        val state: ScreenIndicatorState,
        val label: String,
        val remainingSec: Long,
        val hidden: Boolean,
    )

    private const val TICK_MS = 200L
    private const val RIPPLE_MS = 650L
}
