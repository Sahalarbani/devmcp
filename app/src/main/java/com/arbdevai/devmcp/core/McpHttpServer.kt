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
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Server HTTP MCP resmi (Streamable HTTP stateless, JSON-RPC 2.0),
 * v0.5.0. Sebelumnya subset MCP 2025-03-26 yang sama bentuknya
 * dengan klien agen lama (devbox-mcp.py); v0.5.0 melengkapinya ke
 * spec supaya klien MCP standar lain (Claude Code, agent CLI lain)
 * bisa nyambung langsung, tanpa mengubah perilaku jalur lama:
 *  - GET /health terbuka (status, version, tools, + info perangkat)
 *  - POST /mcp wajib Authorization: Bearer <token MCP>
 *  - initialize (negosiasi protocolVersion 2025-03-26 / 2025-06-18 /
 *    2025-11-25), ping, tools/list, tools/call, notifications -> 202
 *    tanpa body; batch JSON-RPC (spec 2025-03-26) diterima
 *  - stateless: tanpa Mcp-Session-Id, GET/DELETE /mcp -> 405
 *    (tidak ada stream SSE server->client)
 *  - error tool = hasil isError, bukan error JSON-RPC; error
 *    JSON-RPC hanya parse (-32700), request tidak valid (-32600),
 *    method tidak dikenal (-32601), params tidak valid (-32602,
 *    termasuk tool tidak dikenal)
 *  - header MCP-Protocol-Version dicek longgar: versi dikenal
 *    diterima, versi asing tetap dilayani (negosiasi resmi terjadi
 *    di initialize) supaya klien lebih baru tidak langsung putus
 *  - SETIAP respons memakai header Connection: close. cloudflared kadang
 *    memakai ulang koneksi keep-alive ke origin dan request berikutnya
 *    tercampur sisa body request sebelumnya (desync 501 terbukti di
 *    lapangan); menutup koneksi tiap respons menghilangkan itu.
 *  - GET /files/download?path=... dan POST /files/upload?path=...&offset=...
 *    (v0.6.2): transfer biner streaming untuk file besar (1 GB+),
 *    auth Bearer yang sama, download dukung Range, upload ditolak
 *    mode read-only. Tanpa base64 dan tanpa duplikasi payload MCP.
 * Server hanya listen di 127.0.0.1; eksposur internet hanya lewat tunnel.
 * Gerbang read-only/toggle keamanan berlaku sama untuk semua klien
 * karena tools/call selalu lewat Tools.call yang sama.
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
                // Respons besar (chunk file 512 KB-1 MB, base64 di
                // content + structuredContent bisa >1 MB): send buffer
                // besar + TCP_NODELAY supaya penulisan tidak tersendat
                // potongan kecil.
                try {
                    socket.sendBufferSize = SEND_BUFFER_BYTES
                    socket.tcpNoDelay = true
                } catch (e: Exception) {
                    // best effort; nilai bawaan tetap jalan
                }
                val stream = BufferedInputStream(socket.getInputStream())
                val headerBytes = readHeaders(stream) ?: return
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
                val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                val query = rawPath.substringAfter("?", "")
                if (path.startsWith("/files/")) {
                    // Endpoint biner: body TIDAK dibuffer utuh (file
                    // 1 GB+); handler membaca/menulis streaming.
                    handleFiles(socket, method, path, query, headers, stream, contentLength)
                } else {
                    val body = if (contentLength > 0) {
                        readExactly(stream, contentLength.toInt())
                    } else {
                        ByteArray(0)
                    }
                    route(socket, method, path, headers, body)
                }
                closeGracefully(socket, stream)
            } catch (e: Exception) {
                // Koneksi putus di tengah jalan itu wajar (tunnel/client);
                // jangan spam log UI. Kegagalan menulis respons dicatat
                // sendBytes sendiri dengan jumlah byte terkirim.
            }
        }
    }

    /**
     * Tutup koneksi tanpa memotong respons besar (bug v0.5.1: body
     * >~350 KB terpotong di klien, terbaca persis 28672 byte).
     *
     * Jalur lama: sendBytes menulis head+body sekali jalan ke stream
     * socket mentah, lalu client.use langsung close(). Menutup socket
     * selagi masih ada data belum terbaca di receive buffer membuat
     * kernel mengirim RST, dan RST membuang data kirim yang belum
     * ter-ACK — body besar yang belum selesai terkirim ke cloudflared
     * terpotong di tengah walau Content-Length menjanjikan utuh.
     *
     * Perbaikannya urutan tutup yang benar: shutdownOutput (FIN
     * antre sesudah seluruh data), lalu drain sisa input sampai EOF
     * atau timeout singkat supaya receive buffer kosong, baru close
     * oleh client.use. Klien tidak tertahan: FIN sudah terkirim
     * sesudah body, drain hanya menahan thread ini sebentar.
     */
    private fun closeGracefully(socket: Socket, input: BufferedInputStream) {
        try {
            socket.shutdownOutput()
        } catch (e: Exception) {
            return
        }
        try {
            socket.soTimeout = DRAIN_TIMEOUT_MS
            val buffer = ByteArray(8192)
            var drained = 0
            while (drained < DRAIN_MAX_BYTES) {
                val n = input.read(buffer)
                if (n < 0) break
                drained += n
            }
        } catch (e: Exception) {
            // timeout / koneksi sudah ditutup klien: selesai, close biasa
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
            // Stateless tanpa SSE: GET (stream server->client) dan
            // DELETE (akhiri sesi) tidak didukung -> 405 sesuai spec.
            path == "/mcp" -> sendBytes(
                socket, 405, "application/json",
                JSONObject().put("error", "method not allowed: server MCP stateless, gunakan POST")
                    .toString().toByteArray(Charsets.UTF_8),
                extraHeaders = mapOf("Allow" to "POST"),
            )
            else -> sendJson(socket, 404, JSONObject().put("error", "not found"))
        }
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        val token = tokenProvider()
        return token.isNotEmpty() && headers["authorization"] == "Bearer $token"
    }

    // ------------------------------------------------------------------
    // Transfer biner endpoint files (v0.6.2)
    // ------------------------------------------------------------------

    /**
     * Download/upload biner streaming untuk file besar. Jalur MCP JSON
     * membayar base64 +33% dan (sebelum v0.6.2) duplikasi
     * structuredContent; endpoint ini mengirim byte mentah per potong
     * 64 KB, tidak pernah memuat file utuh ke RAM, dan jalan paralel
     * per koneksi (pool thread yang sama dengan /mcp).
     */
    private fun handleFiles(
        socket: Socket,
        method: String,
        path: String,
        query: String,
        headers: Map<String, String>,
        input: BufferedInputStream,
        contentLength: Long,
    ) {
        if (!authorized(headers)) {
            sendJson(socket, 401, JSONObject().put("error", "unauthorized"))
            return
        }
        val params = parseQuery(query)
        when {
            method == "GET" && path == "/files/download" ->
                handleDownload(socket, params, headers)
            method == "POST" && path == "/files/upload" ->
                handleUpload(socket, params, input, contentLength)
            path == "/files/download" || path == "/files/upload" -> sendBytes(
                socket, 405, "application/json",
                JSONObject().put(
                    "error",
                    "method not allowed: download pakai GET, upload pakai POST"
                ).toString().toByteArray(Charsets.UTF_8),
                extraHeaders = mapOf(
                    "Allow" to if (path == "/files/download") "GET" else "POST"
                ),
            )
            else -> sendJson(socket, 404, JSONObject().put("error", "not found"))
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val params = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) pair.substring(0, idx) else pair
            val value = if (idx >= 0) pair.substring(idx + 1) else ""
            try {
                params[URLDecoder.decode(key, "UTF-8")] =
                    URLDecoder.decode(value, "UTF-8")
            } catch (e: Exception) {
                params[key] = value
            }
        }
        return params
    }

    private fun handleDownload(
        socket: Socket,
        params: Map<String, String>,
        headers: Map<String, String>,
    ) {
        val pathArg = params["path"] ?: ""
        if (pathArg.isEmpty()) {
            sendJson(socket, 400, JSONObject().put("error", "parameter path kosong"))
            return
        }
        val file = tools.resolveFile(pathArg)
        if (!file.isFile) {
            sendJson(
                socket, 404,
                JSONObject().put("error", "file tidak ditemukan: ${file.absolutePath}")
            )
            return
        }
        val size = file.length()
        var start = 0L
        var end = size - 1
        var partial = false
        val range = headers["range"]?.trim()
        if (!range.isNullOrEmpty()) {
            val parsed = parseRange(range, size)
            if (parsed == null) {
                sendBytes(
                    socket, 416, "application/json",
                    JSONObject().put("error", "range tidak valid: $range")
                        .toString().toByteArray(Charsets.UTF_8),
                    extraHeaders = mapOf("Content-Range" to "bytes */$size"),
                )
                return
            }
            start = parsed.first
            end = parsed.second
            partial = true
        }
        val length = if (size == 0L) 0L else end - start + 1
        val extra = mutableMapOf("Accept-Ranges" to "bytes")
        if (partial) extra["Content-Range"] = "bytes $start-$end/$size"
        val started = System.currentTimeMillis()
        tools.logNote(
            "transfer download mulai: ${file.absolutePath} " +
                "($length dari $size byte${if (partial) ", range $start-$end" else ""})"
        )
        var sent = 0L
        try {
            val out = BufferedOutputStream(socket.getOutputStream(), WRITE_BUFFER_BYTES)
            out.write(
                headBytes(
                    if (partial) 206 else 200,
                    "application/octet-stream", length, extra,
                )
            )
            if (length > 0) {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(start)
                    val buffer = ByteArray(STREAM_CHUNK_BYTES)
                    var remaining = length
                    while (remaining > 0) {
                        val n = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        sent += n
                        StatsStore.addBytes(download = true, count = n.toLong())
                        remaining -= n
                    }
                }
            }
            out.flush()
            val seconds = (System.currentTimeMillis() - started) / 1000.0
            tools.logNote(
                "transfer download selesai: ${file.absolutePath} " +
                    "$sent byte dalam ${"%.1f".format(seconds)} detik"
            )
            StatsStore.recordTransfer(
                file.name, download = true, bytes = sent,
                durationMs = System.currentTimeMillis() - started,
            )
        } catch (e: Exception) {
            tools.logNote(
                "peringatan: transfer download terputus: ${file.absolutePath} " +
                    "terkirim $sent dari $length byte: ${e.message}"
            )
            throw e
        }
    }

    /** Range satu rentang: bytes=start-end | start- | -suffix. */
    private fun parseRange(range: String, size: Long): Pair<Long, Long>? {
        if (size == 0L) return null
        val spec = range.removePrefix("bytes=").trim()
        if (spec.contains(",")) return null // multi-range tidak didukung
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()
        return try {
            when {
                startPart.isEmpty() -> {
                    val suffix = endPart.toLong()
                    if (suffix <= 0) null
                    else maxOf(0L, size - suffix) to size - 1
                }
                endPart.isEmpty() -> {
                    val start = startPart.toLong()
                    if (start < 0 || start >= size) null else start to size - 1
                }
                else -> {
                    val start = startPart.toLong()
                    val end = minOf(endPart.toLong(), size - 1)
                    if (start < 0 || start > end) null else start to end
                }
            }
        } catch (e: NumberFormatException) {
            null
        }
    }

    private fun handleUpload(
        socket: Socket,
        params: Map<String, String>,
        input: BufferedInputStream,
        contentLength: Long,
    ) {
        if (tools.isReadOnly) {
            tools.logNote(
                "peringatan: upload biner tidak dijalankan, mode read-only aktif"
            )
            sendJson(
                socket, 403,
                JSONObject().put(
                    "error",
                    "upload ditolak: mode read-only aktif di DevMCP. " +
                        "Matikan mode read-only di tab Pengaturan > Keamanan " +
                        "untuk mengizinkannya."
                )
            )
            return
        }
        val pathArg = params["path"] ?: ""
        if (pathArg.isEmpty()) {
            sendJson(socket, 400, JSONObject().put("error", "parameter path kosong"))
            return
        }
        val offset = params["offset"]?.toLongOrNull() ?: 0L
        if (offset < 0) {
            sendJson(socket, 400, JSONObject().put("error", "offset tidak boleh negatif"))
            return
        }
        val truncate = params["truncate"] == "1" && offset == 0L
        val file = tools.resolveFile(pathArg)
        val started = System.currentTimeMillis()
        tools.logNote(
            "transfer upload mulai: ${file.absolutePath} " +
                "(offset $offset, $contentLength byte${if (truncate) ", truncate" else ""})"
        )
        var written = 0L
        try {
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                if (truncate) raf.setLength(0)
                raf.seek(offset)
                val buffer = ByteArray(STREAM_CHUNK_BYTES)
                var remaining = contentLength
                while (remaining > 0) {
                    val n = input.read(
                        buffer, 0, minOf(buffer.size.toLong(), remaining).toInt()
                    )
                    if (n < 0) break
                    raf.write(buffer, 0, n)
                    written += n
                    StatsStore.addBytes(download = false, count = n.toLong())
                    remaining -= n
                }
            }
        } catch (e: Exception) {
            tools.logNote(
                "peringatan: transfer upload gagal: ${file.absolutePath} " +
                    "tertulis $written dari $contentLength byte: ${e.message}"
            )
            sendJson(
                socket, 500,
                JSONObject().put("error", "upload gagal: ${e.message}")
                    .put("bytes_written", written)
            )
            return
        }
        val seconds = (System.currentTimeMillis() - started) / 1000.0
        tools.logNote(
            "transfer upload selesai: ${file.absolutePath} " +
                "$written byte dalam ${"%.1f".format(seconds)} detik"
        )
        StatsStore.recordTransfer(
            file.name, download = false, bytes = written,
            durationMs = System.currentTimeMillis() - started,
        )
        if (written < contentLength) {
            sendJson(
                socket, 400,
                JSONObject().put(
                    "error",
                    "body terpotong: diterima $written dari $contentLength byte"
                ).put("path", file.absolutePath)
                    .put("offset", offset)
                    .put("bytes_written", written)
                    .put("total", file.length())
            )
            return
        }
        sendJson(
            socket, 200,
            JSONObject()
                .put("path", file.absolutePath)
                .put("offset", offset)
                .put("bytes_written", written)
                .put("total", file.length())
        )
    }

    private fun handleMcp(socket: Socket, headers: Map<String, String>, body: ByteArray) {
        if (!authorized(headers)) {
            sendJson(socket, 401, JSONObject().put("error", "unauthorized"))
            return
        }
        // Header MCP-Protocol-Version (spec 2025-06-18+) dicek longgar:
        // tidak ada / versi dikenal / versi asing semua dilayani;
        // negosiasi resmi terjadi di initialize. Menolak versi asing
        // dengan 400 akan memutus klien yang lebih baru dari server.
        val text = String(body, Charsets.UTF_8).trim()
        val single: JSONObject?
        val batch: org.json.JSONArray?
        try {
            if (text.startsWith("[")) {
                batch = org.json.JSONArray(text)
                single = null
            } else {
                single = JSONObject(text.ifEmpty { "{}" })
                batch = null
            }
        } catch (e: Exception) {
            // Parse error JSON-RPC: HTTP 400 + code -32700, id null.
            sendJson(socket, 400, rpcError(JSONObject.NULL, -32700, "Parse error"))
            return
        }
        if (batch != null) {
            // Batch JSON-RPC (diizinkan spec 2025-03-26, dihapus di
            // 2025-06-18; klien lama/standar sekarang tidak memakainya,
            // diterima supaya klien lama lain tidak putus).
            if (batch.length() == 0) {
                sendJson(socket, 400, rpcError(JSONObject.NULL, -32600, "Invalid Request: batch kosong"))
                return
            }
            val responses = org.json.JSONArray()
            for (i in 0 until batch.length()) {
                val item = batch.optJSONObject(i)
                if (item == null) {
                    responses.put(rpcError(JSONObject.NULL, -32600, "Invalid Request"))
                } else {
                    dispatch(item)?.let { responses.put(it) }
                }
            }
            if (responses.length() == 0) {
                sendBytes(socket, 202, "application/json", ByteArray(0))
            } else {
                sendBytes(
                    socket, 200, "application/json",
                    responses.toString().toByteArray(Charsets.UTF_8),
                    acceptGzip = acceptsGzip(headers),
                )
            }
            return
        }
        val response = dispatch(single!!)
        if (response == null) {
            // Notification: 202 tanpa body per spec.
            sendBytes(socket, 202, "application/json", ByteArray(0))
            return
        }
        val accept = headers["accept"] ?: ""
        val firstAccept = accept.split(",").firstOrNull()?.trim() ?: ""
        if (accept.contains("text/event-stream") && firstAccept != "application/json") {
            val sse = "data: $response\n\n".toByteArray(Charsets.UTF_8)
            sendBytes(socket, 200, "text/event-stream", sse)
            return
        }
        sendBytes(
            socket, 200, "application/json",
            response.toString().toByteArray(Charsets.UTF_8),
            acceptGzip = acceptsGzip(headers),
        )
    }

    private fun rpcError(id: Any, code: Int, message: String): JSONObject =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))

    private fun rpcResult(id: Any, result: JSONObject): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)

    /**
     * Satu pesan JSON-RPC -> pesan respons, atau null untuk
     * notification (tidak ada respons). Jalur klien lama tidak
     * berubah: id diteruskan apa adanya, hasil tools/call tetap
     * content[0].text berisi JSON + isError.
     */
    private fun dispatch(request: JSONObject): JSONObject? {
        val id: Any = if (request.has("id")) request.opt("id") ?: JSONObject.NULL
            else JSONObject.NULL
        val method = request.optString("method", "")
        if (method.startsWith("notifications/")) return null
        if (method.isEmpty()) {
            return rpcError(id, -32600, "Invalid Request: method kosong")
        }
        val jsonrpc = request.optString("jsonrpc", "")
        if (jsonrpc.isNotEmpty() && jsonrpc != "2.0") {
            return rpcError(id, -32600, "Invalid Request: jsonrpc harus 2.0")
        }
        val params = request.optJSONObject("params") ?: JSONObject()
        return try {
            rpcResult(id, handleRpc(method, params))
        } catch (e: RpcException) {
            rpcError(id, e.code, e.message ?: "error")
        } catch (e: Exception) {
            rpcError(id, -32603, e.message ?: "Internal error")
        }
    }

    private class RpcException(val code: Int, message: String) : Exception(message)

    private fun handleRpc(method: String, params: JSONObject): JSONObject {
        return when (method) {
            "initialize" -> JSONObject()
                .put(
                    "protocolVersion",
                    negotiateProtocolVersion(params.optString("protocolVersion", ""))
                )
                .put(
                    "capabilities",
                    JSONObject().put(
                        "tools",
                        JSONObject().put("listChanged", false)
                    )
                )
                .put(
                    "serverInfo",
                    JSONObject()
                        .put("name", "devmcp")
                        .put("title", "DevMCP (HP Android user)")
                        .put("version", BuildConfig.VERSION_NAME)
                )
                .put(
                    "instructions",
                    "DevMCP menjalankan tool di HP Android user (root shell, " +
                        "file di folder kerja /sdcard/DevMCP, UI automation, " +
                        "ADB wireless ke HP lain). Path relatif tool file " +
                        "resolve ke folder kerja. Mode read-only / toggle " +
                        "keamanan di app bisa menolak tool pengubah keadaan " +
                        "dengan isError berisi alasannya."
                )
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", tools.listJson())
            // Capability resources/prompts tidak dideklarasikan, tapi
            // daftar kosong lebih ramah daripada error untuk klien yang
            // tetap memprobe-nya.
            "resources/list" -> JSONObject().put("resources", org.json.JSONArray())
            "resources/templates/list" ->
                JSONObject().put("resourceTemplates", org.json.JSONArray())
            "prompts/list" -> JSONObject().put("prompts", org.json.JSONArray())
            "tools/call" -> {
                val name = params.optString("name", "")
                if (name.isEmpty()) {
                    throw RpcException(-32602, "Invalid params: name kosong")
                }
                // Tool tidak dikenal = error JSON-RPC -32602 (invalid
                // params), bukan isError, sesuai spec.
                if (!tools.has(name)) {
                    throw RpcException(-32602, "tool tidak dikenal: $name")
                }
                val arguments = when {
                    !params.has("arguments") || params.isNull("arguments") -> JSONObject()
                    else -> params.optJSONObject("arguments")
                        ?: throw RpcException(-32602, "Invalid params: arguments harus object")
                }
                try {
                    val result = tools.call(name, arguments)
                    val resultText = result.toString()
                    val payload = JSONObject()
                        .put(
                            "content",
                            org.json.JSONArray().put(
                                JSONObject().put("type", "text").put("text", resultText)
                            )
                        )
                    // structuredContent (spec 2025-06-18): objek hasil
                    // yang sama untuk klien standar; klien lama membaca
                    // content text. Hasil besar (>64 KB, mis. chunk file
                    // / screencap inline base64) TIDAK diduplikasi
                    // (v0.6.2): duplikasi menggandakan byte di kabel
                    // tunnel yang sempit.
                    if (resultText.length <= STRUCTURED_CONTENT_MAX_CHARS) {
                        payload.put("structuredContent", result)
                    }
                    payload.put("isError", false)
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
            else -> throw RpcException(-32601, "method tidak dikenal: $method")
        }
    }

    /**
     * Negosiasi versi protokol: versi klien yang didukung dibalas
     * persis; di luar itu dibalas versi didukung terdekat (klien lebih
     * baru -> terbaru yang didukung, klien lebih lama -> terlama,
     * di antaranya -> yang terdekat di bawahnya). Perbandingan string
     * tanggal ISO aman secara leksikografis.
     */
    private fun negotiateProtocolVersion(clientVersion: String): String {
        if (clientVersion in SUPPORTED_PROTOCOL_VERSIONS) return clientVersion
        if (clientVersion.isEmpty()) return SUPPORTED_PROTOCOL_VERSIONS.last()
        val lower = SUPPORTED_PROTOCOL_VERSIONS.filter { it < clientVersion }
        return if (lower.isEmpty()) SUPPORTED_PROTOCOL_VERSIONS.first() else lower.last()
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
        // Balasan panel arahan belum dibaca + jeda kendali layar:
        // agen melihatnya di cek health rutin, panel user tidak
        // dibiarkan menggantung tanpa jawaban.
        try {
            OverlayStore.init(context)
            payload.put(
                "overlay_replies_pending",
                OverlayStore.pendingReplyCount(),
            )
            payload.put(
                "screen_indicator_paused",
                com.arbdevai.devmcp.ScreenIndicator.isPaused(),
            )
        } catch (e: Exception) {
            // best effort, health tidak boleh gagal karenanya
        }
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

    private fun acceptsGzip(headers: Map<String, String>): Boolean =
        headers["accept-encoding"]?.contains("gzip", ignoreCase = true) == true

    private fun sendJson(socket: Socket, status: Int, payload: JSONObject) {
        sendBytes(socket, status, "application/json", payload.toString().toByteArray(Charsets.UTF_8))
    }

    private fun headBytes(
        status: Int,
        contentType: String,
        contentLength: Long,
        extraHeaders: Map<String, String> = emptyMap(),
    ): ByteArray {
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            206 -> "Partial Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            416 -> "Range Not Satisfiable"
            500 -> "Internal Server Error"
            else -> "OK"
        }
        val head = StringBuilder()
            .append("HTTP/1.1 $status $reason\r\n")
            .append("Content-Type: $contentType\r\n")
            .append("Content-Length: $contentLength\r\n")
        for ((key, value) in extraHeaders) {
            head.append("$key: $value\r\n")
        }
        head.append("Connection: close\r\n\r\n")
        return head.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun sendBytes(
        socket: Socket,
        status: Int,
        contentType: String,
        data: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
        acceptGzip: Boolean = false,
    ) {
        // Gzip (v0.6.2) hanya untuk body teks besar >64 KB bila
        // klien menawarkan Accept-Encoding: gzip: log/teks JSON
        // memampat baik di tunnel sempit. Dipakai hanya bila hasil
        // kompres benar-benar lebih kecil (base64 acak tidak
        // memampat, CPU tidak dibuang percuma).
        var body = data
        var headersOut = extraHeaders
        if (acceptGzip && data.size > GZIP_MIN_BYTES) {
            try {
                val compressed = ByteArrayOutputStream().use { baos ->
                    GZIPOutputStream(baos).use { it.write(data) }
                    baos.toByteArray()
                }
                if (compressed.size < data.size) {
                    body = compressed
                    headersOut = extraHeaders + ("Content-Encoding" to "gzip")
                }
            } catch (e: Exception) {
                // kompres gagal: kirim apa adanya
            }
        }
        val headBytes = headBytes(status, contentType, body.size.toLong(), headersOut)
        // Tulis lewat buffer 64 KB dan body per potong 32 KB sampai
        // habis, flush sebelum kembali (handle lalu shutdownOutput +
        // drain, lihat closeGracefully). Jalur lama menulis seluruh
        // body sekali out.write(data) ke stream mentah lalu socket
        // langsung ditutup client.use — body besar terpotong di
        // klien (bug v0.5.1). Kegagalan di tengah dicatat dengan
        // jumlah byte yang sempat terkirim, tidak ditelan diam-diam.
        var written = 0
        try {
            val out = BufferedOutputStream(socket.getOutputStream(), WRITE_BUFFER_BYTES)
            out.write(headBytes)
            written += headBytes.size
            var offset = 0
            while (offset < body.size) {
                val chunk = minOf(WRITE_CHUNK_BYTES, body.size - offset)
                out.write(body, offset, chunk)
                offset += chunk
                written += chunk
            }
            out.flush()
        } catch (e: Exception) {
            ServerState.log(
                "peringatan: respons HTTP $status terpotong, terkirim " +
                    "$written dari ${headBytes.size + body.size} byte: ${e.message}"
            )
            throw e
        }
    }

    companion object {
        /** Versi protokol MCP yang didukung, urut lama ke baru. */
        private val SUPPORTED_PROTOCOL_VERSIONS =
            listOf("2025-03-26", "2025-06-18", "2025-11-25")
        private const val SEND_BUFFER_BYTES = 256 * 1024
        private const val WRITE_BUFFER_BYTES = 64 * 1024
        private const val WRITE_CHUNK_BYTES = 32 * 1024
        private const val STREAM_CHUNK_BYTES = 64 * 1024
        private const val STRUCTURED_CONTENT_MAX_CHARS = 64 * 1024
        private const val GZIP_MIN_BYTES = 64 * 1024
        private const val DRAIN_TIMEOUT_MS = 1_500
        private const val DRAIN_MAX_BYTES = 256 * 1024
    }
}

private fun MutableList<Byte>.toByteArray(): ByteArray {
    val result = ByteArray(size)
    for (i in indices) result[i] = this[i]
    return result
}
