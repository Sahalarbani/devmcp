package com.arbdevai.devmcp.core

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Menjalankan cloudflared terbundel (jniLibs/arm64-v8a/libcloudflared.so,
 * diekstrak ke nativeLibraryDir) sebagai proses anak service.
 * Token tunnel diteruskan lewat environment TUNNEL_TOKEN, bukan argv,
 * supaya tidak terlihat di daftar proses.
 *
 * Status dibaca dari log cloudflared: "Registered tunnel connection"
 * menaikkan hitungan koneksi, "Connection terminated" menurunkannya.
 * Bila proses mati sendiri selagi service jalan, di-restart maks 5x
 * dengan jeda 5 detik; hitungan percobaan reset saat koneksi berhasil.
 */
class TunnelManager(private val context: Context) {
    private val shouldRun = AtomicBoolean(false)
    private val connections = AtomicInteger(0)
    private val restartAttempts = AtomicInteger(0)
    @Volatile
    private var process: Process? = null
    @Volatile
    private var token: String = ""

    fun start(tunnelToken: String) {
        token = tunnelToken
        shouldRun.set(true)
        restartAttempts.set(0)
        launch()
    }

    fun stop() {
        shouldRun.set(false)
        val proc = process
        process = null
        connections.set(0)
        if (proc != null && proc.isAlive) {
            proc.destroy()
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        }
        ServerState.update {
            it.copy(tunnelState = TunnelState.MATI, tunnelConnections = 0)
        }
    }

    private fun launch() {
        if (!shouldRun.get()) return
        val binary = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")
        if (!binary.exists()) {
            ServerState.update {
                it.copy(
                    tunnelState = TunnelState.ERROR,
                    lastError = "binary cloudflared tidak ditemukan di APK " +
                        "(${binary.absolutePath}). Install ulang APK DevMCP."
                )
            }
            ServerState.log("tunnel GAGAL: libcloudflared.so tidak ada")
            return
        }
        if (!binary.canExecute()) {
            binary.setExecutable(true, false)
        }
        val proc = try {
            ProcessBuilder(binary.absolutePath, "tunnel", "--no-autoupdate", "run")
                .redirectErrorStream(true)
                .apply { environment()["TUNNEL_TOKEN"] = token }
                .start()
        } catch (e: Exception) {
            ServerState.update {
                it.copy(
                    tunnelState = TunnelState.ERROR,
                    lastError = "gagal menjalankan cloudflared: ${e.message}"
                )
            }
            ServerState.log("tunnel GAGAL start: ${e.message}")
            scheduleRestart()
            return
        }
        process = proc
        connections.set(0)
        ServerState.update {
            it.copy(tunnelState = TunnelState.MENYAMBUNG, tunnelConnections = 0)
        }
        ServerState.log("tunnel menyambung (pid ${proc.pid()})")
        Thread { readLog(proc) }
            .apply { isDaemon = true; name = "devmcp-tunnel-log"; start() }
        Thread { watch(proc) }
            .apply { isDaemon = true; name = "devmcp-tunnel-watch"; start() }
    }

    private fun readLog(proc: Process) {
        try {
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    handleLogLine(line)
                }
            }
        } catch (e: Exception) {
            // stream ditutup saat proses berhenti
        }
    }

    private fun handleLogLine(line: String) {
        when {
            line.contains("Registered tunnel connection") -> {
                val count = connections.incrementAndGet()
                restartAttempts.set(0)
                ServerState.update {
                    it.copy(tunnelState = TunnelState.TERSAMBUNG, tunnelConnections = count)
                }
                ServerState.log("tunnel tersambung ($count koneksi)")
            }
            line.contains("Connection terminated") -> {
                val count = connections.updateAndGet { maxOf(0, it - 1) }
                if (shouldRun.get()) {
                    ServerState.update {
                        it.copy(
                            tunnelState = if (count > 0) TunnelState.TERSAMBUNG
                            else TunnelState.MENYAMBUNG,
                            tunnelConnections = count,
                        )
                    }
                }
                ServerState.log("tunnel koneksi putus (sisa $count)")
            }
            line.contains("ERR") || line.contains("error", ignoreCase = true) &&
                line.contains("failed", ignoreCase = true) -> {
                ServerState.log("tunnel: ${line.trim().take(300)}")
            }
            // Baris log cloudflared lain tidak ditampilkan supaya log UI bersih.
        }
    }

    private fun watch(proc: Process) {
        val exitCode = try {
            proc.waitFor()
        } catch (e: Exception) {
            -1
        }
        if (process === proc) process = null
        connections.set(0)
        if (!shouldRun.get()) return
        ServerState.log("tunnel proses berhenti (exit $exitCode)")
        ServerState.update {
            it.copy(tunnelState = TunnelState.ERROR, tunnelConnections = 0)
        }
        scheduleRestart()
    }

    private fun scheduleRestart() {
        if (!shouldRun.get()) return
        val attempt = restartAttempts.incrementAndGet()
        if (attempt > MAX_RESTARTS) {
            ServerState.update {
                it.copy(
                    tunnelState = TunnelState.ERROR,
                    lastError = "cloudflared berhenti berulang kali ($MAX_RESTARTS percobaan). " +
                        "Cek token tunnel dan koneksi internet, lalu Stop dan Start lagi."
                )
            }
            ServerState.log("tunnel menyerah setelah $MAX_RESTARTS percobaan restart")
            return
        }
        ServerState.log("tunnel restart percobaan $attempt/$MAX_RESTARTS dalam 5 detik")
        Thread {
            try {
                Thread.sleep(5000)
            } catch (e: InterruptedException) {
                return@Thread
            }
            if (shouldRun.get() && process == null) launch()
        }.apply { isDaemon = true; name = "devmcp-tunnel-restart"; start() }
    }

    companion object {
        private const val MAX_RESTARTS = 5
    }
}
