package com.arbdevai.devmcp.core

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Menjalankan cloudflared terbundel (jniLibs/arm64-v8a/libcloudflared.so,
 * diekstrak ke nativeLibraryDir) lewat sesi su, supaya persiapan
 * environment dan proses cloudflared berada di mount namespace yang sama.
 *
 * Kenapa perlu persiapan (bug v0.1.0: cloudflared mati exit 255 seketika,
 * stderr-nya terfilter sehingga penyebab tidak terlihat):
 *  - Binary Go murni membaca /etc/resolv.conf untuk DNS. Di Android file
 *    itu tidak ada, resolver Go jatuh ke 127.0.0.1:53 dan pasti gagal
 *    ("no such host") saat mencari region edge Cloudflare.
 *  - Verifikasi TLS Go (crypto/x509) mencari CA sistem di
 *    /etc/ssl/certs yang juga tidak ada di Android, sehingga koneksi ke
 *    edge gagal "certificate signed by unknown authority".
 * Perbaikannya: bundel CA Mozilla (assets/cacert.pem) disalin ke
 * filesDir dan ditunjuk lewat SSL_CERT_FILE, HOME diarahkan ke filesDir,
 * dan /etc/resolv.conf dipastikan berisi nameserver (tulis langsung,
 * atau bind-mount dari /data/local/tmp) di dalam sesi su yang sama
 * sebelum exec cloudflared.
 *
 * Token tunnel diteruskan lewat environment TUNNEL_TOKEN yang di-export
 * dari stdin sesi su, bukan argv, supaya tidak terlihat di daftar proses.
 * Env TUNNEL_TOKEN memang dibaca cloudflared untuk `tunnel run`
 * (terverifikasi dari string binary resmi terpin).
 *
 * Semua baris stdout+stderr cloudflared diteruskan ke log app dengan
 * prefix "cloudflared:" — tidak ada lagi yang difilter. Status dibaca
 * dari log: "Registered tunnel connection" menaikkan hitungan koneksi,
 * "Connection terminated" menurunkannya. Bila proses mati sendiri
 * selagi service jalan, di-restart maks 5x dengan jeda 5 detik;
 * hitungan percobaan reset saat koneksi berhasil.
 */
class TunnelManager(private val context: Context) {
    private val shouldRun = AtomicBoolean(false)
    private val connections = AtomicInteger(0)
    private val restartAttempts = AtomicInteger(0)
    @Volatile
    private var process: Process? = null
    @Volatile
    private var cloudflaredPid: Long = -1
    @Volatile
    private var token: String = ""
    @Volatile
    private var prepared = false

    fun start(tunnelToken: String) {
        token = tunnelToken.trim()
        shouldRun.set(true)
        restartAttempts.set(0)
        prepared = false
        launch()
    }

    fun stop() {
        shouldRun.set(false)
        val proc = process
        process = null
        connections.set(0)
        if (cloudflaredPid > 0) {
            ProcessTree.killTree(cloudflaredPid, force = false)
            cloudflaredPid = -1
        }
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
        if (!prepared) {
            prepared = true
            logBinaryVersion(binary)
            copyCaBundle()
        }
        val caFile = File(context.filesDir, "cacert.pem")
        // Script persiapan + exec cloudflared dikirim lewat stdin su,
        // jadi token tidak pernah masuk argv.
        val script = buildString {
            append("export HOME=").append(shellQuote(context.filesDir.absolutePath)).append('\n')
            append("export SSL_CERT_FILE=").append(shellQuote(caFile.absolutePath)).append('\n')
            append("export TUNNEL_TOKEN=").append(shellQuote(token)).append('\n')
            append(RESOLV_SCRIPT)
            append("echo \"DEVMCP_CF_PID=\$\$\"\n")
            append("exec ").append(shellQuote(binary.absolutePath))
            append(" tunnel --no-autoupdate run --loglevel info\n")
        }
        val proc = try {
            ProcessBuilder("su")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            ServerState.update {
                it.copy(
                    tunnelState = TunnelState.ERROR,
                    lastError = "gagal menjalankan su untuk cloudflared: ${e.message}"
                )
            }
            ServerState.log("tunnel GAGAL start su: ${e.message}")
            scheduleRestart()
            return
        }
        try {
            OutputStreamWriter(proc.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(script)
                writer.flush()
            }
        } catch (e: Exception) {
            ServerState.log("tunnel GAGAL kirim script ke su: ${e.message}")
        }
        process = proc
        cloudflaredPid = -1
        connections.set(0)
        ServerState.update {
            it.copy(tunnelState = TunnelState.MENYAMBUNG, tunnelConnections = 0)
        }
        ServerState.log("tunnel menyambung")
        Thread { readLog(proc) }
            .apply { isDaemon = true; name = "devmcp-tunnel-log"; start() }
        Thread { watch(proc) }
            .apply { isDaemon = true; name = "devmcp-tunnel-watch"; start() }
    }

    /** Bukti binary bisa dieksekusi: jalankan --version, log baris pertamanya. */
    private fun logBinaryVersion(binary: File) {
        try {
            val proc = ProcessBuilder(binary.absolutePath, "--version")
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = context.filesDir.absolutePath
                }
                .start()
            val output = StringBuilder()
            val reader = Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { r ->
                        while (true) {
                            val line = r.readLine() ?: break
                            synchronized(output) { output.append(line).append('\n') }
                        }
                    }
                } catch (e: Exception) {
                    // stream ditutup
                }
            }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished) proc.destroyForcibly()
            reader.join(2000)
            val firstLine = synchronized(output) {
                output.toString().lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            }
            if (finished && proc.exitValue() == 0 && firstLine != null) {
                ServerState.log("cloudflared: $firstLine")
            } else {
                ServerState.log(
                    "cloudflared --version gagal (exit " +
                        "${if (finished) proc.exitValue() else "timeout"}): " +
                        (firstLine ?: "tanpa output")
                )
            }
        } catch (e: Exception) {
            ServerState.log("cloudflared --version tidak bisa dieksekusi: ${e.message}")
        }
    }

    /** Salin bundel CA Mozilla dari assets ke filesDir (untuk SSL_CERT_FILE). */
    private fun copyCaBundle() {
        val dest = File(context.filesDir, "cacert.pem")
        try {
            val bytes = context.assets.open("cacert.pem").use { it.readBytes() }
            if (!dest.exists() || dest.length() != bytes.size.toLong()) {
                dest.writeBytes(bytes)
            }
            ServerState.log("cloudflared: bundel CA siap (${dest.length()} byte)")
        } catch (e: Exception) {
            ServerState.log("cloudflared: GAGAL salin bundel CA: ${e.message}")
        }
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
        val trimmed = line.trim()
        if (trimmed.startsWith("DEVMCP_CF_PID=")) {
            cloudflaredPid = trimmed.removePrefix("DEVMCP_CF_PID=").trim().toLongOrNull() ?: -1
            return
        }
        if (trimmed.isEmpty()) return
        if (trimmed.startsWith("resolv.conf")) {
            ServerState.log(trimmed.take(400))
            return
        }
        // Semua baris diteruskan apa adanya; bug v0.1.0 tidak terlihat
        // penyebabnya karena baris fatal ikut terfilter di sini.
        ServerState.log("cloudflared: ${trimmed.take(400)}")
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
        }
    }

    private fun watch(proc: Process) {
        val exitCode = try {
            proc.waitFor()
        } catch (e: Exception) {
            -1
        }
        if (process === proc) process = null
        cloudflaredPid = -1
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
                        "Lihat baris cloudflared: di log untuk penyebabnya, " +
                        "lalu Stop dan Start lagi."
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

        /**
         * Pastikan /etc/resolv.conf berisi nameserver, di sesi su yang
         * sama dengan cloudflared (bind-mount hanya terlihat di mount
         * namespace sesi ini). Urutan usaha: sudah ada -> tulis langsung
         * -> bind-mount file -> bind-mount salinan direktori /etc.
         * Hasil akhir selalu di-echo supaya terlihat di log app.
         */
        private val RESOLV_SCRIPT = """
            if grep -q '^nameserver' /etc/resolv.conf 2>/dev/null; then
              echo "resolv.conf sudah ada: ${'$'}(tr '\n' ' ' < /etc/resolv.conf)"
            else
              mkdir -p /data/local/tmp/devmcp
              printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > /data/local/tmp/devmcp/resolv.conf
              chmod 644 /data/local/tmp/devmcp/resolv.conf
              if printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > /etc/resolv.conf 2>/dev/null && grep -q '^nameserver' /etc/resolv.conf 2>/dev/null; then
                echo "resolv.conf ditulis langsung ke /etc/resolv.conf"
              elif touch /etc/resolv.conf 2>/dev/null && mount -o bind /data/local/tmp/devmcp/resolv.conf /etc/resolv.conf 2>/dev/null && grep -q '^nameserver' /etc/resolv.conf 2>/dev/null; then
                echo "resolv.conf bind-mount file ke /etc/resolv.conf"
              else
                rm -rf /data/local/tmp/devmcp/etc
                mkdir -p /data/local/tmp/devmcp/etc
                cp -a /system/etc/. /data/local/tmp/devmcp/etc/ 2>/dev/null || cp -r /system/etc/. /data/local/tmp/devmcp/etc/ 2>/dev/null
                printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > /data/local/tmp/devmcp/etc/resolv.conf
                if mount -o bind /data/local/tmp/devmcp/etc /etc 2>/dev/null && grep -q '^nameserver' /etc/resolv.conf 2>/dev/null; then
                  echo "resolv.conf bind-mount direktori /etc"
                else
                  echo "resolv.conf GAGAL dibuat, isi sekarang: ${'$'}(cat /etc/resolv.conf 2>&1 | tr '\n' ' ')"
                fi
              fi
            fi
        """.trimIndent() + "\n"
    }
}
