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

    companion object {
        const val DEFAULT_PORT = 24711
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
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
    }
}
