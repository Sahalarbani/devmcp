package com.arbdevai.devmcp.core

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Error tool yang diteruskan ke klien MCP sebagai isError. */
class ToolException(message: String) : Exception(message)

data class ExecResult(val stdout: String, val stderr: String, val exitCode: Int)

private val secureRandom = SecureRandom()

fun randomHex(bytes: Int): String {
    val buf = ByteArray(bytes)
    secureRandom.nextBytes(buf)
    return buf.joinToString("") { "%02x".format(it) }
}

fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

/** Jalankan satu perintah root sekali jalan (su -c), tangkap stdout/stderr terpisah. */
object RootExec {
    fun run(command: String, timeoutSec: Long = 30): ExecResult {
        val proc = try {
            ProcessBuilder("su", "-c", command).start()
        } catch (e: Exception) {
            throw ToolException("gagal menjalankan su: ${e.message}")
        }
        val out = StringBuilder()
        val err = StringBuilder()
        val tOut = Thread { readAll(proc, true, out) }.apply { isDaemon = true; start() }
        val tErr = Thread { readAll(proc, false, err) }.apply { isDaemon = true; start() }
        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            throw ToolException("perintah root timeout setelah $timeoutSec detik: $command")
        }
        tOut.join(2000)
        tErr.join(2000)
        return ExecResult(out.toString(), err.toString(), proc.exitValue())
    }

    private fun readAll(proc: Process, stdout: Boolean, into: StringBuilder) {
        try {
            val stream = if (stdout) proc.inputStream else proc.errorStream
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    synchronized(into) { into.append(buf, 0, n) }
                }
            }
        } catch (e: Exception) {
            // stream ditutup saat proses dimatikan; abaikan
        }
    }

    /** True bila su memberi uid 0. Memicu prompt Magisk bila belum diizinkan. */
    fun checkRoot(): Boolean {
        return try {
            val result = run("id -u", timeoutSec = 20)
            result.exitCode == 0 && result.stdout.trim() == "0"
        } catch (e: Exception) {
            false
        }
    }
}

/** Matikan proses beserta seluruh turunannya (pengganti killpg server lama). */
object ProcessTree {
    fun descendantsOf(rootPid: Long): List<Long> {
        val pairs = mutableListOf<Pair<Long, Long>>()
        try {
            val result = RootExec.run("ps -A -o PID,PPID", timeoutSec = 10)
            for (line in result.stdout.lineSequence()) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2) {
                    val pid = parts[0].toLongOrNull()
                    val ppid = parts[1].toLongOrNull()
                    if (pid != null && ppid != null) pairs.add(pid to ppid)
                }
            }
        } catch (e: Exception) {
            return listOf(rootPid)
        }
        val result = mutableListOf(rootPid)
        var frontier = listOf(rootPid)
        while (frontier.isNotEmpty()) {
            val next = pairs.filter { it.second in frontier }.map { it.first }
                .filter { it !in result }
            result.addAll(next)
            frontier = next
        }
        return result
    }

    fun killTree(rootPid: Long, force: Boolean) {
        val pids = descendantsOf(rootPid)
        if (pids.isEmpty()) return
        val signal = if (force) "KILL" else "TERM"
        try {
            RootExec.run("kill -$signal ${pids.joinToString(" ")} 2>/dev/null; true", timeoutSec = 10)
        } catch (e: Exception) {
            // best effort; pemanggil tetap destroy() proses induknya
        }
    }
}

/**
 * Satu proses su persisten untuk tool exec.
 *
 * Protokol: perintah ditulis ke file script, lalu shell disuruh menjalankan
 *   cd '<cwd>'; sh '<script>' >'<out>' 2>'<err>'; echo __DEVMCP_END_<nonce>__$?
 * Baris marker di stdout shell menandai selesai + membawa exit code.
 * stdout/stderr perintah masuk file (dibuat duluan oleh app supaya
 * kepemilikannya tetap uid app dan bisa dibaca balik), jadi keduanya
 * terpisah persis seperti subprocess di server Python.
 *
 * Timeout: pohon proses shell dimatikan dan shell dibuat ulang pada
 * perintah berikutnya. Akses diserialkan Mutex karena shell cuma satu.
 */
class RootShell(private val cacheDir: File, private val homeDir: File) {
    private val mutex = Mutex()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var lines: LinkedBlockingQueue<String>? = null
    // PID shell su, dibaca dari shell itu sendiri (echo \u0024\u0024) karena
    // Process.pid() tidak ada di android.jar.
    private var shellPid: Long = -1

    suspend fun exec(command: String, cwd: File, timeoutSec: Int): ExecResult {
        return mutex.withLock { execLocked(command, cwd, timeoutSec) }
    }

    fun shutdown() {
        val proc = process
        process = null
        writer = null
        lines = null
        if (proc != null && proc.isAlive) {
            if (shellPid > 0) ProcessTree.killTree(shellPid, force = false)
            proc.destroy()
        }
        shellPid = -1
    }

    private fun ensureStarted() {
        val current = process
        if (current != null && current.isAlive) return
        val proc = try {
            ProcessBuilder("su").redirectErrorStream(true).start()
        } catch (e: Exception) {
            throw ToolException("gagal menjalankan su: ${e.message}. Pastikan HP sudah root (Magisk).")
        }
        val queue = LinkedBlockingQueue<String>()
        Thread {
            try {
                BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        queue.offer(line)
                    }
                }
            } catch (e: Exception) {
                // stream ditutup
            } finally {
                queue.offer(POISON)
            }
        }.apply { isDaemon = true; name = "devmcp-rootshell-reader"; start() }
        process = proc
        writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        lines = queue
        // Inisialisasi environment + verifikasi root dalam satu perintah.
        val init = execLocked(
            "export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:\$PATH; " +
                "export HOME=${shellQuote(homeDir.absolutePath)}; export TERM=dumb; id -u; echo \u0024\u0024",
            homeDir,
            timeoutSec = 20,
            alreadyLocked = true,
        )
        val initLines = init.stdout.trim().lines()
        if (initLines.firstOrNull() != "0") {
            shutdown()
            throw ToolException(
                "akses root ditolak (uid terbaca '${initLines.firstOrNull() ?: ""}'). " +
                    "Izinkan DevMCP di Magisk lalu coba Start lagi."
            )
        }
        shellPid = initLines.getOrNull(1)?.trim()?.toLongOrNull() ?: -1
    }

    private fun execLocked(
        command: String,
        cwd: File,
        timeoutSec: Int,
        alreadyLocked: Boolean = false,
    ): ExecResult {
        if (!alreadyLocked) ensureStarted()
        val proc = process ?: throw ToolException("shell root tidak jalan")
        val out = writer ?: throw ToolException("shell root tidak jalan")
        val queue = lines ?: throw ToolException("shell root tidak jalan")

        val nonce = randomHex(6)
        val script = File(cacheDir, "exec-$nonce.sh")
        val outFile = File(cacheDir, "exec-$nonce.out")
        val errFile = File(cacheDir, "exec-$nonce.err")
        try {
            cacheDir.mkdirs()
            script.writeText(command + "\n")
            outFile.writeText("")
            errFile.writeText("")
            val marker = "__DEVMCP_END_${nonce}__"
            val line = "cd ${shellQuote(cwd.absolutePath)} 2>/dev/null; " +
                "sh ${shellQuote(script.absolutePath)} " +
                ">${shellQuote(outFile.absolutePath)} 2>${shellQuote(errFile.absolutePath)}; " +
                "echo $marker\$?"
            synchronized(out) {
                out.write(line)
                out.newLine()
                out.flush()
            }
            val deadline = System.currentTimeMillis() + timeoutSec * 1000L
            var exitCode: Int? = null
            while (exitCode == null) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    // Timeout: matikan pohon proses, shell dibuat ulang nanti.
                    if (shellPid > 0) ProcessTree.killTree(shellPid, force = true)
                    proc.destroyForcibly()
                    shellPid = -1
                    process = null
                    writer = null
                    lines = null
                    throw ToolException("perintah timeout setelah $timeoutSec detik (proses dimatikan)")
                }
                val received = queue.poll(minOf(remaining, 200L), TimeUnit.MILLISECONDS)
                    ?: continue
                if (received == POISON) {
                    shellPid = -1
                    process = null
                    writer = null
                    lines = null
                    throw ToolException(
                        "shell root berhenti di tengah perintah. " +
                            "Cek izin root DevMCP di Magisk, lalu coba lagi."
                    )
                }
                if (received.startsWith(marker)) {
                    exitCode = received.removePrefix(marker).trim().toIntOrNull() ?: -1
                }
                // Baris lain = output liar shell; abaikan.
            }
            val stdout = readFileText(outFile)
            val stderr = readFileText(errFile)
            return ExecResult(stdout, stderr, exitCode)
        } finally {
            script.delete()
            outFile.delete()
            errFile.delete()
        }
    }

    private fun readFileText(file: File): String {
        return try {
            String(file.readBytes(), Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    companion object {
        private const val POISON = "\u0000__DEVMCP_EOF__"
    }
}
