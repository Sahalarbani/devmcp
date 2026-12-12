package com.arbdevai.devmcp.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Penulis commands.log dengan format identik server Python lama:
 *   [HH:MM:SS] $ <perintah>
 *   <output stdout+stderr, dipotong 2000 karakter>
 *   [exit N]
 *   ---
 * dan baris catatan "[HH:MM:SS] <catatan>" untuk exec_bg.
 * Format ini dibaca parser dorongan log terminal, jangan diubah.
 *
 * baseDir adalah folder kerja (/sdcard/DevMCP bila izin akses semua
 * file diberikan, filesDir bila fallback), jadi log ada di
 * <folder kerja>/logs/commands.log dan job log di logs/jobs/.
 */
class CommandLog(private val baseDir: File) {
    val logFile: File = File(baseDir, "logs/commands.log")
    val jobsDir: File = File(baseDir, "logs/jobs")

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val stampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val lock = Any()

    fun ensureExists() {
        synchronized(lock) {
            try {
                logFile.parentFile?.mkdirs()
                jobsDir.mkdirs()
                // Rotasi juga dicek saat Start (v0.3.2): file yang
                // sudah melewati batas dari sesi sebelumnya diarsipkan
                // sebelum server menerima perintah pertama.
                rotateIfNeededLocked()
                if (!logFile.exists()) {
                    val stamp = synchronized(stampFormat) { stampFormat.format(Date()) }
                    logFile.writeText("# devbox-mcp command log — mulai $stamp\n")
                }
            } catch (e: Exception) {
                // Gagal membuat log tidak boleh menggagalkan server.
            }
        }
    }

    /**
     * Rotasi commands.log (v0.3.2): melewati 2 MB, file lama jadi
     * arsip satu generasi commands.log.1 (menimpa arsip sebelumnya)
     * dan file baru mulai kosong dengan header yang sama. Dipanggil
     * saat Start dan sebelum tiap penulisan. Harus di dalam lock.
     */
    private fun rotateIfNeededLocked() {
        try {
            if (!logFile.exists() || logFile.length() <= MAX_LOG_BYTES) return
            val archive = File(logFile.parentFile, "commands.log.1")
            if (archive.exists()) archive.delete()
            val renamed = logFile.renameTo(archive)
            if (!renamed) {
                // Rename gagal (mis. file dikunci proses lain):
                // kosongkan saja supaya log tidak tumbuh tanpa batas.
                logFile.writeText("")
            }
            val stamp = synchronized(stampFormat) { stampFormat.format(Date()) }
            logFile.writeText("# devbox-mcp command log — mulai $stamp\n")
            ServerState.log(
                "commands.log dirotasi ke commands.log.1 (melewati 2 MB)"
            )
        } catch (e: Exception) {
            // Rotasi gagal tidak boleh menggagalkan perintah/server.
        }
    }

    fun logCommand(command: String, stdout: String, stderr: String, exitCode: Int) {
        // Redaksi secret sebelum disimpan ke commands.log (file ini
        // didorong ke tab Terminal space Kesehatan).
        val safeCommand = SecretRedactor.redact(command)
        synchronized(lock) {
            try {
                logFile.parentFile?.mkdirs()
                rotateIfNeededLocked()
                val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
                var out = SecretRedactor.redact(stdout + stderr)
                if (out.length > 2000) {
                    out = out.substring(0, 2000) + "\n...[dipotong, total ${out.length} karakter]"
                }
                val sb = StringBuilder()
                sb.append("[").append(ts).append("] $ ").append(safeCommand).append("\n")
                sb.append(out)
                if (out.isNotEmpty() && !out.endsWith("\n")) sb.append("\n")
                sb.append("[exit ").append(exitCode).append("]\n---\n")
                logFile.appendText(sb.toString())
            } catch (e: Exception) {
                // Gagal nulis log tidak boleh menggagalkan perintah itu sendiri.
            }
        }
        ServerState.log("$ $safeCommand  [exit $exitCode]")
    }

    fun logNote(line: String) {
        val safeLine = SecretRedactor.redact(line)
        synchronized(lock) {
            try {
                logFile.parentFile?.mkdirs()
                rotateIfNeededLocked()
                val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
                logFile.appendText("[$ts] $safeLine\n")
            } catch (e: Exception) {
                // abaikan, sama seperti server lama
            }
        }
        ServerState.log(safeLine.lineSequence().firstOrNull() ?: safeLine)
    }

    companion object {
        /** Batas rotasi commands.log: 2 MB, arsip satu generasi. */
        const val MAX_LOG_BYTES = 2L * 1024 * 1024
    }
}
