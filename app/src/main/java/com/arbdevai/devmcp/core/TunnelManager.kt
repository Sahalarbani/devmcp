package com.arbdevai.devmcp.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.system.Os
import androidx.core.app.NotificationCompat
import com.arbdevai.devmcp.MainActivity
import com.arbdevai.devmcp.R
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
 * Token tunnel ditulis ke file privat filesDir (chmod 600) dan
 * diteruskan lewat --token-file, BUKAN environment TUNNEL_TOKEN dan
 * bukan argv: help cloudflared mencetak nilai default --token yang
 * berasal dari env TUNNEL_TOKEN, sehingga token bocor ke log app
 * (terbukti di v0.2.1, log HP user 2026-12-12). Sebagai lapis kedua,
 * semua baris log melewati SecretRedactor sebelum ditampilkan/disimpan.
 *
 * Posisi flag mengikuti help cloudflared 2026.12.0 (`cloudflared
 * tunnel [tunnel command options] run [subcommand options]`):
 * --no-autoupdate dan --loglevel adalah TUNNEL COMMAND OPTIONS, wajib
 * sebelum `run`; --token-file adalah SUBCOMMAND OPTION, sesudah `run`.
 * v0.1.1 salah menaruh --loglevel sesudah `run` sehingga cloudflared
 * berhenti dengan "flag provided but not defined: -loglevel" (help
 * tercetak, exit 0). v0.1.0 belum memakai --loglevel sama sekali;
 * exit 255 waktu itu kegagalan lain yang stderr-nya terfilter.
 *
 * Semua baris stdout+stderr cloudflared diteruskan ke log app dengan
 * prefix "cloudflared:" — tidak ada lagi yang difilter. Status dibaca
 * dari log: "Registered tunnel connection" menaikkan hitungan koneksi,
 * "Connection terminated" menurunkannya. Bila proses mati sendiri
 * selagi service jalan, di-restart maks 5x dengan jeda 5 detik;
 * hitungan percobaan reset saat koneksi berhasil.
 *
 * Token tahan tempelan kotor (v0.2.3): token dinormalisasi dan
 * divalidasi formatnya secara lokal (base64 -> JSON {a,t,s}, lihat
 * TokenNormalizer) sebelum cloudflared dijalankan. Token tidak valid
 * -> tunnel ERROR dengan pesan jelas, cloudflared tidak dijalankan.
 * Bila cloudflared tetap membalas "Provided Tunnel token is not
 * valid" (format lolos tapi token ditolak, mis. sudah di-rotate),
 * restart loop dihentikan — kegagalan itu tidak sembuh sendiri.
 * Panjang token + 4 awal + 4 akhir (tersamar) selalu di-log supaya
 * tempelan terpotong terlihat tanpa membocorkan token.
 */
class TunnelManager(private val context: Context) {
    /**
     * Satu connector (replica) cloudflared (v0.6.2): proses, pid,
     * hitungan koneksi, dan percobaan restart sendiri-sendiri.
     * Jumlah replica dari Settings.tunnelReplicas (1-4, default 1 =
     * perilaku lama persis). Total koneksi UI = jumlah semua replica.
     */
    private inner class Replica(val index: Int) {
        val connections = AtomicInteger(0)
        val restartAttempts = AtomicInteger(0)
        @Volatile var process: Process? = null
        @Volatile var pid: Long = -1
        @Volatile var launchAtMs = 0L
        @Volatile var lastConnectedAtMs = 0L
        val label: String get() = if (replicas.size > 1) "#${index + 1}" else ""
    }

    private val shouldRun = AtomicBoolean(false)
    // Log resolv.conf cukup sekali per Start (v0.7.2: 4 replica
    // mencetak baris yang sama + spam rm membanjiri log).
    private val resolvLogShown = AtomicBoolean(false)
    @Volatile
    private var replicas: List<Replica> = emptyList()
    @Volatile
    private var tokenFile: File? = null

    private fun totalConnections(): Int = replicas.sumOf { it.connections.get() }
    @Volatile
    private var token: String = ""
    @Volatile
    private var prepared = false
    @Volatile
    private var tokenRejected = false
    // Watchdog + notifikasi (v0.3.4).
    @Volatile
    private var everConnected = false
    @Volatile
    private var dropNotified = false
    private val settings = Settings(context)

    fun start(tunnelToken: String) {
        // Normalisasi lapis kedua (Settings sudah menormalisasi saat
        // disimpan): buang semua whitespace, ekstrak substring token
        // dari tempelan kotor seperti perintah install utuh.
        token = TokenNormalizer.normalizeTunnelToken(tunnelToken)
        SecretRedactor.register(token)
        tokenRejected = false
        prepared = false
        if (!TokenNormalizer.isValidTunnelToken(token)) {
            // Format token rusak (tempelan terpotong / teks ekstra):
            // cloudflared pasti menolaknya, jadi jangan dijalankan dan
            // jangan masuk restart loop. Pesan jelas + log tersamar
            // supaya user tahu harus menyalin ulang tokennya saja.
            shouldRun.set(false)
            val message = "token tunnel formatnya tidak valid " +
                "(${token.length} karakter) — salin ulang token dari " +
                "dashboard Cloudflare, tempel tokennya saja"
            ServerState.update {
                it.copy(
                    tunnelState = TunnelState.ERROR,
                    tunnelConnections = 0,
                    lastError = message,
                )
            }
            ServerState.log("tunnel GAGAL: $message")
            ServerState.log("token tunnel tersamar: ${TokenNormalizer.mask(token)}")
            return
        }
        shouldRun.set(true)
        resolvLogShown.set(false)
        everConnected = false
        dropNotified = false
        tokenFile = null
        replicas = (0 until settings.tunnelReplicas).map { Replica(it) }
        ServerState.log("token tunnel diterima: ${TokenNormalizer.mask(token)}")
        if (replicas.size > 1) {
            ServerState.log(
                "tunnel memakai ${replicas.size} connector (replica) " +
                    "dengan token yang sama"
            )
        }
        replicas.forEach { launch(it) }
        Thread { watchdog() }
            .apply { isDaemon = true; name = "devmcp-tunnel-watchdog"; start() }
    }

    fun stop() {
        shouldRun.set(false)
        for (replica in replicas) {
            val proc = replica.process
            replica.process = null
            replica.connections.set(0)
            if (replica.pid > 0) {
                ProcessTree.killTree(replica.pid, force = false)
                replica.pid = -1
            }
            if (proc != null && proc.isAlive) {
                proc.destroy()
                if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
        replicas = emptyList()
        ServerState.update {
            it.copy(
                tunnelState = TunnelState.MATI,
                tunnelConnections = 0,
                tunnelConnectedSinceMs = 0L,
            )
        }
    }

    /**
     * Watchdog tunnel (v0.3.4): cloudflared bisa hidup tapi zombie
     * (proses jalan, tidak ada koneksi terdaftar, request tidak
     * sampai). Bila proses hidup dan koneksi 0 selama lebih dari
     * [WATCHDOG_GRACE_MS] sejak launch / terakhir tersambung, proses
     * dimatikan supaya watch() me-restart dengan backoff (batas
     * percobaan yang sama, reset saat tersambung). Tunnel sehat
     * (koneksi >= 1) tidak pernah disentuh.
     */
    private fun watchdog() {
        while (shouldRun.get()) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            } catch (e: InterruptedException) {
                return
            }
            if (!shouldRun.get() || tokenRejected) continue
            for (replica in replicas) {
                val proc = replica.process ?: continue
                if (!proc.isAlive) continue
                if (replica.connections.get() > 0) {
                    replica.lastConnectedAtMs = System.currentTimeMillis()
                    continue
                }
                val sinceMs = maxOf(replica.launchAtMs, replica.lastConnectedAtMs)
                val silentMs = System.currentTimeMillis() - sinceMs
                if (silentMs < WATCHDOG_GRACE_MS) continue
                ServerState.log(
                    "peringatan: watchdog tunnel${replica.label}, cloudflared hidup tapi " +
                        "0 koneksi selama ${silentMs / 1000} detik, restart cloudflared"
                )
                // Beri proses baru masa tenggang penuh; watch() yang
                // menangani restart + backoff + batas percobaan.
                replica.lastConnectedAtMs = System.currentTimeMillis()
                if (replica.pid > 0) {
                    ProcessTree.killTree(replica.pid, force = false)
                }
                proc.destroy()
            }
        }
    }

    /**
     * Notifikasi sistem tunnel putus / tersambung lagi (v0.3.4).
     * Hanya transisi sesudah pernah tersambung; Start/Stop manual
     * user tidak dinotifikasi (stop() mematikan shouldRun duluan).
     * Bisa dimatikan di Pengaturan (Settings.tunnelNotifications).
     */
    private fun notifyTunnel(connected: Boolean, detail: String) {
        if (!settings.tunnelNotifications) return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                TUNNEL_CHANNEL_ID,
                "Tunnel DevMCP",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = "Tunnel putus / tersambung lagi" }
            manager.createNotificationChannel(channel)
            val openIntent = PendingIntent.getActivity(
                context,
                2,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, TUNNEL_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(
                    if (connected) "Tunnel DevMCP tersambung lagi"
                    else "Tunnel DevMCP putus"
                )
                .setContentText(detail)
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .build()
            manager.notify(TUNNEL_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            // notifikasi gagal tidak boleh mengganggu tunnel
        }
    }

    private fun launch(replica: Replica) {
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
        // File token ditulis sekali untuk semua replica (isi sama);
        // menulis bersamaan dari beberapa launch bisa saling menimpa.
        val tf = tokenFile ?: writeTokenFile().also { tokenFile = it }
        if (tf == null) {
            ServerState.update {
                it.copy(
                    tunnelState = TunnelState.ERROR,
                    lastError = "gagal menulis file token tunnel di penyimpanan app. " +
                        "Coba Stop lalu Start lagi."
                )
            }
            scheduleRestart(replica)
            return
        }
        // Script persiapan + exec cloudflared dikirim lewat stdin su.
        // Token tidak lewat argv dan tidak lewat env TUNNEL_TOKEN
        // (help cloudflared mencetak nilai default --token dari env
        // itu ke log); token ada di file privat chmod 600 dan
        // diteruskan lewat --token-file. Env TUNNEL_TOKEN di-unset
        // supaya tidak ada sisa dari environment mana pun.
        // Posisi flag: --no-autoupdate + --loglevel + --protocol
        // sebelum `run` (tunnel command options, --protocol menurut
        // docs Cloudflare: cloudflared tunnel --protocol <auto|quic|
        // http2> run), --token-file sesudah `run` (subcommand option).
        // Lihat KDoc kelas ini. Protokol dibaca dari setting tiap
        // launch, jadi restart watchdog/otomatis memakai nilai
        // terbaru; perubahan setting berlaku Start berikutnya karena
        // proses yang jalan tidak disentuh.
        val protocol = settings.tunnelProtocol
        val script = buildString {
            append("export HOME=").append(shellQuote(context.filesDir.absolutePath)).append('\n')
            append("export SSL_CERT_FILE=").append(shellQuote(caFile.absolutePath)).append('\n')
            append("unset TUNNEL_TOKEN\n")
            append(RESOLV_SCRIPT)
            append("echo \"DEVMCP_CF_PID=\$\$\"\n")
            append("exec ").append(shellQuote(binary.absolutePath))
            append(" tunnel --no-autoupdate --loglevel info --protocol ")
            append(protocol)
            append(" run --token-file ")
            append(shellQuote(tf.absolutePath)).append('\n')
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
            scheduleRestart(replica)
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
        replica.process = proc
        replica.pid = -1
        replica.connections.set(0)
        replica.launchAtMs = System.currentTimeMillis()
        replica.lastConnectedAtMs = replica.launchAtMs
        ServerState.update {
            it.copy(
                tunnelState = if (totalConnections() > 0) {
                    TunnelState.TERSAMBUNG
                } else {
                    TunnelState.MENYAMBUNG
                },
                tunnelConnections = totalConnections(),
                tunnelProtocol = protocol,
            )
        }
        ServerState.log(
            "tunnel${replica.label} menyambung " +
                "(protokol ${Settings.tunnelProtocolLabel(protocol)})"
        )
        Thread { readLog(proc, replica) }
            .apply { isDaemon = true; name = "devmcp-tunnel-log"; start() }
        Thread { watch(proc, replica) }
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

    /**
     * Tulis token tunnel ke file privat filesDir (chmod 600) untuk
     * --token-file. cloudflared jalan sebagai root via su, jadi tetap
     * bisa membaca file milik app ini. Token dinormalisasi ulang
     * sebelum ditulis (lapis terakhir) dan tidak pernah di-log.
     */
    private fun writeTokenFile(): File? {
        val file = File(context.filesDir, "tunnel-token")
        return try {
            file.writeText(TokenNormalizer.normalizeTunnelToken(token), Charsets.UTF_8)
            try {
                Os.chmod(file.absolutePath, 0b110_000_000) // 0600
            } catch (e: Exception) {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
                file.setExecutable(false, false)
            }
            file
        } catch (e: Exception) {
            ServerState.log("tunnel GAGAL tulis file token: ${e.message}")
            null
        }
    }

    private fun readLog(proc: Process, replica: Replica) {
        try {
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    handleLogLine(line, replica)
                }
            }
        } catch (e: Exception) {
            // stream ditutup saat proses berhenti
        }
    }

    private fun handleLogLine(line: String, replica: Replica) {
        val trimmed = line.trim()
        if (trimmed.startsWith("DEVMCP_CF_PID=")) {
            replica.pid = trimmed.removePrefix("DEVMCP_CF_PID=").trim().toLongOrNull() ?: -1
            return
        }
        if (trimmed.isEmpty()) return
        if (trimmed.startsWith("resolv.conf")) {
            if (resolvLogShown.compareAndSet(false, true)) {
                ServerState.log(trimmed.take(400))
            }
            return
        }
        // Spam persiapan /etc (rm file .rc tidak ada) bukan error
        // tunnel; jangan banjiri log UI.
        if (trimmed.startsWith("rm:") || trimmed.startsWith("cp:")) return
        // Semua baris diteruskan apa adanya; bug v0.1.0 tidak terlihat
        // penyebabnya karena baris fatal ikut terfilter di sini.
        ServerState.log("cloudflared${replica.label}: ${trimmed.take(400)}")
        when {
            line.contains("Provided Tunnel token is not valid") -> {
                // Format lolos validasi lokal tapi token ditolak
                // (mis. sudah di-rotate/dicabut): tidak akan sembuh
                // sendiri, watch() menghentikan restart loop.
                tokenRejected = true
                val message = "cloudflared menolak token tunnel " +
                    "(${TokenNormalizer.mask(token)}). Token mungkin " +
                    "sudah di-rotate atau dicabut di dashboard " +
                    "Cloudflare — salin token yang aktif, tempel ulang " +
                    "di setting, lalu Stop dan Start lagi."
                ServerState.update {
                    it.copy(
                        tunnelState = TunnelState.ERROR,
                        tunnelConnections = 0,
                        lastError = message,
                    )
                }
                ServerState.log("tunnel GAGAL: $message")
            }
            line.contains("Registered tunnel connection") -> {
                replica.connections.incrementAndGet()
                val count = totalConnections()
                replica.restartAttempts.set(0)
                replica.lastConnectedAtMs = System.currentTimeMillis()
                // Protokol sebenarnya dari cloudflared (protocol=quic
                // / protocol=http2 di baris Registered): tab Server
                // menampilkan ini, bukan hanya setting — mode
                // Otomatis bisa saja jatuh ke HTTP2 sendiri.
                val actualProtocol = Regex("protocol=(\\w+)")
                    .find(line)?.groupValues?.get(1)
                    ?.takeIf { it in Settings.TUNNEL_PROTOCOLS }
                ServerState.update {
                    it.copy(
                        tunnelState = TunnelState.TERSAMBUNG,
                        tunnelConnections = count,
                        tunnelProtocol = actualProtocol ?: it.tunnelProtocol,
                        tunnelConnectedSinceMs = if (count == 1) {
                            System.currentTimeMillis()
                        } else {
                            it.tunnelConnectedSinceMs
                        },
                    )
                }
                ServerState.log("tunnel${replica.label} tersambung ($count koneksi total)")
                if (dropNotified) {
                    dropNotified = false
                    notifyTunnel(true, "Tunnel tersambung kembali ($count koneksi).")
                }
                everConnected = true
            }
            line.contains("Connection terminated") -> {
                replica.connections.updateAndGet { maxOf(0, it - 1) }
                val count = totalConnections()
                if (shouldRun.get()) {
                    ServerState.update {
                        it.copy(
                            tunnelState = if (count > 0) TunnelState.TERSAMBUNG
                            else TunnelState.MENYAMBUNG,
                            tunnelConnections = count,
                            tunnelConnectedSinceMs = if (count == 0) 0L
                            else it.tunnelConnectedSinceMs,
                        )
                    }
                    if (count == 0 && everConnected && !dropNotified) {
                        dropNotified = true
                        notifyTunnel(
                            false,
                            "Semua koneksi tunnel putus, cloudflared mencoba menyambung lagi."
                        )
                    }
                }
                ServerState.log("tunnel${replica.label} koneksi putus (sisa $count total)")
            }
        }
    }

    private fun watch(proc: Process, replica: Replica) {
        val exitCode = try {
            proc.waitFor()
        } catch (e: Exception) {
            -1
        }
        if (replica.process === proc) replica.process = null
        replica.pid = -1
        replica.connections.set(0)
        if (!shouldRun.get()) return
        ServerState.log("tunnel${replica.label} proses berhenti (exit $exitCode)")
        if (totalConnections() == 0) {
            ServerState.update {
                it.copy(tunnelConnectedSinceMs = 0L, tunnelConnections = 0)
            }
        } else {
            ServerState.update { it.copy(tunnelConnections = totalConnections()) }
        }
        if (everConnected && !dropNotified && !tokenRejected &&
            totalConnections() == 0
        ) {
            dropNotified = true
            notifyTunnel(
                false,
                "Proses cloudflared berhenti (exit $exitCode), restart otomatis dicoba."
            )
        }
        if (tokenRejected) {
            // Token ditolak cloudflared: restart tidak akan mengubah
            // hasil, berhenti di sini dengan ERROR yang sudah
            // terpasang. Replica lain ikut dimatikan: token sama,
            // hasil sama.
            shouldRun.set(false)
            for (other in replicas) {
                if (other !== replica) {
                    if (other.pid > 0) {
                        ProcessTree.killTree(other.pid, force = false)
                    }
                    other.process?.destroy()
                }
            }
            ServerState.update {
                it.copy(tunnelState = TunnelState.ERROR, tunnelConnections = 0)
            }
            ServerState.log(
                "tunnel restart dihentikan: token ditolak cloudflared, " +
                    "tidak akan sembuh sendiri"
            )
            return
        }
        if (totalConnections() == 0) {
            ServerState.update {
                it.copy(tunnelState = TunnelState.ERROR, tunnelConnections = 0)
            }
        }
        scheduleRestart(replica)
    }

    private fun scheduleRestart(replica: Replica) {
        if (!shouldRun.get() || tokenRejected) return
        val attempt = replica.restartAttempts.incrementAndGet()
        if (attempt > MAX_RESTARTS) {
            if (totalConnections() == 0 &&
                replicas.none { it.process?.isAlive == true }
            ) {
                ServerState.update {
                    it.copy(
                        tunnelState = TunnelState.ERROR,
                        lastError = "cloudflared berhenti berulang kali ($MAX_RESTARTS percobaan). " +
                            "Lihat baris cloudflared: di log untuk penyebabnya, " +
                            "lalu Stop dan Start lagi."
                    )
                }
            }
            ServerState.log(
                "tunnel${replica.label} menyerah setelah $MAX_RESTARTS percobaan restart"
            )
            return
        }
        val delaySec = 5L * attempt
        ServerState.log(
            "tunnel${replica.label} restart percobaan $attempt/$MAX_RESTARTS dalam $delaySec detik"
        )
        Thread {
            try {
                Thread.sleep(delaySec * 1000)
            } catch (e: InterruptedException) {
                return@Thread
            }
            if (shouldRun.get() && replica.process == null) launch(replica)
        }.apply { isDaemon = true; name = "devmcp-tunnel-restart"; start() }
    }

    companion object {
        private const val MAX_RESTARTS = 5
        private const val WATCHDOG_INTERVAL_MS = 15_000L
        private const val WATCHDOG_GRACE_MS = 90_000L
        private const val TUNNEL_CHANNEL_ID = "devmcp_tunnel"
        private const val TUNNEL_NOTIFICATION_ID = 1002

        /**
         * Pastikan /etc/resolv.conf berisi nameserver, di sesi su yang
         * sama dengan cloudflared (bind-mount hanya terlihat di mount
         * namespace sesi ini). Urutan usaha: sudah ada -> tulis langsung
         * -> bind-mount file -> bind-mount salinan direktori /etc.
         * Hasil akhir selalu di-echo supaya terlihat di log app.
         */
        private val RESOLV_SCRIPT = """
            if grep -q 'nameserver' /etc/resolv.conf 2>/dev/null; then
              echo "resolv.conf sudah ada: ${'$'}(tr '\n' ' ' < /etc/resolv.conf)"
            else
              mkdir -p /data/local/tmp/devmcp
              printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > /data/local/tmp/devmcp/resolv.conf
              chmod 644 /data/local/tmp/devmcp/resolv.conf
              if printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > /etc/resolv.conf 2>/dev/null && grep -q 'nameserver' /etc/resolv.conf 2>/dev/null; then
                echo "resolv.conf ditulis langsung ke /etc/resolv.conf"
              elif touch /etc/resolv.conf 2>/dev/null && mount -o bind /data/local/tmp/devmcp/resolv.conf /etc/resolv.conf 2>/dev/null && grep -q 'nameserver' /etc/resolv.conf 2>/dev/null; then
                echo "resolv.conf bind-mount file ke /etc/resolv.conf"
              else
                rm -rf /data/local/tmp/devmcp/etc 2>/dev/null
                mkdir -p /data/local/tmp/devmcp/etc
                cp -a /system/etc/. /data/local/tmp/devmcp/etc/ 2>/dev/null || cp -r /system/etc/. /data/local/tmp/devmcp/etc/ 2>/dev/null
                printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > /data/local/tmp/devmcp/etc/resolv.conf
                if mount -o bind /data/local/tmp/devmcp/etc /etc 2>/dev/null && grep -q 'nameserver' /etc/resolv.conf 2>/dev/null; then
                  echo "resolv.conf bind-mount direktori /etc"
                else
                  echo "resolv.conf GAGAL dibuat, isi sekarang: ${'$'}(cat /etc/resolv.conf 2>&1 | tr '\n' ' ')"
                fi
              fi
            fi
        """.trimIndent() + "\n"
    }
}
