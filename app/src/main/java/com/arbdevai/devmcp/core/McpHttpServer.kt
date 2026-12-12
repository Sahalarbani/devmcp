package com.arbdevai.devmcp.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import com.arbdevai.devmcp.BuildConfig
import java.io.BufferedInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Server HTTP MCP (Streamable HTTP, JSON-RPC 2.0, protokol 2025-03-26),
 * perilaku sama persis dengan server Python lama:
 *  - GET /health terbuka (status, version, tools, + info perangkat)
 *  - POST /mcp wajib Authorization: Bearer <token>
 *  - initialize / ping / tools/list / tools/call / notifications -> 202
 *  - SETIAP respons memakai header Connection: close. cloudflared kadang
 *    memakai ulang koneksi keep-alive ke origin dan request berikutnya
 *    tercampur sisa body request sebelumnya (desync 501 terbukti di
 *    lapangan); menutup koneksi tiap respons menghilangkan itu.
 * Server hanya listen di 127.0.0.1; eksposur internet hanya lewat tunnel.
 */
class McpHttpServer(
    private val context: Context,
    private val port: Int,
    private val tokenProvider: () -> String,
    private val tools: Tools,
    private val jobManager: JobManager,
) {
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "devmcp-http").apply { isDaemon = true }
    }
    @Volatile
    private var startedAt: Instant = Instant.now()

    val isRunning: Boolean get() = serverSocket?.isClosed == false

    fun start() {
        val socket = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        startedAt = Instant.now()
        acceptThread = Thread {
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    pool.execute { handle(client) }
                } catch (e: Exception) {
                    if (!socket.isClosed) {
                        ServerState.log("HTTP accept gagal: ${e.message}")
                    }
                }
            }
        }.apply { isDaemon = true; name = "devmcp-http-accept"; start() }
    }

    fun stop() {
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // abaikan
        }
        serverSocket = null
        acceptThread = null
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = 120_000
                val input = BufferedInputStream(socket.getInputStream())
                val headerBytes = readHeaders(input) ?: return
                val headerText = String(headerBytes, Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) return
                val requestParts = lines[0].split(" ")
                if (requestParts.size < 2) return
                val method = requestParts[0]
                val rawPath = requestParts[1]
                val path = rawPath.substringBefore("?")
                val headers = mutableMapOf<String, String>()
                for (line in lines.drop(1)) {
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }
                if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
                    socket.getOutputStream().write(
                        "HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                    )
                    socket.getOutputStream().flush()
                }
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val body = if (contentLength > 0) {
                    readExactly(input, contentLength)
                } else {
                    ByteArray(0)
                }
                route(socket, method, path, headers, body)
            } catch (e: Exception) {
                // Koneksi putus di tengah jalan itu wajar (tunnel/client);
                // jangan spam log UI.
            }
        }
    }

    private fun route(
        socket: Socket,
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ) {
        when {
            method == "GET" && path == "/health" ->
                sendJson(socket, 200, healthPayload())
            method == "POST" && path == "/mcp" -> handleMcp(socket, headers, body)
            else -> sendJson(socket, 404, JSONObject().put("error", "not found"))
        }
    }

    private fun handleMcp(socket: Socket, headers: Map<String, String>, body: ByteArray) {
        val token = tokenProvider()
        val authorized = token.isNotEmpty() &&
            headers["authorization"] == "Bearer $token"
        if (!authorized) {
            sendJson(socket, 401, JSONObject().put("error", "unauthorized"))
            return
        }
        val request = try {
            JSONObject(String(body, Charsets.UTF_8).ifEmpty { "{}" })
        } catch (e: Exception) {
            sendJson(socket, 400, JSONObject().put("error", "invalid JSON"))
            return
        }
        val result: JSONObject?
        try {
            result = handleRpc(request)
        } catch (e: Exception) {
            val error = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", request.opt("id") ?: JSONObject.NULL)
                .put(
                    "error",
                    JSONObject().put("code", -32601).put("message", e.message ?: "error")
                )
            sendJson(socket, 200, error)
            return
        }
        if (result == null) {
            // Notification: tidak ada body respons per MCP.
            sendJson(socket, 202, JSONObject())
            return
        }
        val response = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", request.opt("id") ?: JSONObject.NULL)
            .put("result", result)
        val accept = headers["accept"] ?: ""
        val firstAccept = accept.split(",").firstOrNull()?.trim() ?: ""
        if (accept.contains("text/event-stream") && firstAccept != "application/json") {
            val sse = "data: $response\n\n".toByteArray(Charsets.UTF_8)
            sendBytes(socket, 200, "text/event-stream", sse)
            return
        }
        sendJson(socket, 200, response)
    }

    private fun handleRpc(request: JSONObject): JSONObject? {
        val method = request.optString("method", "")
        val params = request.optJSONObject("params") ?: JSONObject()
        return when (method) {
            "initialize" -> JSONObject()
                .put("protocolVersion", PROTOCOL_VERSION)
                .put("capabilities", JSONObject().put("tools", JSONObject()))
                .put(
                    "serverInfo",
                    JSONObject()
                        .put("name", "devmcp")
                        .put("version", BuildConfig.VERSION_NAME)
                )
            "notifications/initialized", "notifications/cancelled" -> null
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", tools.listJson())
            "tools/call" -> {
                val name = params.optString("name", "")
                // Tool tidak dikenal = error JSON-RPC (bukan isError),
                // sama seperti server lama.
                if (!tools.has(name)) throw ToolException("tool tidak dikenal: $name")
                val arguments = params.optJSONObject("arguments") ?: JSONObject()
                try {
                    val result = tools.call(name, arguments)
                    JSONObject()
                        .put(
                            "content",
                            org.json.JSONArray().put(
                                JSONObject().put("type", "text").put("text", result.toString())
                            )
                        )
                        .put("isError", false)
                } catch (e: Exception) {
                    JSONObject()
                        .put(
                            "content",
                            org.json.JSONArray().put(
                                JSONObject().put("type", "text").put(
                                    "text",
                                    JSONObject().put("error", e.message ?: e.toString()).toString()
                                )
                            )
                        )
                        .put("isError", true)
                }
            }
            else -> throw ToolException("method tidak dikenal: $method")
        }
    }

    private fun healthPayload(): JSONObject {
        val payload = JSONObject()
            .put("status", "ok")
            .put("server", "devmcp")
            .put("version", BuildConfig.VERSION_NAME)
            .put("tools", tools.registry.size)
        try {
            val uptime = File("/proc/uptime").readText().trim().split(" ")[0].toDouble()
            payload.put("uptime_seconds", uptime.toLong())
        } catch (e: Exception) {
            // best effort, sama seperti server lama
        }
        try {
            val parts = File("/proc/loadavg").readText().trim().split(Regex("\\s+"))
            val load = org.json.JSONArray()
            for (i in 0..2) load.put(parts[i].toDouble())
            payload.put("loadavg", load)
        } catch (e: Exception) {
            // best effort
        }
        try {
            val stat = StatFs(context.filesDir.absolutePath)
            payload.put(
                "disk",
                JSONObject()
                    .put("total", stat.totalBytes)
                    .put("free", stat.availableBytes)
            )
        } catch (e: Exception) {
            // best effort
        }
        payload.put(
            "server_started_at",
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(startedAt.atOffset(ZoneOffset.UTC))
        )
        payload.put("jobs_running", jobManager.runningCount())
        val device = deviceInfo()
        if (device.length() > 0) payload.put("device", device)
        if (device.has("battery_warning")) {
            payload.put("battery_warning", device.optBoolean("battery_warning"))
        }
        payload.put("tool_calls_today", ServerState.status.value.toolCallsToday)
        return payload
    }

    private fun deviceInfo(): JSONObject {
        val info = JSONObject()
        try {
            val battery = context.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            if (battery != null) {
                val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) {
                    info.put("battery_level", level * 100 / scale)
                }
                val status = when (battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                    BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                    BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
                    BatteryManager.BATTERY_STATUS_FULL -> "full"
                    else -> null
                }
                if (status != null) info.put("battery_status", status)
                // Peringatan baterai rendah (v0.3.4): <=20% dan
                // tidak sedang dicas.
                val charging = status == "charging" || status == "full"
                if (level >= 0 && scale > 0) {
                    info.put("battery_warning", level * 100 / scale <= 20 && !charging)
                }
            }
        } catch (e: Exception) {
            // best effort
        }
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mem = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mem)
            info.put("mem_total_kb", mem.totalMem / 1024)
            info.put("mem_available_kb", mem.availMem / 1024)
        } catch (e: Exception) {
            // best effort
        }
        try {
            val stat = StatFs(context.filesDir.absolutePath)
            info.put(
                "android_data_disk",
                JSONObject()
                    .put("total", stat.totalBytes)
                    .put("free", stat.availableBytes)
            )
        } catch (e: Exception) {
            // best effort
        }
        info.put("model", Build.MODEL)
        info.put("android_version", Build.VERSION.RELEASE)
        return info
    }

    // ------------------------------------------------------------------
    // HTTP mentah
    // ------------------------------------------------------------------

    private fun readHeaders(input: BufferedInputStream): ByteArray? {
        val buffer = mutableListOf<Byte>()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10) // \r\n\r\n
        while (buffer.size < 64 * 1024) {
            val b = input.read()
            if (b < 0) return if (buffer.isEmpty()) null else buffer.toByteArray()
            buffer.add(b.toByte())
            matched = if (b.toByte() == terminator[matched]) matched + 1 else 0
            if (matched == terminator.size) {
                return buffer.toByteArray().copyOf(buffer.size - terminator.size)
            }
        }
        return buffer.toByteArray()
    }

    private fun readExactly(input: BufferedInputStream, length: Int): ByteArray {
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(data, offset, length - offset)
            if (n < 0) break
            offset += n
        }
        return if (offset == length) data else data.copyOf(offset)
    }

    private fun sendJson(socket: Socket, status: Int, payload: JSONObject) {
        sendBytes(socket, status, "application/json", payload.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendBytes(socket: Socket, status: Int, contentType: String, data: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            else -> "OK"
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${data.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        val out = socket.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(data)
        out.flush()
    }

    companion object {
        private const val PROTOCOL_VERSION = "2025-03-26"
    }
}

private fun MutableList<Byte>.toByteArray(): ByteArray {
    val result = ByteArray(size)
    for (i in indices) result[i] = this[i]
    return result
}
