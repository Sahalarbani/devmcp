package com.arbdevai.devmcp.core

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File

/**
 * Log peristiwa ADB wireless (v0.6.1) ke log UI + commands.log.
 *
 * Latar: log UI lama hanya menangkap start server/tunnel dan
 * perintah exec agen; aksi ADB wireless dari UI (pairing sukses,
 * percobaan connect) tidak tercatat sama sekali, jadi kejadian
 * 2026-12-17 tidak bisa didiagnosis dari log DevMCP — harus
 * membandingkan log DrxTool. Sekarang setiap peristiwa penting
 * dicatat satu baris ringkas pola DrxTool supaya gampang
 * dibandingkan: D/Pairing, D/ConnectDisc, I/ADB, E/ADB.
 *
 * Kode pairing 6 digit dan token TIDAK PERNAH dicatat di sini;
 * pemanggil hanya mengirim host, port, dan alasan hasil yang
 * sudah diterjemahkan. Baris tetap melewati SecretRedactor lewat
 * CommandLog.logNote (commands.log + log UI sekaligus).
 */
object AdbLog {
    @Volatile
    private var commandLog: CommandLog? = null

    /** Dipanggil service saat Start dengan CommandLog yang sama
     *  dipakai tool, supaya satu file satu penulis. */
    fun attach(log: CommandLog) {
        commandLog = log
    }

    /**
     * Cadangan bila form ADB dipakai sebelum server pernah Start:
     * folder kerja yang sama seperti service (/sdcard/DevMCP bila
     * izin akses semua file diberikan, filesDir bila fallback),
     * supaya peristiwa ADB tetap masuk commands.log yang sama.
     */
    fun attachFallback(context: Context) {
        if (commandLog != null) return
        val granted = Build.VERSION.SDK_INT >= 30 &&
            Environment.isExternalStorageManager()
        val baseDir = if (granted) {
            File("/sdcard/DevMCP")
        } else {
            context.applicationContext.filesDir
        }
        commandLog = CommandLog(baseDir).also { it.ensureExists() }
    }

    fun d(tag: String, message: String) = write("D", tag, message)

    fun i(tag: String, message: String) = write("I", tag, message)

    fun e(tag: String, message: String) = write("E", tag, message)

    private fun write(level: String, tag: String, message: String) {
        // Satu baris per peristiwa, dibatasi supaya alasan gagal
        // yang panjang tidak membanjiri log.
        var line = "$level/$tag " +
            message.replace(Regex("\\s+"), " ").trim()
        if (line.length > 300) line = line.substring(0, 300) + "…"
        val log = commandLog
        if (log != null) {
            log.logNote(line)
        } else {
            ServerState.log(line)
        }
    }
}
