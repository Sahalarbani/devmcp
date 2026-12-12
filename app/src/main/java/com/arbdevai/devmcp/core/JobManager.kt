package com.arbdevai.devmcp.core

import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * Background job (exec_bg) dengan semantik sama seperti server Python:
 * job_id "<epoch>-<8 hex>", output gabungan stdout+stderr ke
 * devbox-mcp/logs/jobs/<job_id>.log, penanda akhir "[exit N]" ditulis
 * watcher saat job selesai, "[killed]" ditulis job_kill.
 */
class JobManager(
    private val cacheDir: File,
    private val commandLog: CommandLog,
) {
    private class Job(
        val process: Process,
        val logFile: File,
        val killed: AtomicBoolean = AtomicBoolean(false),
    )

    private val jobs = ConcurrentHashMap<String, Job>()

    fun runningCount(): Int = jobs.values.count { it.process.isAlive }

    fun start(command: String, cwd: File): JSONObject {
        commandLog.jobsDir.mkdirs()
        cacheDir.mkdirs()
        val jobId = "${Instant.now().epochSecond}-${randomHex(4)}"
        val logFile = File(commandLog.jobsDir, "$jobId.log")
        logFile.writeText("")
        val script = File(cacheDir, "job-$jobId.sh")
        script.writeText(command + "\n")
        val shellLine = "cd ${shellQuote(cwd.absolutePath)} 2>/dev/null; " +
            "exec sh ${shellQuote(script.absolutePath)} " +
            ">>${shellQuote(logFile.absolutePath)} 2>&1"
        val proc = try {
            ProcessBuilder("su", "-c", shellLine).start()
        } catch (e: Exception) {
            throw ToolException("gagal menjalankan su: ${e.message}")
        }
        val job = Job(proc, logFile)
        jobs[jobId] = job
        Thread {
            try {
                val rc = proc.waitFor()
                if (!job.killed.get()) {
                    try {
                        logFile.appendText("[exit $rc]\n")
                    } catch (e: Exception) {
                        // log tidak bisa ditulis; status tetap terbaca dari proses
                    }
                }
            } catch (e: Exception) {
                // watcher tidak boleh menggagalkan apa pun
            } finally {
                script.delete()
                ServerState.update { it.copy(jobsRunning = runningCount()) }
            }
        }.apply { isDaemon = true; name = "devmcp-job-$jobId"; start() }
        commandLog.logNote(
            "$ (bg $jobId) $command\n[background, pid ${proc.pid()}, log ${logFile.absolutePath}]"
        )
        ServerState.update { it.copy(jobsRunning = runningCount()) }
        return JSONObject()
            .put("job_id", jobId)
            .put("pid", proc.pid())
            .put("log", logFile.absolutePath)
    }

    fun status(jobId: String): JSONObject {
        val job = jobs[jobId]
        if (job != null) {
            val alive = job.process.isAlive
            val rc: Int? = if (alive) null else job.process.exitValue()
            val status = when {
                job.killed.get() -> "killed"
                alive -> "running"
                rc == 0 -> "done"
                else -> "failed"
            }
            return JSONObject()
                .put("job_id", jobId)
                .put("status", status)
                .put("exit_code", rc ?: JSONObject.NULL)
                .put("log", job.logFile.absolutePath)
                .put("log_tail", logTail(job.logFile))
        }
        val logFile = File(commandLog.jobsDir, "$jobId.log")
        if (logFile.isFile) {
            val marker = logMarker(logFile)
            if (marker != null) {
                return JSONObject()
                    .put("job_id", jobId)
                    .put("status", marker.first)
                    .put("exit_code", marker.second ?: JSONObject.NULL)
                    .put("log", logFile.absolutePath)
                    .put("log_tail", logTail(logFile))
            }
            return JSONObject()
                .put("job_id", jobId)
                .put("status", "unknown")
                .put("exit_code", JSONObject.NULL)
                .put("log", logFile.absolutePath)
                .put("log_tail", logTail(logFile))
        }
        return JSONObject()
            .put("job_id", jobId)
            .put("status", "unknown")
            .put("exit_code", JSONObject.NULL)
            .put("log", logFile.absolutePath)
            .put("log_tail", "")
    }

    fun kill(jobId: String): JSONObject {
        val job = jobs[jobId]
        if (job == null) {
            val logFile = File(commandLog.jobsDir, "$jobId.log")
            if (logFile.isFile) {
                val marker = logMarker(logFile)
                if (marker != null) {
                    return JSONObject()
                        .put("job_id", jobId)
                        .put("status", marker.first)
                        .put("exit_code", marker.second ?: JSONObject.NULL)
                }
            }
            return JSONObject().put("job_id", jobId).put("status", "unknown")
        }
        if (!job.process.isAlive) {
            val rc = job.process.exitValue()
            val status = when {
                job.killed.get() -> "killed"
                rc == 0 -> "done"
                else -> "failed"
            }
            return JSONObject()
                .put("job_id", jobId)
                .put("status", status)
                .put("exit_code", rc)
        }
        job.killed.set(true)
        ProcessTree.killTree(job.process.pid(), force = false)
        job.process.destroy()
        val exited = job.process.waitFor(2, TimeUnit.SECONDS)
        if (!exited) {
            ProcessTree.killTree(job.process.pid(), force = true)
            job.process.destroyForcibly()
            job.process.waitFor()
        }
        try {
            job.logFile.appendText("[killed]\n")
        } catch (e: Exception) {
            // abaikan
        }
        ServerState.update { it.copy(jobsRunning = runningCount()) }
        return JSONObject()
            .put("job_id", jobId)
            .put("status", "killed")
            .put("exit_code", job.process.exitValue())
    }

    /** Matikan semua job yang masih jalan (dipakai saat service berhenti). */
    fun killAll() {
        for ((jobId, job) in jobs) {
            if (job.process.isAlive) {
                try {
                    kill(jobId)
                } catch (e: Exception) {
                    // lanjut ke job berikutnya
                }
            }
        }
    }

    private fun logTail(file: File, maxChars: Int = 3000): String {
        return try {
            val text = String(file.readBytes(), Charsets.UTF_8)
            if (text.length > maxChars) text.substring(text.length - maxChars) else text
        } catch (e: Exception) {
            ""
        }
    }

    /** Penanda akhir job log: ("done"|"failed", exit) / ("killed", null) / null. */
    private fun logMarker(file: File): Pair<String, Int?>? {
        val text = try {
            String(file.readBytes(), Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        }
        for (rawLine in text.trim().lineSequence().toList().asReversed()) {
            val line = rawLine.trim()
            if (line == "[killed]") return "killed" to null
            if (line.startsWith("[exit ") && line.endsWith("]")) {
                val code = line.substring(6, line.length - 1).toIntOrNull() ?: continue
                return (if (code == 0) "done" else "failed") to code
            }
        }
        return null
    }
}
