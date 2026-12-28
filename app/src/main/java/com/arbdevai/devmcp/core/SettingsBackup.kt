package com.arbdevai.devmcp.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/**
 * Export/import pengaturan non-rahasia (v0.4.1) sebagai JSON lewat
 * SAF. Token MCP/tunnel, daftar perangkat ADB, dan statistik TIDAK
 * ikut export. Import divalidasi ketat sebelum diterapkan: file
 * tidak valid = error jelas dan tidak ada setting yang berubah.
 */
object SettingsBackup {

    const val FORMAT_VERSION = 1

    data class Data(
        val port: Int,
        val autostart: Boolean,
        val autoStopEnabled: Boolean,
        val autoStopMinutes: Int,
        val autoCheckUpdate: Boolean,
        val tunnelNotifications: Boolean,
        val wakeLockEnabled: Boolean,
        val tunnelProtocol: String,
        val tunnelReplicas: Int,
        val readOnly: Boolean,
        val allowExec: Boolean,
        val allowInput: Boolean,
        val allowInstall: Boolean,
        val allowAdb: Boolean,
        val screenIndicator: Boolean = true,
    )

    fun current(settings: Settings): Data = Data(
        port = settings.port,
        autostart = settings.autostart,
        autoStopEnabled = settings.autoStopEnabled,
        autoStopMinutes = settings.autoStopMinutes,
        autoCheckUpdate = settings.autoCheckUpdate,
        tunnelNotifications = settings.tunnelNotifications,
        wakeLockEnabled = settings.wakeLockEnabled,
        tunnelProtocol = settings.tunnelProtocol,
        tunnelReplicas = settings.tunnelReplicas,
        readOnly = settings.readOnly,
        allowExec = settings.allowExec,
        allowInput = settings.allowInput,
        allowInstall = settings.allowInstall,
        allowAdb = settings.allowAdb,
        screenIndicator = settings.screenIndicatorEnabled,
    )

    /** JSON export siap ditulis ke dokumen SAF pilihan user. */
    fun exportJson(settings: Settings): String {
        val data = current(settings)
        val body = JSONObject()
            .put("port", data.port)
            .put("autostart", data.autostart)
            .put("auto_stop_enabled", data.autoStopEnabled)
            .put("auto_stop_minutes", data.autoStopMinutes)
            .put("auto_check_update", data.autoCheckUpdate)
            .put("tunnel_notifications", data.tunnelNotifications)
            .put("wake_lock", data.wakeLockEnabled)
            .put("tunnel_protocol", data.tunnelProtocol)
            .put("tunnel_replicas", data.tunnelReplicas)
            .put("read_only", data.readOnly)
            .put("allow_exec", data.allowExec)
            .put("allow_input", data.allowInput)
            .put("allow_install", data.allowInstall)
            .put("allow_adb", data.allowAdb)
            .put("screen_indicator", data.screenIndicator)
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
            .format(Date())
        return JSONObject()
            .put("app", "devmcp")
            .put("version", FORMAT_VERSION)
            .put("exported_at", stamp)
            .put("settings", body)
            .toString(2)
    }

    /**
     * Parse + validasi file import. Melempar IllegalArgumentException
     * berbahasa Indonesia bila file bukan export DevMCP yang valid;
     * tidak ada setting yang diubah di sini.
     */
    fun parse(text: String): Data {
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "file bukan JSON yang valid; pilih file hasil export " +
                    "pengaturan DevMCP."
            )
        }
        if (root.optString("app", "") != "devmcp") {
            throw IllegalArgumentException(
                "file ini bukan export pengaturan DevMCP."
            )
        }
        val version = root.optInt("version", -1)
        if (version != FORMAT_VERSION) {
            throw IllegalArgumentException(
                "versi format export tidak dikenal ($version); " +
                    "export ulang dari DevMCP versi ini."
            )
        }
        val body = root.optJSONObject("settings")
            ?: throw IllegalArgumentException(
                "file export tidak berisi seksi settings."
            )
        fun bool(key: String): Boolean {
            val value = body.opt(key)
            return value as? Boolean ?: throw IllegalArgumentException(
                "setting \"$key\" harus boolean di file export."
            )
        }
        fun int(key: String): Int {
            return when (val value = body.opt(key)) {
                is Int -> value
                is Long -> value.toInt()
                else -> throw IllegalArgumentException(
                    "setting \"$key\" harus angka di file export."
                )
            }
        }
        // Protokol tunnel (v0.5.2): file export lama tidak punya
        // field ini -> Otomatis, bukan error. Nilai asing = error.
        fun tunnelProtocol(body: JSONObject): String {
            val value = body.opt("tunnel_protocol")
                ?: return Settings.PROTOCOL_AUTO
            val text = value as? String ?: throw IllegalArgumentException(
                "setting \"tunnel_protocol\" harus teks di file export."
            )
            if (text !in Settings.TUNNEL_PROTOCOLS) {
                throw IllegalArgumentException(
                    "tunnel_protocol di file export tidak dikenal: " +
                        "$text (harus auto/quic/http2)."
                )
            }
            return text
        }
        // Connector tunnel (v0.6.2): file export lama tidak punya
        // field ini -> 1. Di luar 1-4 = error.
        fun tunnelReplicas(body: JSONObject): Int {
            val value = body.opt("tunnel_replicas") ?: return 1
            val number = when (value) {
                is Int -> value
                is Long -> value.toInt()
                else -> throw IllegalArgumentException(
                    "setting \"tunnel_replicas\" harus angka di file export."
                )
            }
            if (number !in 1..Settings.MAX_TUNNEL_REPLICAS) {
                throw IllegalArgumentException(
                    "tunnel_replicas di file export di luar rentang " +
                        "1-${Settings.MAX_TUNNEL_REPLICAS}: $number."
                )
            }
            return number
        }
        // Indikator kendali layar (v0.7.5): export lama tidak
        // punya field ini -> ON. Nilai bukan boolean = error.
        fun screenIndicator(): Boolean {
            val value = body.opt("screen_indicator") ?: return true
            return value as? Boolean ?: throw IllegalArgumentException(
                "setting \"screen_indicator\" harus boolean di file export."
            )
        }
        val port = int("port")
        if (port !in Settings.MIN_PORT..Settings.MAX_PORT) {
            throw IllegalArgumentException(
                "port di file export di luar rentang " +
                    "${Settings.MIN_PORT}-${Settings.MAX_PORT}: $port."
            )
        }
        val autoStopMinutes = int("auto_stop_minutes")
        if (autoStopMinutes !in 5..(24 * 60)) {
            throw IllegalArgumentException(
                "auto_stop_minutes di file export tidak wajar: " +
                    "$autoStopMinutes (harus 5-${24 * 60})."
            )
        }
        return Data(
            port = port,
            autostart = bool("autostart"),
            autoStopEnabled = bool("auto_stop_enabled"),
            autoStopMinutes = autoStopMinutes,
            autoCheckUpdate = bool("auto_check_update"),
            tunnelNotifications = bool("tunnel_notifications"),
            wakeLockEnabled = bool("wake_lock"),
            tunnelProtocol = tunnelProtocol(body),
            tunnelReplicas = tunnelReplicas(body),
            readOnly = bool("read_only"),
            allowExec = bool("allow_exec"),
            allowInput = bool("allow_input"),
            allowInstall = bool("allow_install"),
            allowAdb = bool("allow_adb"),
            screenIndicator = screenIndicator(),
        )
    }

    /** Terapkan data import; berlaku seperti diubah manual di UI. */
    fun apply(settings: Settings, data: Data) {
        settings.port = data.port
        settings.autostart = data.autostart
        settings.autoStopEnabled = data.autoStopEnabled
        settings.autoStopMinutes = data.autoStopMinutes
        settings.autoCheckUpdate = data.autoCheckUpdate
        settings.tunnelNotifications = data.tunnelNotifications
        settings.wakeLockEnabled = data.wakeLockEnabled
        settings.tunnelProtocol = data.tunnelProtocol
        settings.tunnelReplicas = data.tunnelReplicas
        settings.readOnly = data.readOnly
        settings.allowExec = data.allowExec
        settings.allowInput = data.allowInput
        settings.allowInstall = data.allowInstall
        settings.allowAdb = data.allowAdb
        settings.screenIndicatorEnabled = data.screenIndicator
    }

    /**
     * Ringkasan perubahan untuk dialog konfirmasi import: hanya
     * setting yang nilainya beda dari sekarang, format
     * "Label: lama -> baru".
     */
    fun changeSummary(current: Data, incoming: Data): List<String> {
        fun boolText(value: Boolean): String = if (value) "ON" else "OFF"
        val lines = mutableListOf<String>()
        fun <T> add(label: String, old: T, new: T, format: (T) -> String = { it.toString() }) {
            if (old != new) lines += "$label: ${format(old)} -> ${format(new)}"
        }
        add("Port server", current.port, incoming.port)
        add("Autostart setelah boot", current.autostart, incoming.autostart, ::boolText)
        add("Auto-stop", current.autoStopEnabled, incoming.autoStopEnabled, ::boolText)
        add("Auto-stop (menit)", current.autoStopMinutes, incoming.autoStopMinutes)
        add("Cek pembaruan otomatis", current.autoCheckUpdate, incoming.autoCheckUpdate, ::boolText)
        add("Notifikasi tunnel", current.tunnelNotifications, incoming.tunnelNotifications, ::boolText)
        add("Jaga CPU tetap bangun", current.wakeLockEnabled, incoming.wakeLockEnabled, ::boolText)
        add("Protokol tunnel", current.tunnelProtocol, incoming.tunnelProtocol, Settings::tunnelProtocolLabel)
        add("Connector tunnel", current.tunnelReplicas, incoming.tunnelReplicas)
        add("Mode read-only", current.readOnly, incoming.readOnly, ::boolText)
        add("Izinkan exec", current.allowExec, incoming.allowExec, ::boolText)
        add("Izinkan input & ui_tap", current.allowInput, incoming.allowInput, ::boolText)
        add("Izinkan install_apk", current.allowInstall, incoming.allowInstall, ::boolText)
        add("Izinkan ADB", current.allowAdb, incoming.allowAdb, ::boolText)
        add("Indikator kendali layar", current.screenIndicator, incoming.screenIndicator, ::boolText)
        return lines
    }
}
