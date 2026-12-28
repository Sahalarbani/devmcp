package com.arbdevai.devmcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.arbdevai.devmcp.core.CrashReporter
import com.arbdevai.devmcp.core.OverlayGeometry
import com.arbdevai.devmcp.core.OverlayReplyStatus
import com.arbdevai.devmcp.core.OverlayStore
import com.arbdevai.devmcp.core.shouldAutoMinimizePanel
import com.arbdevai.devmcp.core.ServerState

/**
 * Panel arahan melayang di atas aplikasi lain (v0.6.0), mis. saat
 * user mengerjakan Roblox Studio Lite dan asisten memandu langkah
 * demi langkah.
 *
 * Pilihan implementasi: View klasik + WindowManager, BUKAN Compose.
 * ComposeView di service butuh LifecycleOwner + SavedStateRegistry
 * Owner + ViewModelStoreOwner buatan sendiri dan rawan crash di
 * rotasi/keyboard; View klasik tidak butuh itu semua, fokus
 * keyboard EditText native, dan drag/resize cukup OnTouchListener.
 *
 * Service foreground terpisah dari DevMcpService supaya panel tetap
 * hidup walau server MCP di-Stop, dan supaya Android tidak membunuh
 * panel di background. Izin SYSTEM_ALERT_WINDOW wajib sudah
 * diberikan user (dicek pemanggil + dicek ulang di sini).
 *
 * Fokus: panel default FLAG_NOT_FOCUSABLE supaya aplikasi di bawah
 * tetap menerima tombol Back/fokus. Saat kolom balas disentuh,
 * flag itu dicabut (keyboard bisa mengetik); sesudah Kirim /
 * minimize / drag kepala / tombol Back, flag dipasang lagi.
 * FLAG_NOT_TOUCH_MODAL membuat sentuhan di luar panel tembus ke
 * aplikasi di bawah.
 */
class OverlayService : Service() {

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Panel mengambang tanpa pesan baru/balasan 10 menit jadi
     * gelembung sendiri (v0.7.5, keluhan floating panduan lupa
     * dimatikan): isi + badge tetap, kecuali user sedang
     * mengetik balasan (fokus keyboard / teks belum terkirim).
     */
    private val autoMinimizeCheck = object : Runnable {
        override fun run() {
            val typing = panelFocusable ||
                !replyInput?.text.isNullOrEmpty()
            if (attachedView === panelView &&
                shouldAutoMinimizePanel(
                    nowMs = System.currentTimeMillis(),
                    lastActivityMs = OverlayStore.lastPanelActivityMs,
                    minimized = OverlayStore.isMinimized(),
                    userTyping = typing,
                )
            ) {
                ServerState.log(
                    "panel arahan auto-minimize jadi gelembung " +
                        "(10 menit tanpa aktivitas; isi, badge, dan " +
                        "antrean balasan tetap tersimpan)"
                )
                setMinimized(true)
            }
            handler.postDelayed(this, AUTO_MINIMIZE_CHECK_MS)
        }
    }

    private lateinit var windowManager: WindowManager

    private var panelView: FrameLayout? = null
    private var bubbleView: FrameLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var attachedView: View? = null

    private var panelBg: GradientDrawable? = null
    private var bubbleBg: GradientDrawable? = null
    private var messageText: TextView? = null
    private var codeText: TextView? = null
    private var copyButton: Button? = null
    private var replyInput: EditText? = null
    private var feedbackText: TextView? = null
    private var replyStatusText: TextView? = null
    private var opacitySlider: SeekBar? = null
    private var opacityLabel: TextView? = null
    private var badgeText: TextView? = null

    private var orientation: String = ORIENTATION_PORTRAIT
    private var geo: OverlayGeometry = OverlayGeometry()
    private var panelFocusable: Boolean = false
    private var applyingSlider: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
        OverlayStore.init(this)
        windowManager = getSystemService(WindowManager::class.java)
        orientation = currentOrientation()
        geo = OverlayStore.geometry(orientation)
        startForegroundNotification()
        OverlayStore.listener = { handler.post { refreshContent() } }
        instance = this
        OverlayStore.touchPanelActivity()
        handler.postDelayed(autoMinimizeCheck, AUTO_MINIMIZE_CHECK_MS)
        showCurrent()
        OverlayStore.setVisible(true)
        ServerState.log("panel arahan tampil di atas aplikasi lain")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_EXPAND, false) == true &&
            OverlayStore.isMinimized()
        ) {
            setMinimized(false)
        } else {
            refreshContent()
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val next = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            ORIENTATION_LANDSCAPE
        } else {
            ORIENTATION_PORTRAIT
        }
        if (next == orientation) return
        // Simpan geometri orientasi lama, muat geometri orientasi
        // baru (posisi/ukuran/transparansi terpisah per orientasi).
        saveGeometry()
        orientation = next
        geo = OverlayStore.geometry(orientation)
        applyGeometryToParams()
        relayoutAttached()
        applyOpacity()
        syncSlider()
    }

    override fun onDestroy() {
        handler.removeCallbacks(autoMinimizeCheck)
        OverlayStore.listener = null
        removeAttached()
        OverlayStore.setVisible(false)
        if (instance === this) instance = null
        ServerState.log("panel arahan disembunyikan")
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Tampil / minimize / sembunyi
    // ------------------------------------------------------------------

    private fun showCurrent() {
        if (!Settings.canDrawOverlays(this)) {
            ServerState.log(
                "panel arahan tidak bisa tampil: izin tampil di atas " +
                    "aplikasi lain belum diberikan"
            )
            stopSelf()
            return
        }
        val target = if (OverlayStore.isMinimized()) bubble() else panel()
        if (attachedView === target) {
            relayoutAttached()
            refreshContent()
            return
        }
        removeAttached()
        applyGeometryToParams()
        try {
            windowManager.addView(
                target,
                if (target === bubbleView) bubbleParams else panelParams,
            )
            attachedView = target
        } catch (e: Exception) {
            ServerState.log("panel arahan gagal tampil: ${e.message}")
            stopSelf()
            return
        }
        applyOpacity()
        syncSlider()
        refreshContent()
    }

    private fun setMinimized(value: Boolean) {
        if (!value) {
            OverlayStore.touchPanelActivity()
            // Buka lagi dari gelembung: badge arahan baru hilang.
            OverlayStore.setMinimized(false)
        } else {
            setFocusable(false)
            OverlayStore.setMinimized(true)
        }
        showCurrent()
    }

    private fun hidePanel() {
        setFocusable(false)
        stopSelf()
    }

    private fun removeAttached() {
        val view = attachedView ?: return
        try {
            windowManager.removeView(view)
        } catch (e: Exception) {
            // View sudah lepas (mis. izin dicabut sistem).
        }
        attachedView = null
    }

    private fun relayoutAttached() {
        val view = attachedView ?: return
        try {
            windowManager.updateViewLayout(
                view,
                if (view === bubbleView) bubbleParams else panelParams,
            )
        } catch (e: Exception) {
            // Layout gagal (view lepas) tidak boleh crash service.
        }
    }

    // ------------------------------------------------------------------
    // Geometri + transparansi
    // ------------------------------------------------------------------

    private fun currentOrientation(): String =
        if (resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        ) {
            ORIENTATION_LANDSCAPE
        } else {
            ORIENTATION_PORTRAIT
        }

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels
    private fun screenHeight(): Int = resources.displayMetrics.heightPixels

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /** Isi default + clamp geometri ke layar, tulis ke LayoutParams. */
    private fun applyGeometryToParams() {
        val sw = screenWidth()
        val sh = screenHeight()
        val landscape = orientation == ORIENTATION_LANDSCAPE
        var w = geo.width
        var h = geo.height
        if (w <= 0) {
            w = if (landscape) minOf(dp(420), (sw * 0.55f).toInt())
            else minOf(dp(360), (sw * 0.88f).toInt())
        }
        if (h <= 0) {
            h = if (landscape) minOf(dp(320), (sh * 0.82f).toInt())
            else minOf(dp(460), (sh * 0.70f).toInt())
        }
        w = w.coerceIn(dp(MIN_WIDTH_DP), maxOf(dp(MIN_WIDTH_DP), sw - dp(8)))
        h = h.coerceIn(dp(MIN_HEIGHT_DP), maxOf(dp(MIN_HEIGHT_DP), sh - dp(8)))
        var x = geo.x
        var y = geo.y
        if (x < 0) x = dp(16)
        if (y < 0) y = if (landscape) dp(48) else dp(80)
        x = x.coerceIn(0, maxOf(0, sw - w))
        y = y.coerceIn(0, maxOf(0, sh - h))
        var bx = geo.bubbleX
        var by = geo.bubbleY
        val bubbleSize = dp(BUBBLE_DP)
        if (bx < 0) bx = sw - bubbleSize - dp(16)
        if (by < 0) by = dp(140)
        bx = bx.coerceIn(0, maxOf(0, sw - bubbleSize))
        by = by.coerceIn(0, maxOf(0, sh - bubbleSize))
        geo = geo.copy(x = x, y = y, width = w, height = h, bubbleX = bx, bubbleY = by)

        val panel = panelParams ?: baseParams().also { panelParams = it }
        panel.x = x
        panel.y = y
        panel.width = w
        panel.height = h
        val bubble = bubbleParams ?: baseParams().also { bubbleParams = it }
        bubble.x = bx
        bubble.y = by
        bubble.width = bubbleSize
        bubble.height = bubbleSize
    }

    private fun baseParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.softInputMode =
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        return params
    }

    private fun saveGeometry() {
        // Ambil nilai terbaru dari LayoutParams sebelum disimpan.
        panelParams?.let { p ->
            geo = geo.copy(x = p.x, y = p.y, width = p.width, height = p.height)
        }
        bubbleParams?.let { p ->
            geo = geo.copy(bubbleX = p.x, bubbleY = p.y)
        }
        OverlayStore.saveGeometry(orientation, geo)
    }

    private fun applyOpacity() {
        val alpha = (geo.opacity * 255f).toInt().coerceIn(0, 255)
        panelBg?.setColor(Color.argb(alpha, 0x12, 0x12, 0x12))
        bubbleBg?.setColor(Color.argb(alpha, 0x12, 0x12, 0x12))
        opacityLabel?.text = "${(geo.opacity * 100f).toInt()}%"
    }

    private fun syncSlider() {
        val slider = opacitySlider ?: return
        applyingSlider = true
        slider.progress = (geo.opacity * 100f).toInt()
            .coerceIn(30, 100)
        applyingSlider = false
    }

    // ------------------------------------------------------------------
    // Fokus keyboard
    // ------------------------------------------------------------------

    private fun setFocusable(value: Boolean) {
        if (panelFocusable == value) return
        panelFocusable = value
        val params = panelParams ?: return
        params.flags = if (value) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        if (!value) {
            val imm = getSystemService(InputMethodManager::class.java)
            replyInput?.let { input ->
                imm?.hideSoftInputFromWindow(input.windowToken, 0)
                input.clearFocus()
            }
        }
        if (attachedView === panelView) relayoutAttached()
    }

    private fun focusReplyInput() {
        setFocusable(true)
        val input = replyInput ?: return
        handler.post {
            input.requestFocus()
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    // ------------------------------------------------------------------
    // Isi panel
    // ------------------------------------------------------------------

    private fun refreshContent() {
        val message = OverlayStore.message
        messageText?.text = message.ifEmpty {
            "Belum ada arahan. Asisten akan mengirim arahan ke panel ini."
        }
        val code = OverlayStore.code
        val hasCode = code.isNotEmpty()
        codeText?.visibility = if (hasCode) View.VISIBLE else View.GONE
        codeText?.text = code
        copyButton?.visibility = if (hasCode) View.VISIBLE else View.GONE
        copyButton?.isEnabled = hasCode
        badgeText?.visibility = if (OverlayStore.unread) View.VISIBLE else View.GONE
        val statusView = replyStatusText ?: return
        val at = OverlayStore.replyStatusAtMs
        val time = if (at > 0) {
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                .format(java.util.Date(at))
        } else {
            ""
        }
        statusView.text = when (OverlayStore.replyStatus) {
            OverlayReplyStatus.WAITING ->
                "Terkirim $time · menunggu Pablo"
            OverlayReplyStatus.READ -> "Dibaca Pablo $time"
            OverlayReplyStatus.CLEARED ->
                "Antrean balasan dibersihkan agen $time"
            OverlayReplyStatus.NONE -> ""
        }
        statusView.visibility =
            if (statusView.text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun sendReply(kind: String, text: String) {
        OverlayStore.addReply(kind, text)
        feedbackText?.text = "Balasan terkirim: $text"
        ServerState.log(
            "balasan panel arahan masuk antrean ($kind, ${text.length} karakter)"
        )
    }

    private fun copyCode() {
        val code = OverlayStore.code
        if (code.isEmpty()) return
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("code DevMCP", code))
        feedbackText?.text = "Code disalin. Tempel di aplikasi tujuan."
        Toast.makeText(this, "Code disalin", Toast.LENGTH_SHORT).show()
        ServerState.log(
            "code panel arahan disalin user (${code.length} karakter)"
        )
    }

    // ------------------------------------------------------------------
    // Bangun view panel + gelembung (View klasik, tanpa XML)
    // ------------------------------------------------------------------

    private fun panel(): FrameLayout {
        panelView?.let { return it }
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.rgb(0x33, 0x33, 0x33))
        }
        panelBg = bg
        val root = FrameLayout(this).apply {
            background = bg
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(
            column,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // Kepala panel: area drag + minimize + tutup.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Panel arahan"
            setTextColor(Color.rgb(0xEE, 0xEE, 0xEE))
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }
        header.addView(
            title,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(iconButton("—") { setMinimized(true) })
        header.addView(iconButton("×") { hidePanel() })
        header.setOnTouchListener(DragListener(isBubble = false))
        column.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Teks arahan, bisa di-scroll bila panjang.
        val msg = TextView(this).apply {
            setTextColor(Color.rgb(0xEE, 0xEE, 0xEE))
            textSize = 14f
            setLineSpacing(0f, 1.15f)
        }
        messageText = msg
        val scroll = ScrollView(this).apply { addView(msg) }
        column.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) },
        )

        // Pratinjau code + tombol salin (sembunyi bila tidak ada code).
        val codeView = TextView(this).apply {
            setTextColor(Color.rgb(0xC6, 0xF1, 0x35))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            background = roundedBg(Color.rgb(0x1E, 0x1E, 0x1E), 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        codeText = codeView
        column.addView(
            codeView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        val copy = actionButton("Salin code", primary = true) { copyCode() }
        copy.visibility = View.GONE
        copyButton = copy
        column.addView(
            copy,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        // Tombol cepat.
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for (label in listOf("Udah", "Bingung", "Error")) {
            val button = actionButton(label, primary = false) {
                sendReply("quick", label)
            }
            quickRow.addView(
                button,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply {
                        if (label != "Udah") leftMargin = dp(8)
                    },
            )
        }
        column.addView(
            quickRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        // Kolom balas bebas + kirim.
        val replyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(this).apply {
            hint = "Balas asisten..."
            setTextColor(Color.rgb(0xEE, 0xEE, 0xEE))
            setHintTextColor(Color.rgb(0x9A, 0x9A, 0x9A))
            textSize = 14f
            maxLines = 3
            background = roundedBg(Color.rgb(0x1E, 0x1E, 0x1E), 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN && !panelFocusable) {
                    focusReplyInput()
                }
                false
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK &&
                    event.action == KeyEvent.ACTION_DOWN
                ) {
                    setFocusable(false)
                    true
                } else {
                    false
                }
            }
        }
        replyInput = input
        replyRow.addView(
            input,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val send = actionButton("Kirim", primary = true) {
            val text = input.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                sendReply("free", text)
                input.setText("")
                setFocusable(false)
            }
        }
        replyRow.addView(
            send,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(8) },
        )
        column.addView(
            replyRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        // Slider transparansi (pekat 30-100%, default 80%).
        val sliderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sliderRow.addView(TextView(this).apply {
            text = "Pekat"
            setTextColor(Color.rgb(0x9A, 0x9A, 0x9A))
            textSize = 12f
        })
        val slider = SeekBar(this).apply {
            min = 30
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?, progress: Int, fromUser: Boolean
                ) {
                    if (applyingSlider) return
                    val clamped = progress.coerceIn(30, 100)
                    geo = geo.copy(opacity = clamped / 100f)
                    applyOpacity()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    saveGeometry()
                }
            })
        }
        opacitySlider = slider
        sliderRow.addView(
            slider,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val label = TextView(this).apply {
            setTextColor(Color.rgb(0x9A, 0x9A, 0x9A))
            textSize = 12f
        }
        opacityLabel = label
        sliderRow.addView(label)
        column.addView(
            sliderRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )

        val replyStatus = TextView(this).apply {
            setTextColor(Color.rgb(0xC6, 0xF1, 0x35))
            textSize = 12f
            visibility = View.GONE
        }
        replyStatusText = replyStatus
        column.addView(
            replyStatus,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) },
        )

        val feedback = TextView(this).apply {
            setTextColor(Color.rgb(0x9A, 0x9A, 0x9A))
            textSize = 12f
        }
        feedbackText = feedback
        column.addView(
            feedback,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) },
        )

        // Gagang resize pojok kanan bawah.
        val handle = ResizeHandleView(this)
        handle.setOnTouchListener(ResizeListener())
        root.addView(
            handle,
            FrameLayout.LayoutParams(dp(32), dp(32)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            },
        )

        panelView = root
        return root
    }

    private fun bubble(): FrameLayout {
        bubbleView?.let { return it }
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(2), Color.rgb(0xC6, 0xF1, 0x35))
        }
        bubbleBg = bg
        val root = FrameLayout(this).apply { background = bg }
        val label = TextView(this).apply {
            text = "DM"
            setTextColor(Color.rgb(0xC6, 0xF1, 0x35))
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        root.addView(
            label,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        val badge = TextView(this).apply {
            text = "!"
            setTextColor(Color.BLACK)
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(0xC6, 0xF1, 0x35))
            }
            visibility = View.GONE
        }
        badgeText = badge
        root.addView(
            badge,
            FrameLayout.LayoutParams(dp(18), dp(18)).apply {
                gravity = Gravity.TOP or Gravity.END
            },
        )
        root.setOnTouchListener(DragListener(isBubble = true))
        bubbleView = root
        return root
    }

    private fun roundedBg(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun iconButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setTextColor(Color.rgb(0xEE, 0xEE, 0xEE))
            textSize = 16f
            isAllCaps = false
            minWidth = dp(40)
            minimumWidth = dp(40)
            minHeight = dp(36)
            minimumHeight = dp(36)
            setPadding(dp(6), 0, dp(6), 0)
            background = roundedBg(Color.rgb(0x1E, 0x1E, 0x1E), 10)
            setOnClickListener { onClick() }
        }

    private fun actionButton(
        label: String,
        primary: Boolean,
        onClick: () -> Unit,
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        minHeight = dp(42)
        minimumHeight = dp(42)
        if (primary) {
            setTextColor(Color.BLACK)
            setTypeface(typeface, Typeface.BOLD)
            background = roundedBg(Color.rgb(0xC6, 0xF1, 0x35), 10)
        } else {
            setTextColor(Color.rgb(0xEE, 0xEE, 0xEE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.rgb(0x1E, 0x1E, 0x1E))
                setStroke(dp(1), Color.rgb(0x33, 0x33, 0x33))
            }
        }
        setOnClickListener { onClick() }
    }

    /** Gagang resize: garis diagonal lime di pojok kanan bawah. */
    private inner class ResizeHandleView(context: Context) : View(context) {
        private val paint = android.graphics.Paint().apply {
            color = Color.rgb(0xC6, 0xF1, 0x35)
            strokeWidth = dp(2).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
            isAntiAlias = true
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = dp(6).toFloat()
            canvas.drawLine(w - pad, h - dp(14).toFloat(), w - dp(14).toFloat(), h - pad, paint)
            canvas.drawLine(w - pad, h - dp(22).toFloat(), w - dp(22).toFloat(), h - pad, paint)
        }
    }

    /**
     * Drag kepala panel / gelembung. Gerakan kecil + cepat pada
     * gelembung = tap untuk membuka panel lagi.
     */
    private inner class DragListener(
        private val isBubble: Boolean,
    ) : View.OnTouchListener {
        private var startRawX = 0f
        private var startRawY = 0f
        private var startX = 0
        private var startY = 0
        private var downAtMs = 0L
        private var moved = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val params = (if (isBubble) bubbleParams else panelParams)
                ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    OverlayStore.touchPanelActivity()
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    downAtMs = event.eventTime
                    moved = false
                    if (!isBubble) setFocusable(false)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startRawX).toInt()
                    val dy = (event.rawY - startRawY).toInt()
                    if (kotlin.math.abs(dx) > dp(6) ||
                        kotlin.math.abs(dy) > dp(6)
                    ) {
                        moved = true
                    }
                    if (moved) {
                        params.x = (startX + dx).coerceIn(
                            0, maxOf(0, screenWidth() - params.width)
                        )
                        params.y = (startY + dy).coerceIn(
                            0, maxOf(0, screenHeight() - params.height)
                        )
                        relayoutAttached()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        saveGeometry()
                    } else if (isBubble &&
                        event.eventTime - downAtMs < 400
                    ) {
                        setMinimized(false)
                    }
                    return true
                }
            }
            return false
        }
    }

    /** Tarik pojok kanan bawah untuk resize, ada batas minimum. */
    private inner class ResizeListener : View.OnTouchListener {
        private var startRawX = 0f
        private var startRawY = 0f
        private var startW = 0
        private var startH = 0

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val params = panelParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startW = params.width
                    startH = params.height
                    setFocusable(false)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startRawX).toInt()
                    val dy = (event.rawY - startRawY).toInt()
                    params.width = (startW + dx).coerceIn(
                        dp(MIN_WIDTH_DP),
                        maxOf(dp(MIN_WIDTH_DP), screenWidth() - params.x),
                    )
                    params.height = (startH + dy).coerceIn(
                        dp(MIN_HEIGHT_DP),
                        maxOf(dp(MIN_HEIGHT_DP), screenHeight() - params.y),
                    )
                    relayoutAttached()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    saveGeometry()
                    return true
                }
            }
            return false
        }
    }

    // ------------------------------------------------------------------
    // Notifikasi foreground
    // ------------------------------------------------------------------

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Panel arahan DevMCP",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Panel arahan melayang di atas aplikasi lain"
            }
        )
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Panel arahan DevMCP aktif")
            .setContentText("Panel melayang di atas aplikasi lain")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "devmcp_overlay"
        private const val NOTIFICATION_ID = 24712
        private const val EXTRA_EXPAND = "expand"
        private const val ORIENTATION_PORTRAIT = "portrait"
        private const val ORIENTATION_LANDSCAPE = "landscape"
        private const val MIN_WIDTH_DP = 250
        private const val MIN_HEIGHT_DP = 280
        private const val BUBBLE_DP = 56
        private const val AUTO_MINIMIZE_CHECK_MS = 30_000L

        @Volatile
        private var instance: OverlayService? = null

        fun canDraw(context: Context): Boolean =
            Settings.canDrawOverlays(context)

        /**
         * Tampilkan panel (expand=true membuka dari gelembung).
         * Return false bila izin overlay belum diberikan.
         */
        fun show(context: Context, expand: Boolean): Boolean {
            OverlayStore.init(context)
            if (!canDraw(context)) return false
            val running = instance
            if (running != null) {
                running.handler.post {
                    if (expand && OverlayStore.isMinimized()) {
                        running.setMinimized(false)
                    } else {
                        running.refreshContent()
                    }
                }
                return true
            }
            if (expand) OverlayStore.setMinimized(false)
            val intent = Intent(context, OverlayService::class.java)
                .putExtra(EXTRA_EXPAND, expand)
            context.startForegroundService(intent)
            return true
        }

        /** Sembunyikan panel + gelembung. Aman bila belum tampil. */
        fun hide() {
            val running = instance ?: return
            running.handler.post { running.hidePanel() }
        }

        fun isShowing(): Boolean = instance != null
    }
}

