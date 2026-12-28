package com.arbdevai.devmcp.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Satu balasan user dari panel overlay, menunggu dibaca asisten. */
data class OverlayReply(
    val id: Long,
    val tsMs: Long,
    val kind: String, // "quick" (Udah/Bingung/Error) atau "free" (teks bebas)
    val text: String,
)

/**
 * Geometri panel per orientasi. Nilai -1 = belum pernah diatur,
 * service menghitung default dari ukuran layar. opacity 0.30..1.0
 * (default 0.80 = 80% pekat).
 */
data class OverlayGeometry(
    val x: Int = -1,
    val y: Int = -1,
    val width: Int = -1,
    val height: Int = -1,
    val bubbleX: Int = -1,
    val bubbleY: Int = -1,
    val opacity: Float = DEFAULT_OPACITY,
) {
    companion object {
        const val DEFAULT_OPACITY = 0.80f
        const val MIN_OPACITY = 0.30f
        const val MAX_OPACITY = 1.0f
    }
}

/**
 * Keputusan auto-minimize panel arahan (v0.7.5, murni untuk
 * unit test): panel yang mengambang tanpa pesan baru/balasan
 * selama 10 menit jadi gelembung sendiri (isi + badge tetap),
 * kecuali user sedang mengetik balasan.
 */
fun shouldAutoMinimizePanel(
    nowMs: Long,
    lastActivityMs: Long,
    minimized: Boolean,
    userTyping: Boolean,
): Boolean =
    !minimized && !userTyping &&
        nowMs - lastActivityMs >= PANEL_AUTO_MINIMIZE_MS

const val PANEL_AUTO_MINIMIZE_MS = 10 * 60_000L

/** Status balasan terakhir user untuk ditampilkan di panel. */
enum class OverlayReplyStatus {
    NONE,
    /** Terkirim, antre menunggu agen membaca. */
    WAITING,
    /** Sudah dibaca agen (replies drain). */
    READ,
    /** Antrean dibersihkan agen tanpa dibaca (clear_replies). */
    CLEARED,
}

/**
 * Keadaan panel overlay (v0.6.0): arahan + code dari asisten,
 * antrean balasan user, status minimize/unread, dan geometri per
 * orientasi. Dipersist di SharedPreferences privat sendiri supaya
 * panel tetap ingat posisi/ukuran/transparansi dan balasan yang
 * belum dibaca tidak hilang saat proses app mati.
 *
 * Service overlay mendaftarkan [listener] untuk menggambar ulang
 * saat asisten mengirim arahan baru lewat tool MCP (thread server)
 * atau user membalas dari panel. Listener dipanggil dari thread
 * mana pun; service wajib mem-post ke main thread sendiri.
 */
object OverlayStore {
    private const val PREFS = "devmcp_overlay"
    private const val MAX_REPLIES = 100

    private var prefs: SharedPreferences? = null

    @Volatile
    var listener: (() -> Unit)? = null

    private val _visible = MutableStateFlow(false)
    /** Panel/gelembung sedang tampil (diisi OverlayService). */
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    private val _minimized = MutableStateFlow(false)
    val minimized: StateFlow<Boolean> = _minimized.asStateFlow()

    @Volatile
    var message: String = ""
        private set

    @Volatile
    var code: String = ""
        private set

    /** Arahan baru datang saat panel minimized (badge gelembung). */
    @Volatile
    var unread: Boolean = false
        private set

    private val replies = mutableListOf<OverlayReply>()
    private var nextReplyId = 1L

    /**
     * Status balasan terakhir (v0.7.5): panel menampilkan
     * "Terkirim HH:MM · menunggu Pablo" lalu "Dibaca Pablo
     * HH:MM" supaya user tahu chat panelnya sampai atau belum
     * (keluhan: balasan panel kadang tidak dijawab, tanpa sinyal
     * apa pun). Dipersist supaya restart tidak menghapus status.
     */
    @Volatile
    var replyStatus: OverlayReplyStatus = OverlayReplyStatus.NONE
        private set

    @Volatile
    var replyStatusAtMs: Long = 0L
        private set

    /** Balasan tertua yang terbuang karena antrean penuh (>100). */
    @Volatile
    var droppedReplies: Int = 0
        private set

    /** Aktivitas panel terakhir (pesan baru/balasan/interaksi). */
    @Volatile
    var lastPanelActivityMs: Long = System.currentTimeMillis()
        private set

    fun touchPanelActivity() {
        lastPanelActivityMs = System.currentTimeMillis()
    }

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        message = p.getString("message", "") ?: ""
        code = p.getString("code", "") ?: ""
        unread = p.getBoolean("unread", false)
        _minimized.value = p.getBoolean("minimized", false)
        nextReplyId = p.getLong("next_reply_id", 1L)
        replyStatus = try {
            OverlayReplyStatus.valueOf(
                p.getString("reply_status", "NONE") ?: "NONE"
            )
        } catch (e: Exception) {
            OverlayReplyStatus.NONE
        }
        replyStatusAtMs = p.getLong("reply_status_at", 0L)
        droppedReplies = p.getInt("dropped_replies", 0)
        lastPanelActivityMs = System.currentTimeMillis()
        replies.clear()
        try {
            val arr = JSONArray(p.getString("replies", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                replies.add(
                    OverlayReply(
                        id = o.optLong("id"),
                        tsMs = o.optLong("ts"),
                        kind = o.optString("kind", "free"),
                        text = o.optString("text", ""),
                    )
                )
            }
        } catch (e: Exception) {
            // Antrean rusak tidak boleh menjatuhkan app; mulai kosong.
            replies.clear()
        }
    }

    fun setVisible(value: Boolean) {
        _visible.value = value
    }

    fun isMinimized(): Boolean = _minimized.value

    @Synchronized
    fun setMinimized(value: Boolean) {
        _minimized.value = value
        prefs?.edit()?.putBoolean("minimized", value)?.apply()
        if (!value && unread) {
            // Panel dibuka lagi = arahan terbaca, badge hilang.
            unread = false
            prefs?.edit()?.putBoolean("unread", false)?.apply()
        }
        notifyListener()
    }

    /**
     * Asisten mengirim arahan baru. [newCode] null = code lama
     * dipertahankan; string kosong = code dibersihkan. Bila panel
     * sedang minimized, arahan ditandai unread untuk badge.
     */
    @Synchronized
    fun setMessage(newMessage: String, newCode: String?) {
        touchPanelActivity()
        message = newMessage
        if (newCode != null) code = newCode
        if (_minimized.value) unread = true
        prefs?.edit()
            ?.putString("message", message)
            ?.putString("code", code)
            ?.putBoolean("unread", unread)
            ?.apply()
        notifyListener()
    }

    /** User membalas dari panel (tombol cepat atau teks bebas). */
    @Synchronized
    fun addReply(kind: String, text: String): OverlayReply {
        val reply = OverlayReply(
            id = nextReplyId++,
            tsMs = System.currentTimeMillis(),
            kind = kind,
            text = text,
        )
        replies.add(reply)
        while (replies.size > MAX_REPLIES) {
            replies.removeAt(0)
            droppedReplies++
            // Terbuang karena penuh tidak boleh diam-diam.
            ServerState.log(
                "peringatan: antrean balasan panel penuh " +
                    "($MAX_REPLIES), balasan tertua terbuang " +
                    "(total terbuang $droppedReplies)"
            )
        }
        replyStatus = OverlayReplyStatus.WAITING
        replyStatusAtMs = reply.tsMs
        touchPanelActivity()
        persistReplies()
        persistReplyStatus()
        notifyListener()
        return reply
    }

    /**
     * Baca antrean balasan untuk asisten. drain=true (default di
     * tool) mengosongkan antrean sesudah dibaca supaya balasan yang
     * sama tidak terbaca dua kali.
     */
    @Synchronized
    fun readReplies(drain: Boolean): List<OverlayReply> {
        val out = replies.toList()
        if (drain && replies.isNotEmpty()) {
            replies.clear()
            // Panel berubah "Dibaca Pablo HH:MM" (listener).
            // Intip (drain=false) tidak menandai dibaca.
            replyStatus = OverlayReplyStatus.READ
            replyStatusAtMs = System.currentTimeMillis()
            persistReplies()
            persistReplyStatus()
            notifyListener()
        }
        return out
    }

    @Synchronized
    fun clearReplies(): Int {
        val count = replies.size
        if (count > 0) {
            replies.clear()
            replyStatus = OverlayReplyStatus.CLEARED
            replyStatusAtMs = System.currentTimeMillis()
            persistReplies()
            persistReplyStatus()
            notifyListener()
        }
        return count
    }

    private fun persistReplyStatus() {
        prefs?.edit()
            ?.putString("reply_status", replyStatus.name)
            ?.putLong("reply_status_at", replyStatusAtMs)
            ?.putInt("dropped_replies", droppedReplies)
            ?.apply()
    }

    @Synchronized
    fun pendingReplyCount(): Int = replies.size

    /** Geometri tersimpan untuk orientasi ("portrait"/"landscape"). */
    @Synchronized
    fun geometry(orientation: String): OverlayGeometry {
        val p = prefs ?: return OverlayGeometry()
        val prefix = "geo_$orientation"
        return OverlayGeometry(
            x = p.getInt("${prefix}_x", -1),
            y = p.getInt("${prefix}_y", -1),
            width = p.getInt("${prefix}_w", -1),
            height = p.getInt("${prefix}_h", -1),
            bubbleX = p.getInt("${prefix}_bx", -1),
            bubbleY = p.getInt("${prefix}_by", -1),
            opacity = p.getFloat(
                "${prefix}_opacity", OverlayGeometry.DEFAULT_OPACITY
            ).coerceIn(OverlayGeometry.MIN_OPACITY, OverlayGeometry.MAX_OPACITY),
        )
    }

    @Synchronized
    fun saveGeometry(orientation: String, geo: OverlayGeometry) {
        val prefix = "geo_$orientation"
        prefs?.edit()
            ?.putInt("${prefix}_x", geo.x)
            ?.putInt("${prefix}_y", geo.y)
            ?.putInt("${prefix}_w", geo.width)
            ?.putInt("${prefix}_h", geo.height)
            ?.putInt("${prefix}_bx", geo.bubbleX)
            ?.putInt("${prefix}_by", geo.bubbleY)
            ?.putFloat(
                "${prefix}_opacity",
                geo.opacity.coerceIn(
                    OverlayGeometry.MIN_OPACITY, OverlayGeometry.MAX_OPACITY
                ),
            )
            ?.apply()
    }

    private fun persistReplies() {
        val arr = JSONArray()
        for (r in replies) {
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("ts", r.tsMs)
                    .put("kind", r.kind)
                    .put("text", r.text)
            )
        }
        prefs?.edit()
            ?.putString("replies", arr.toString())
            ?.putLong("next_reply_id", nextReplyId)
            ?.apply()
    }

    private fun notifyListener() {
        try {
            listener?.invoke()
        } catch (e: Exception) {
            // Listener UI gagal tidak boleh menjatuhkan pemanggil.
        }
    }
}
