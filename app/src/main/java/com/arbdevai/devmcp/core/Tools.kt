package com.arbdevai.devmcp.core

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Registry tool MCP Bagian 1. Nama, skema argumen, dan format respons
 * sama persis dengan server Python lama (mcp_server.py) supaya klien
 * devbox-mcp.py tetap jalan tanpa perubahan. Tool sisanya (file chunk,
 * screencap, input, ui_dump, app, screenrecord, install_apk, wake)
 * menyusul di Bagian 2; shell PTY dibuang permanen.
 */
class Tools(
    private val baseDir: File,
    private val rootShell: RootShell,
    private val jobManager: JobManager,
    private val commandLog: CommandLog,
) {
    class ToolDef(
        val name: String,
        val description: String,
        val inputSchema: JSONObject,
        val handler: (JSONObject) -> JSONObject,
    )

    val registry: List<ToolDef> = listOf(
        ToolDef(
            name = "exec",
            description = "Run a shell command on the phone as root (sh). Returns stdout, stderr and exit code.",
            inputSchema = schema(
                properties = mapOf(
                    "command" to prop("string", "Shell command, run with sh"),
                    "cwd" to prop("string", "Working directory, default app files dir"),
                    "timeout" to prop("integer", "Timeout in seconds, default 60, max 300"),
                ),
                required = listOf("command"),
            ),
            handler = ::toolExec,
        ),
        ToolDef(
            name = "exec_bg",
            description = "Run a shell command in the background (no timeout). Returns a job_id; poll with job_status, kill with job_kill. Output goes to the job log.",
            inputSchema = schema(
                properties = mapOf(
                    "command" to prop("string", "Shell command, run with sh"),
                    "cwd" to prop("string", "Working directory, default app files dir"),
                ),
                required = listOf("command"),
            ),
            handler = ::toolExecBg,
        ),
        ToolDef(
            name = "job_status",
            description = "Status of a background job: running, done, failed, killed, or unknown. Includes exit code and the last ~3000 chars of the job log.",
            inputSchema = schema(
                properties = mapOf("job_id" to prop("string", null)),
                required = listOf("job_id"),
            ),
            handler = { args -> jobManager.status(args.optString("job_id", "")) },
        ),
        ToolDef(
            name = "job_kill",
            description = "Kill a background job (whole process tree) and mark its log [killed].",
            inputSchema = schema(
                properties = mapOf("job_id" to prop("string", null)),
                required = listOf("job_id"),
            ),
            handler = { args -> jobManager.kill(args.optString("job_id", "")) },
        ),
        ToolDef(
            name = "list_dir",
            description = "List a directory with entry types and sizes.",
            inputSchema = schema(
                properties = mapOf("path" to prop("string", null)),
                required = listOf("path"),
            ),
            handler = ::toolListDir,
        ),
        ToolDef(
            name = "tail_log",
            description = "Read the tail of a log file: last N lines (default 50, max 500), or bytes from a byte offset (returns next_offset for following reads).",
            inputSchema = schema(
                properties = mapOf(
                    "path" to prop("string", null),
                    "lines" to prop("integer", "Lines from the end, default 50, max 500"),
                    "offset" to prop("integer", "Byte offset to read from instead of last-lines mode"),
                ),
                required = listOf("path"),
            ),
            handler = ::toolTailLog,
        ),
        ToolDef(
            name = "logcat",
            description = "Read Android logcat. Optional tag (-s), level (V/D/I/W/E/F), pid filter, and line count (default 50, max 500).",
            inputSchema = schema(
                properties = mapOf(
                    "lines" to prop("integer", "Line count, default 50, max 500"),
                    "tag" to prop("string", "Tag filter (-s), letters/digits/_/./- only"),
                    "level" to prop("string", "One of V/D/I/W/E/F"),
                    "pid" to prop("integer", "PID filter"),
                ),
                required = emptyList(),
            ),
            handler = ::toolLogcat,
        ),
    )

    private val byName: Map<String, ToolDef> = registry.associateBy { it.name }

    fun listJson(): JSONArray {
        val arr = JSONArray()
        for (tool in registry) {
            arr.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("inputSchema", tool.inputSchema)
            )
        }
        return arr
    }

    fun has(name: String): Boolean = byName.containsKey(name)

    fun call(name: String, args: JSONObject): JSONObject {
        val tool = byName[name] ?: throw ToolException("tool tidak dikenal: $name")
        return tool.handler(args)
    }

    // ------------------------------------------------------------------
    // Implementasi tool
    // ------------------------------------------------------------------

    private fun toolExec(args: JSONObject): JSONObject {
        val command = args.optString("command", "")
        if (command.isEmpty()) throw ToolException("command kosong")
        checkDangerous(command)
        val cwd = resolveCwd(args.optString("cwd", ""))
        var timeout = args.optInt("timeout", 60)
        if (timeout <= 0) timeout = 60
        if (timeout > 300) timeout = 300
        val result = runBlocking { rootShell.exec(command, cwd, timeout) }
        commandLog.logCommand(command, result.stdout, result.stderr, result.exitCode)
        return JSONObject()
            .put("stdout", truncate(result.stdout))
            .put("stderr", truncate(result.stderr))
            .put("exit_code", result.exitCode)
    }

    private fun toolExecBg(args: JSONObject): JSONObject {
        val command = args.optString("command", "")
        if (command.isEmpty()) throw ToolException("command kosong")
        checkDangerous(command)
        val cwd = resolveCwd(args.optString("cwd", ""))
        return jobManager.start(command, cwd)
    }

    private fun toolListDir(args: JSONObject): JSONObject {
        val pathArg = args.optString("path", "")
        val dir = resolve(if (pathArg.isEmpty()) baseDir.absolutePath else pathArg)
        if (!dir.exists()) {
            throw ToolException("[Errno 2] No such file or directory: '${dir.absolutePath}'")
        }
        if (!dir.isDirectory) {
            throw ToolException("[Errno 20] Not a directory: '${dir.absolutePath}'")
        }
        val children = dir.listFiles()
            ?: throw ToolException("[Errno 13] Permission denied: '${dir.absolutePath}'")
        val entries = JSONArray()
        for (entry in children.sortedBy { it.name }) {
            val isDir = entry.isDirectory
            val size = if (!isDir && entry.isFile) {
                try {
                    entry.length()
                } catch (e: Exception) {
                    0L
                }
            } else {
                0L
            }
            entries.put(
                JSONObject()
                    .put("name", entry.name)
                    .put("type", if (isDir) "dir" else "file")
                    .put("size", size)
            )
        }
        return JSONObject().put("path", dir.absolutePath).put("entries", entries)
    }

    private fun toolTailLog(args: JSONObject): JSONObject {
        val file = resolve(args.optString("path", ""))
        if (args.has("offset") && !args.isNull("offset")) {
            val offset = args.optLong("offset", 0L)
            if (offset < 0) throw ToolException("offset tidak boleh negatif")
            if (!file.isFile) {
                throw ToolException("[Errno 2] No such file or directory: '${file.absolutePath}'")
            }
            RandomAccessFile(file, "r").use { raf ->
                val total = raf.length()
                raf.seek(offset)
                val toRead = minOf(MAX_OUTPUT.toLong(), maxOf(0L, total - offset)).toInt()
                val data = ByteArray(toRead)
                if (toRead > 0) raf.readFully(data)
                val content = String(data, Charsets.UTF_8)
                return JSONObject()
                    .put("path", file.absolutePath)
                    .put("content", content)
                    .put("offset", offset)
                    .put("next_offset", offset + data.size)
                    .put("total", total)
                    .put("eof", offset + data.size >= total)
            }
        }
        var lines = args.optInt("lines", 50)
        if (lines == 0) lines = 50
        if (lines < 1 || lines > 500) throw ToolException("lines harus 1..500")
        if (!file.isFile) {
            throw ToolException("[Errno 2] No such file or directory: '${file.absolutePath}'")
        }
        val text = String(file.readBytes(), Charsets.UTF_8)
        val allLines = splitLines(text)
        val tail = allLines.takeLast(lines)
        return JSONObject()
            .put("path", file.absolutePath)
            .put("content", tail.joinToString("\n"))
            .put("total_lines", allLines.size)
            .put("lines_returned", minOf(lines, allLines.size))
    }

    private fun toolLogcat(args: JSONObject): JSONObject {
        var lines = args.optInt("lines", 50)
        if (lines == 0) lines = 50
        if (lines < 1 || lines > 500) throw ToolException("lines harus 1..500")
        val cmd = StringBuilder("logcat -d -t $lines")
        val tag = args.optString("tag", "")
        if (tag.isNotEmpty()) {
            if (!tag.all { it.isLetterOrDigit() || it in "_.-" }) {
                throw ToolException("tag hanya boleh huruf/angka/_/./-")
            }
            cmd.append(" -s ").append(tag)
        }
        val level = args.optString("level", "")
        if (level.isNotEmpty()) {
            if (level !in listOf("V", "D", "I", "W", "E", "F")) {
                throw ToolException("level harus salah satu V/D/I/W/E/F")
            }
            cmd.append(" *:").append(level)
        }
        if (args.has("pid") && !args.isNull("pid")) {
            val pid = args.opt("pid")?.toString() ?: ""
            if (pid.isEmpty() || !pid.all { it.isDigit() }) {
                throw ToolException("pid harus angka")
            }
            cmd.append(" --pid ").append(pid)
        }
        val result = RootExec.run(cmd.toString(), timeoutSec = 30)
        val out = truncate(result.stdout)
        return JSONObject()
            .put("output", out)
            .put("lines_returned", countLines(out))
            .put("exit_code", result.exitCode)
    }

    // ------------------------------------------------------------------
    // Helper
    // ------------------------------------------------------------------

    private fun resolve(path: String): File {
        val file = File(path)
        return if (file.isAbsolute) file else File(baseDir, path)
    }

    private fun resolveCwd(cwd: String): File {
        if (cwd.isEmpty()) return baseDir
        val dir = resolve(cwd)
        return if (dir.isDirectory) dir else baseDir
    }

    private fun checkDangerous(command: String) {
        // Guard yang sama dengan server lama: hanya typo katastrofik ini
        // yang ditolak, sisanya bebas karena user memberi keleluasaan penuh.
        if (command.replace("  ", " ").contains("rm -rf /") ||
            command.trim() in listOf("rm -rf /", "rm -rf /*")
        ) {
            throw ToolException("ditolak: rm -rf /")
        }
    }

    private fun truncate(text: String): String {
        return if (text.length > MAX_OUTPUT) {
            text.substring(0, MAX_OUTPUT) + "\n...[dipotong, total ${text.length} karakter]"
        } else {
            text
        }
    }

    /** Seperti Python str.splitlines() untuk teks \n: baris kosong terakhir dibuang. */
    private fun splitLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val parts = text.split("\n")
        return if (parts.last().isEmpty()) parts.dropLast(1) else parts
    }

    private fun countLines(text: String): Int = splitLines(text).size

    companion object {
        private const val MAX_OUTPUT = 20000

        private fun prop(type: String, description: String?): JSONObject {
            val obj = JSONObject().put("type", type)
            if (description != null) obj.put("description", description)
            return obj
        }

        private fun schema(
            properties: Map<String, JSONObject>,
            required: List<String>,
        ): JSONObject {
            val props = JSONObject()
            for ((key, value) in properties) props.put(key, value)
            val obj = JSONObject()
                .put("type", "object")
                .put("properties", props)
            if (required.isNotEmpty()) {
                obj.put("required", JSONArray(required))
            }
            return obj
        }
    }
}
