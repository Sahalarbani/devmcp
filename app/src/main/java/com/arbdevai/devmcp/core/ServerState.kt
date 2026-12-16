package com.arbdevai.devmcp.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class TunnelState { MATI, MENYAMBUNG, TERSAMBUNG, ERROR }

data class ServerStatus(
    val running: Boolean = false,
    val startedAtMs: Long = 0L,
    val tunnelState: TunnelState = TunnelState.MATI,
    val tunnelConnections: Int = 0,
    // Protokol tunnel aktif (v0.5.2): setting saat launch, lalu
    // protokol sebenarnya dari baris Registered cloudflared.
    val tunnelProtocol: String = Settings.PROTOCOL_AUTO,
    val rootOk: Boolean? = null,
    val jobsRunning: Int = 0,
    val lastError: String? = null,
    // Folder kerja aktif (diisi service saat Start): /sdcard/DevMCP
    // bila izin akses semua file diberikan, filesDir bila fallback.
    val workDirPath: String = "",
    // Port aktif server (diisi service saat Start dari Settings.port).
    val port: Int = Settings.DEFAULT_PORT,
    // Baterai terkini (v0.3.4, diisi receiver service saat jalan).
    val batteryLevel: Int? = null,
    val batteryCharging: Boolean = false,
    // Waktu tunnel mulai tersambung (0 = belum tersambung), untuk
    // uptime tunnel di statistik tab Server.
    val tunnelConnectedSinceMs: Long = 0L,
    // Jumlah perintah tool hari ini (statistik tab Server).
    val toolCallsToday: Int = 0,
    // Daftar job background terakhir untuk UI (baru di depan).
    val jobs: List<JobInfo> = emptyList(),
) {
    /** Baterai rendah: <=20% dan tidak dicas (peringatan v0.3.4). */
    val batteryWarning: Boolean
        get() = batteryLevel != null && batteryLevel <= 20 && !batteryCharging
}

/** Ringkasan satu job background untuk daftar di tab Server. */
data class JobInfo(
    val id: String,
    val command: String,
    val status: String, // running / done / failed / killed
    val startedAtMs: Long,
    val exitCode: Int? = null,
)

/**
 * Keadaan server yang dibaca UI. Service yang menulis, UI yang membaca.
 * Log UI adalah ring buffer baris berstempel waktu; baris baru ditambahkan
 * di akhir supaya UI cukup menggambar ulang baris yang berubah.
 */
object ServerState {
    private val _status = MutableStateFlow(ServerStatus())
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    private val _logLines = MutableStateFlow<List<String>>(emptyList())
    val logLines: StateFlow<List<String>> = _logLines.asStateFlow()

    /**
     * Nomor urut baris error (klasifikasi LogClassifier ERROR) sejak
     * proses app jalan. UI membandingkannya dengan nilai saat tab Log
     * terakhir dibuka untuk badge error (v0.3.2); baris sebelum app
     * dibuka tidak terhitung karena penghitung mulai dari 0 dan
     * buffer kosong.
     */
    private val _errorSeq = MutableStateFlow(0L)
    val errorSeq: StateFlow<Long> = _errorSeq.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private const val MAX_LOG_LINES = 300

    fun update(transform: (ServerStatus) -> ServerStatus) {
        _status.update(transform)
    }

    /** Kosongkan buffer tampilan log (tombol Bersihkan di tab Log). */
    fun clearLog() {
        _logLines.value = emptyList()
    }

    fun log(message: String) {
        val stamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        // Redaksi secret sebelum baris masuk buffer UI / tombol Salin log.
        val line = "[$stamp] ${SecretRedactor.redact(message)}"
        _logLines.update { current ->
            val next = current + line
            if (next.size > MAX_LOG_LINES) next.subList(next.size - MAX_LOG_LINES, next.size)
            else next
        }
        if (LogClassifier.classify(line) == LogKind.ERROR) {
            _errorSeq.update { it + 1 }
        }
    }
}
