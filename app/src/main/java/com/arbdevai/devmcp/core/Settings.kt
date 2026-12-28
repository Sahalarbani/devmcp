package com.arbdevai.devmcp.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Setting privat aplikasi. Token MCP dan token tunnel hanya disimpan di
 * sini (SharedPreferences MODE_PRIVATE, allowBackup=false) dan tidak
 * pernah ditulis ke log atau repo.
 *
 * Token dinormalisasi saat disimpan (lihat TokenNormalizer): tempelan
 * kotor — whitespace di tengah, perintah install utuh dari dashboard —
 * dibersihkan di sini supaya yang tersimpan selalu tokennya saja.
 */
class Settings(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("devmcp", Context.MODE_PRIVATE)

    var mcpToken: String
        get() = prefs.getString(KEY_MCP_TOKEN, "") ?: ""
        set(value) = prefs.edit()
            .putString(KEY_MCP_TOKEN, TokenNormalizer.normalizeMcpToken(value)).apply()

    var tunnelToken: String
        get() = prefs.getString(KEY_TUNNEL_TOKEN, "") ?: ""
        set(value) = prefs.edit()
            .putString(KEY_TUNNEL_TOKEN, TokenNormalizer.normalizeTunnelToken(value)).apply()

    var autostart: Boolean
        get() = prefs.getBoolean(KEY_AUTOSTART, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTOSTART, value).apply()

    var autoStopEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_STOP, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_STOP, value).apply()

    var autoStopMinutes: Int
        get() = prefs.getInt(KEY_AUTO_STOP_MINUTES, 120)
        set(value) = prefs.edit().putInt(KEY_AUTO_STOP_MINUTES, value.coerceIn(5, 24 * 60)).apply()

    var batteryExemptionAsked: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_BATTERY_ASKED, value).apply()

    var storagePermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_STORAGE_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_STORAGE_ASKED, value).apply()

    /** Cek pembaruan otomatis saat Start (diam-diam, tanpa auto-download). */
    var autoCheckUpdate: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_UPDATE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK_UPDATE, value).apply()

    /**
     * Port server MCP lokal (bind 127.0.0.1 saja). Default 24711:
     * tidak terdaftar layanan populer dan di bawah rentang ephemeral
     * Linux (32768+) jadi tidak rebutan port keluar — 8000 terlalu
     * pasaran dan rawan bentrok. Berlaku pada Start berikutnya.
     * Instalasi lama yang update ikut pindah ke default ini karena
     * belum ada nilai tersimpan.
     */
    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = prefs.edit()
            .putInt(KEY_PORT, value.coerceIn(MIN_PORT, MAX_PORT)).apply()

    /**
     * Mode read-only (v0.3.2): saat ON, tool yang mengubah keadaan HP
     * ditolak (exec, tulis file, input, install, dll); tool baca tetap
     * jalan. Dibaca Tools pada tiap panggilan, jadi berlaku langsung
     * tanpa restart server.
     */
    var readOnly: Boolean
        get() = prefs.getBoolean(KEY_READ_ONLY, false)
        set(value) = prefs.edit().putBoolean(KEY_READ_ONLY, value).apply()

    /** Toggle tool berbahaya (v0.3.2), default ON = perilaku lama. */
    var allowExec: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_EXEC, true)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_EXEC, value).apply()

    var allowInput: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_INPUT, true)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_INPUT, value).apply()

    var allowInstall: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_INSTALL, true)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_INSTALL, value).apply()

    /** Toggle master ADB wireless ke HP lain (v0.4.0), default ON. */
    var allowAdb: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_ADB, true)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_ADB, value).apply()

    /**
     * Daftar perangkat ADB dikenal (JSON array host/port/status),
     * privat di SharedPreferences. Kode pairing dan kunci ADB tidak
     * pernah disimpan di sini.
     */
    var adbDevicesJson: String
        get() = prefs.getString(KEY_ADB_DEVICES, "[]") ?: "[]"
        set(value) = prefs.edit().putString(KEY_ADB_DEVICES, value).apply()

    /** Notifikasi sistem saat tunnel putus / tersambung lagi (v0.3.4). */
    var tunnelNotifications: Boolean
        get() = prefs.getBoolean(KEY_TUNNEL_NOTIFICATIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_TUNNEL_NOTIFICATIONS, value).apply()

    /**
     * Wake lock opsional pintar (v0.4.1, diubah v0.5.2): ON = partial
     * wake lock hanya ditahan saat layar mati dan server jalan;
     * layar menyala = dilepas (hemat baterai). Default OFF.
     */
    var wakeLockEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_LOCK, false)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_LOCK, value).apply()

    /**
     * Protokol transport tunnel cloudflared (v0.5.2): "auto"
     * (bawaan cloudflared, QUIC dengan fallback), "quic" (UDP), atau
     * "http2" (TCP, lebih tahan ISP/jaringan yang membuang paket
     * UDP — tunnel putus 30-40 detik 2026-12-16 karena QUIC
     * timeout). Diteruskan sebagai --protocol sebelum `run`;
     * berlaku saat Start berikutnya.
     */
    var tunnelProtocol: String
        get() = prefs.getString(KEY_TUNNEL_PROTOCOL, PROTOCOL_AUTO)
            ?.takeIf { it in TUNNEL_PROTOCOLS } ?: PROTOCOL_AUTO
        set(value) = prefs.edit()
            .putString(
                KEY_TUNNEL_PROTOCOL,
                if (value in TUNNEL_PROTOCOLS) value else PROTOCOL_AUTO,
            ).apply()

    /**
     * Jumlah connector (replica) cloudflared (v0.6.2): 1-4 proses
     * cloudflared terpisah dengan token tunnel yang sama — resmi
     * didukung Cloudflare, tiap replica membuka 4 koneksi edge
     * sendiri dan request paralel tersebar ke semua replica.
     * Plafon satu koneksi tunnel terukur ~875 KB/s di kabel;
     * replica jalan resmi melipatgandakannya. Default 1 (perilaku
     * lama); berlaku saat Start berikutnya.
     */
    var tunnelReplicas: Int
        get() = prefs.getInt(KEY_TUNNEL_REPLICAS, 1).coerceIn(1, MAX_TUNNEL_REPLICAS)
        set(value) = prefs.edit()
            .putInt(KEY_TUNNEL_REPLICAS, value.coerceIn(1, MAX_TUNNEL_REPLICAS))
            .apply()

    /**
     * Indikator kendali layar (v0.7.5): pill + ripple hanya saat
     * agen memerlukan layar HP. Default ON; mati = tidak ada
     * indikator dan jeda kendali layar tidak berlaku.
     */
    var screenIndicatorEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_INDICATOR, true)
        set(value) = prefs.edit()
            .putBoolean(KEY_SCREEN_INDICATOR, value).apply()

    /**
     * Server sedang jalan menurut niat user (v0.4.1, auto-restart):
     * true sesudah Start berhasil, false sesudah Stop manual,
     * auto-stop, atau Start gagal. Bila service dibunuh sistem
     * padahal ini true, service yang hidup lagi (START_STICKY)
     * menyalakan server + tunnel kembali sendiri.
     */
    var wasRunning: Boolean
        get() = prefs.getBoolean(KEY_WAS_RUNNING, false)
        set(value) = prefs.edit().putBoolean(KEY_WAS_RUNNING, value).apply()

    /**
     * Statistik perintah tool hari ini (v0.3.4): tanggal (yyyy-MM-dd)
     * + hitungan, direset otomatis saat tanggal berganti.
     */
    fun toolCallsToday(): Int {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
        return if (prefs.getString(KEY_TOOL_CALLS_DATE, "") == today) {
            prefs.getInt(KEY_TOOL_CALLS_COUNT, 0)
        } else {
            0
        }
    }

    fun recordToolCall(): Int {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
        val count = if (prefs.getString(KEY_TOOL_CALLS_DATE, "") == today) {
            prefs.getInt(KEY_TOOL_CALLS_COUNT, 0) + 1
        } else {
            1
        }
        prefs.edit()
            .putString(KEY_TOOL_CALLS_DATE, today)
            .putInt(KEY_TOOL_CALLS_COUNT, count)
            .apply()
        return count
    }

    /** Waktu crash report terakhir yang sudah disebut di log Start. */
    var lastCrashReportedMs: Long
        get() = prefs.getLong(KEY_LAST_CRASH_REPORTED, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_CRASH_REPORTED, value).apply()

    companion object {
        const val DEFAULT_PORT = 24711
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        const val PROTOCOL_AUTO = "auto"
        const val PROTOCOL_QUIC = "quic"
        const val PROTOCOL_HTTP2 = "http2"
        val TUNNEL_PROTOCOLS = listOf(PROTOCOL_AUTO, PROTOCOL_QUIC, PROTOCOL_HTTP2)

        /** Label protokol tunnel untuk UI/log. */
        fun tunnelProtocolLabel(value: String): String = when (value) {
            PROTOCOL_QUIC -> "QUIC"
            PROTOCOL_HTTP2 -> "HTTP2"
            else -> "Otomatis"
        }
        private const val KEY_MCP_TOKEN = "mcp_token"
        private const val KEY_TUNNEL_TOKEN = "tunnel_token"
        private const val KEY_AUTOSTART = "autostart"
        private const val KEY_AUTO_STOP = "auto_stop"
        private const val KEY_AUTO_STOP_MINUTES = "auto_stop_minutes"
        private const val KEY_BATTERY_ASKED = "battery_asked"
        private const val KEY_STORAGE_ASKED = "storage_asked"
        private const val KEY_AUTO_CHECK_UPDATE = "auto_check_update"
        private const val KEY_PORT = "port"
        private const val KEY_READ_ONLY = "read_only"
        private const val KEY_ALLOW_EXEC = "allow_exec"
        private const val KEY_ALLOW_INPUT = "allow_input"
        private const val KEY_ALLOW_INSTALL = "allow_install"
        private const val KEY_ALLOW_ADB = "allow_adb"
        private const val KEY_ADB_DEVICES = "adb_devices_json"
        private const val KEY_TUNNEL_NOTIFICATIONS = "tunnel_notifications"
        private const val KEY_WAKE_LOCK = "wake_lock"
        const val MAX_TUNNEL_REPLICAS = 4
        private const val KEY_TUNNEL_PROTOCOL = "tunnel_protocol"
        private const val KEY_TUNNEL_REPLICAS = "tunnel_replicas"
        private const val KEY_WAS_RUNNING = "was_running"
        private const val KEY_SCREEN_INDICATOR = "screen_indicator"
        private const val KEY_TOOL_CALLS_DATE = "tool_calls_date"
        private const val KEY_TOOL_CALLS_COUNT = "tool_calls_count"
        private const val KEY_LAST_CRASH_REPORTED = "last_crash_reported_ms"
    }
}
