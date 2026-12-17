package com.arbdevai.devmcp.core

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPair
import java.security.PrivateKey
import java.security.Security
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.conscrypt.Conscrypt
import org.json.JSONArray
import org.json.JSONObject

/** Error ADB wireless dengan pesan Indonesia yang aman ditampilkan. */
class AdbWirelessException(message: String) : Exception(message)

/**
 * Satu perangkat ADB dikenal. Identitasnya host; port pairing dan
 * port connect memang berbeda di Wireless debugging, jadi keduanya
 * disimpan terpisah. Serial mengikuti format adb: host:port-connect
 * (atau host:port-pairing bila belum pernah connect).
 */
data class AdbDevice(
    val host: String,
    val connectPort: Int = 0,
    val pairingPort: Int = 0,
    val paired: Boolean = false,
    val connected: Boolean = false,
    val lastSeenMs: Long = 0L,
    val lastError: String? = null,
) {
    val serial: String
        get() = "$host:${if (connectPort > 0) connectPort else pairingPort}"

    val status: String
        get() = when {
            connected -> "terhubung"
            paired && connectPort > 0 -> "sudah pair, belum terhubung"
            paired -> "sudah pair, belum terhubung — tap Sambung"
            else -> "dikenal, belum terhubung"
        }
}

data class AdbShellResult(
    val serial: String,
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
)

data class AdbTransferResult(
    val serial: String,
    val localPath: String,
    val remotePath: String,
    val size: Long,
)

data class AdbInstallResult(
    val serial: String,
    val localPath: String,
    val size: Long,
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
)

data class AdbScreencapResult(
    val serial: String,
    val pngBytes: ByteArray,
)

/**
 * Manager ADB wireless proses-wide (v0.4.0): pair/connect/disconnect
 * ke HP lain Android 11+ dan shell di perangkat itu, lewat
 * libadb-android 3.1.1 (TLS + SPAKE2) — pendekatan sama persis
 * DrxTool yang terbukti, tanpa binary adb.
 *
 * Satu AbsAdbConnectionManager per host (libadb memegang satu
 * koneksi per manager). Kunci pairing privat di filesDir/adb
 * (AdbKeyStore), daftar perangkat dikenal di Settings privat.
 * Kode pairing tidak pernah disimpan atau di-log.
 *
 * Shell memakai protokol shell,v2,raw: stdout, stderr, dan exit
 * code terpisah sebagai paket ber-ID (0 stdin, 1 stdout, 2 stderr,
 * 3 exit, 4 tutup stdin), bukan digabung seperti shell lama.
 */
object AdbWirelessManager {
    internal class Session(val manager: DevMcpAdbConnectionManager) {
        /** Serialisasi operasi stream per perangkat (libadb tidak
         *  suka stream shell paralel — pelajaran DrxTool). */
        val lock = ReentrantLock()
    }

    private val _devices = MutableStateFlow<List<AdbDevice>>(emptyList())
    val devices: StateFlow<List<AdbDevice>> = _devices.asStateFlow()

    private val recordsLock = Any()
    private val connectionLock = ReentrantLock()
    private val records = LinkedHashMap<String, AdbDevice>()
    private val sessions = HashMap<String, Session>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var settings: Settings? = null

    @Volatile
    private var loaded = false

    fun init(context: Context) {
        if (loaded && appContext != null) return
        synchronized(recordsLock) {
            if (loaded && appContext != null) return
            appContext = context.applicationContext
            AdbLog.attachFallback(context.applicationContext)
            settings = Settings(context.applicationContext)
            installConscryptProvider()
            loadRecordsLocked()
            loaded = true
            publishLocked()
        }
    }

    /**
     * Conscrypt bundel wajib untuk SPAKE2: libadb memanggil refleksi
     * org.conscrypt.Conscrypt.exportKeyingMaterial, yang tidak ada di
     * Conscrypt platform Android 14 (terbukti di DrxTool). Dipasang
     * sekali saat manager pertama dipakai, bukan saat app Start,
     * supaya jalur lain tidak berubah bila ADB tidak dipakai.
     */
    private fun installConscryptProvider() {
        try {
            if (Security.getProvider("Conscrypt") == null) {
                Security.insertProviderAt(Conscrypt.newProvider(), 1)
            }
        } catch (_: Throwable) {
            // Bila provider gagal dipasang, pair akan gagal dengan
            // pesan libadb apa adanya; jangan gagalkan app.
        }
    }

    private fun requireContext(): Context =
        appContext ?: throw AdbWirelessException(
            "ADB wireless belum diinisialisasi. Start server DevMCP dulu."
        )

    // ------------------------------------------------------------------
    // Pair / connect / disconnect / devices
    // ------------------------------------------------------------------

    fun pair(hostRaw: String, port: Int, codeRaw: String): AdbDevice {
        val host = validateHost(hostRaw)
        validatePort(port, "port pairing")
        val code = codeRaw.trim()
        if (!code.matches(Regex("\\d{6}"))) {
            throw AdbWirelessException("kode pairing harus 6 digit angka")
        }
        requireContext()
        return connectionLock.withLock {
            val session = sessionFor(host)
            try {
                session.manager.setHostAddress(host)
                val ok = session.manager.pair(host, port, code)
                if (!ok) {
                    throw AdbWirelessException(
                        "Pairing ke $host:$port gagal. Periksa kode dan " +
                            "port pairing, dan pastikan dialog \"Pair " +
                            "device with pairing code\" di HP satunya " +
                            "tetap terbuka."
                    )
                }
                AdbLog.i("ADB", "Pairing berhasil: $host:$port")
                updateRecord(host) {
                    it.copy(
                        pairingPort = port,
                        paired = true,
                        lastSeenMs = System.currentTimeMillis(),
                        lastError = null,
                    )
                }
            } catch (e: AdbWirelessException) {
                AdbLog.e("ADB", "Pairing gagal: $host:$port — ${e.message}")
                markError(host, e.message)
                throw e
            } catch (t: Throwable) {
                val raw = safeMessage(t, code)
                // ECONNREFUSED diterjemahkan, bukan ditampilkan
                // mentah: penyebab tersering port pairing basi
                // (dialog ditutup/dibuka ulang, port ganti) —
                // kejadian nyata 2026-12-17 tiga kali berturut-turut.
                val msg = if (isAdbConnectionRefused(raw)) {
                    "Pairing ke $host:$port ditolak HP satunya " +
                        "(koneksi ditolak). Dialog pairing kemungkinan " +
                        "sudah tertutup atau port pairing sudah ganti " +
                        "— port itu berubah tiap dialog dibuka ulang. " +
                        "Buka lagi dialog \"Pair device with pairing " +
                        "code\" di HP satunya, tunggu deteksi segar " +
                        "di form, lalu ketik kode barunya."
                } else {
                    "Pairing ke $host:$port gagal: " + raw +
                        ". Pastikan Wireless debugging aktif, dialog " +
                        "pairing tetap terbuka, dan kedua HP di " +
                        "jaringan yang sama."
                }
                AdbLog.e("ADB", "Pairing gagal: $host:$port — $msg")
                markError(host, msg)
                throw AdbWirelessException(msg)
            }
        }
    }

    fun connect(hostRaw: String, port: Int): AdbDevice {
        val host = validateHost(hostRaw)
        validatePort(port, "port connect")
        requireContext()
        return connectionLock.withLock {
            val session = sessionFor(host)
            val existing = synchronized(recordsLock) { records[hostKey(host)] }
            if (session.manager.isConnected() &&
                existing?.connectPort == port
            ) {
                return@withLock updateRecord(host) {
                    it.copy(
                        connected = true,
                        lastSeenMs = System.currentTimeMillis(),
                        lastError = null,
                    )
                }
            }
            try {
                if (session.manager.isConnected()) {
                    try {
                        session.manager.disconnect()
                    } catch (_: Throwable) {
                    }
                }
                session.manager.setHostAddress(host)
                val ok = session.manager.connect(host, port)
                if (!ok && !session.manager.isConnected()) {
                    throw AdbWirelessException(
                        "Connect ke $host:$port gagal. Pastikan HP " +
                            "satunya sudah di-pair dari DevMCP, Wireless " +
                            "debugging aktif, dan port connect benar " +
                            "(port di layar utama Wireless debugging, " +
                            "bukan port pairing)."
                    )
                }
                AdbLog.i("ADB", "Connect berhasil: $host:$port")
                updateRecord(host) {
                    it.copy(
                        connectPort = port,
                        connected = true,
                        lastSeenMs = System.currentTimeMillis(),
                        lastError = null,
                    )
                }
            } catch (e: AdbWirelessException) {
                AdbLog.e("ADB", "Connect gagal: $host:$port — ${e.message}")
                markError(host, e.message)
                throw e
            } catch (t: Throwable) {
                val raw = safeMessage(t, null)
                val msg = if (isAdbConnectionRefused(raw)) {
                    "Sambung ke $host:$port ditolak HP satunya " +
                        "(koneksi ditolak). Wireless debugging mungkin " +
                        "mati atau port connect sudah ganti. Nyalakan " +
                        "lagi Wireless debugging di HP itu dan " +
                        "cocokkan port connect di layar utamanya " +
                        "(bukan port pairing), lalu coba sambung lagi."
                } else {
                    "Connect ke $host:$port gagal: " + raw +
                        ". Pastikan sudah pair, Wireless debugging " +
                        "aktif, dan kedua HP di jaringan yang sama."
                }
                AdbLog.e("ADB", "Connect gagal: $host:$port — $msg")
                markError(host, msg)
                throw AdbWirelessException(msg)
            }
        }
    }

    /**
     * Putuskan satu perangkat (serial/host/port) atau semua bila
     * ketiganya kosong. Kembalikan serial yang diputuskan.
     */
    fun disconnect(
        serial: String? = null,
        host: String? = null,
        port: Int? = null,
    ): List<String> {
        requireContext()
        return connectionLock.withLock {
            refreshConnectedLocked()
            val targets = if (serial.isNullOrBlank() &&
                host.isNullOrBlank() && port == null
            ) {
                synchronized(recordsLock) {
                    records.values.filter { it.connected }
                }
            } else {
                listOf(resolveRecord(serial, host, port, mustBeConnected = false))
            }
            val done = mutableListOf<String>()
            for (target in targets) {
                val session = synchronized(recordsLock) {
                    sessions[hostKey(target.host)]
                }
                try {
                    session?.manager?.disconnect()
                } catch (_: Throwable) {
                }
                updateRecord(target.host) {
                    it.copy(connected = false, lastError = null)
                }
                done += target.serial
            }
            if (done.isNotEmpty()) {
                AdbLog.i("ADB", "Disconnect: ${done.joinToString(", ")}")
            }
            done
        }
    }

    fun devices(): List<AdbDevice> {
        requireContext()
        connectionLock.withLock { refreshConnectedLocked() }
        return _devices.value
    }

    // ------------------------------------------------------------------
    // Shell (shell,v2,raw)
    // ------------------------------------------------------------------

    fun shell(
        command: String,
        serial: String? = null,
        host: String? = null,
        port: Int? = null,
        timeoutSec: Int = 60,
    ): AdbShellResult {
        if (command.isBlank()) throw AdbWirelessException("command kosong")
        val (device, result) = binaryShell(
            command, serial, host, port, timeoutSec, MAX_SHELL_OUTPUT
        )
        return AdbShellResult(
            serial = device.serial,
            stdout = String(result.stdout, Charsets.UTF_8),
            stderr = String(result.stderr, Charsets.UTF_8),
            exitCode = result.exitCode,
            stdoutTruncated = result.stdoutTruncated,
            stderrTruncated = result.stderrTruncated,
        )
    }

    /**
     * Shell v2 biner: stdout tidak dikonversi teks (untuk screencap
     * PNG). Stdin langsung ditutup supaya perintah yang membaca
     * stdin mendapat EOF.
     */
    private fun binaryShell(
        command: String,
        serial: String?,
        host: String?,
        port: Int?,
        timeoutSec: Int,
        maxBytesPerStream: Int,
    ): Pair<AdbDevice, ShellPackets> {
        val (device, session) = resolveConnected(serial, host, port)
        return session.lock.withLock {
            val stream = openStream(session, "shell,v2,raw:$command", device)
            try {
                writeShellPacket(stream, SHELL_ID_CLOSE_STDIN, ByteArray(0))
                val result = readShellPackets(
                    stream, device, timeoutSec, maxBytesPerStream
                )
                device to result
            } finally {
                try {
                    stream.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // File + install + screencap perangkat lain (Bagian 2)
    // ------------------------------------------------------------------

    /**
     * Push satu file lokal ke perangkat lain lewat protokol sync ADB
     * (SEND/DATA/DONE), bukan base64 shell. Remote path harus absolut;
     * bila berakhiran "/", nama file lokal ditambahkan.
     */
    fun push(
        localFile: File,
        remotePathRaw: String,
        serial: String? = null,
        host: String? = null,
        port: Int? = null,
        timeoutSec: Int = 300,
    ): AdbTransferResult {
        if (!localFile.isFile) {
            throw AdbWirelessException(
                "file lokal tidak ada: ${localFile.absolutePath}"
            )
        }
        var remotePath = validateRemotePath(remotePathRaw)
        if (remotePath.endsWith("/")) remotePath += localFile.name
        val (device, session) = resolveConnected(serial, host, port)
        return session.lock.withLock {
            val stream = openStream(session, "sync:", device)
            try {
                runWithStreamTimeout(stream, device, timeoutSec, "push") {
                    val out = stream.openOutputStream()
                    val input = stream.openInputStream()
                    val pathAndMode = "$remotePath,$SYNC_FILE_MODE"
                    writeSyncPacket(out, "SEND", pathAndMode.toByteArray(Charsets.UTF_8))
                    FileInputStream(localFile).use { fileInput ->
                        val buffer = ByteArray(SYNC_CHUNK)
                        while (true) {
                            val read = fileInput.read(buffer)
                            if (read < 0) break
                            if (read > 0) {
                                writeSyncPacket(
                                    out, "DATA", buffer, read
                                )
                            }
                        }
                    }
                    writeSyncHeader(
                        out, "DONE",
                        (localFile.lastModified() / 1000L).toInt()
                    )
                    out.flush()
                    val (id, message) = readSyncResponse(input)
                    if (id != "OKAY") {
                        throw AdbWirelessException(
                            "Push ke ${device.serial}:$remotePath " +
                                "gagal: ${message.ifBlank { id }}"
                        )
                    }
                }
                updateRecord(device.host) {
                    it.copy(lastSeenMs = System.currentTimeMillis(), lastError = null)
                }
                AdbTransferResult(
                    serial = device.serial,
                    localPath = localFile.absolutePath,
                    remotePath = remotePath,
                    size = localFile.length(),
                )
            } finally {
                try {
                    stream.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Pull satu file dari perangkat lain lewat protokol sync ADB
     * (RECV/DATA/DONE) ke file lokal tujuan. Ditulis ke file .part
     * dulu lalu di-rename, jadi kegagalan tidak meninggalkan file
     * setengah yang terlihat sukses.
     */
    fun pull(
        remotePathRaw: String,
        destFile: File,
        serial: String? = null,
        host: String? = null,
        port: Int? = null,
        timeoutSec: Int = 300,
    ): AdbTransferResult {
        val remotePath = validateRemotePath(remotePathRaw)
        if (remotePath.endsWith("/")) {
            throw AdbWirelessException(
                "remote_path harus menunjuk file, bukan folder: $remotePath"
            )
        }
        val (device, session) = resolveConnected(serial, host, port)
        return session.lock.withLock {
            destFile.parentFile?.mkdirs()
            val partFile = File(destFile.parentFile, destFile.name + ".part")
            val stream = openStream(session, "sync:", device)
            var total = 0L
            try {
                runWithStreamTimeout(stream, device, timeoutSec, "pull") {
                    val out = stream.openOutputStream()
                    val input = stream.openInputStream()
                    writeSyncPacket(
                        out, "RECV", remotePath.toByteArray(Charsets.UTF_8)
                    )
                    out.flush()
                    FileOutputStream(partFile).use { fileOut ->
                        val buffer = ByteArray(SYNC_CHUNK)
                        while (true) {
                            val (id, length) = readSyncHeader(input)
                            when (id) {
                                "DATA" -> {
                                    if (length < 0 || length > MAX_SYNC_PACKET) {
                                        throw AdbWirelessException(
                                            "Respons sync pull dari " +
                                                "${device.serial} tidak " +
                                                "valid (panjang $length)."
                                        )
                                    }
                                    var remaining = length
                                    while (remaining > 0) {
                                        val toRead = minOf(buffer.size, remaining)
                                        val chunk = ByteArray(toRead)
                                        if (!readExact(input, chunk)) {
                                            throw AdbWirelessException(
                                                "Stream pull dari " +
                                                    "${device.serial} tertutup " +
                                                    "di tengah data."
                                            )
                                        }
                                        fileOut.write(chunk)
                                        remaining -= toRead
                                        total += toRead
                                        if (total > MAX_TRANSFER_BYTES) {
                                            throw AdbWirelessException(
                                                "File pull terlalu besar " +
                                                    "(maks $MAX_TRANSFER_BYTES byte)."
                                            )
                                        }
                                    }
                                }
                                "DONE" -> break
                                "FAIL" -> {
                                    val message = readSyncMessage(input, length)
                                    throw AdbWirelessException(
                                        "Pull ${device.serial}:$remotePath " +
                                            "gagal: ${message.ifBlank { "FAIL" }}"
                                    )
                                }
                                else -> throw AdbWirelessException(
                                    "Respons sync pull dari ${device.serial} " +
                                        "tidak dikenal: $id"
                                )
                            }
                        }
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }
                updateRecord(device.host) {
                    it.copy(lastSeenMs = System.currentTimeMillis(), lastError = null)
                }
                AdbTransferResult(
                    serial = device.serial,
                    localPath = destFile.absolutePath,
                    remotePath = remotePath,
                    size = total,
                )
            } catch (t: Throwable) {
                try {
                    partFile.delete()
                } catch (_: Throwable) {
                }
                throw t
            } finally {
                try {
                    stream.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Streaming install APK ke perangkat lain: byte APK dikirim
     * sebagai paket stdin shell v2 ke
     * `cmd package install -S <ukuran> -r -t`, lalu stdin ditutup
     * (paket close-stdin) dan stdout/stderr/exit dibaca terpisah.
     * Tidak ada file APK sementara di perangkat tujuan.
     */
    fun install(
        localFile: File,
        serial: String? = null,
        host: String? = null,
        port: Int? = null,
        timeoutSec: Int = 300,
    ): AdbInstallResult {
        if (!localFile.isFile) {
            throw AdbWirelessException(
                "file APK lokal tidak ada: ${localFile.absolutePath}"
            )
        }
        val size = localFile.length()
        val (device, session) = resolveConnected(serial, host, port)
        return session.lock.withLock {
            val command = "cmd package install -S $size -r -t"
            val stream = openStream(session, "shell,v2,raw:$command", device)
            try {
                val reader = ShellReader(stream, device, MAX_SHELL_OUTPUT)
                reader.start()
                try {
                    FileInputStream(localFile).use { fileInput ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val read = fileInput.read(buffer)
                            if (read < 0) break
                            if (read > 0) {
                                writeShellPacket(
                                    stream, SHELL_ID_STDIN,
                                    buffer.copyOf(read)
                                )
                            }
                        }
                    }
                    writeShellPacket(stream, SHELL_ID_CLOSE_STDIN, ByteArray(0))
                } catch (t: Throwable) {
                    try {
                        stream.close()
                    } catch (_: Throwable) {
                    }
                    reader.join(2_000)
                    throw AdbWirelessException(
                        "Gagal mengirim APK ke ${device.serial}: " +
                            safeMessage(t, null)
                    )
                }
                val result = reader.await(timeoutSec, stream, device)
                val stdout = String(result.stdout, Charsets.UTF_8)
                val stderr = String(result.stderr, Charsets.UTF_8)
                if (result.exitCode != 0 ||
                    !stdout.contains("Success", ignoreCase = true)
                ) {
                    val detail = (stdout + "\n" + stderr).trim()
                        .ifBlank { "exit ${result.exitCode}" }
                    throw AdbWirelessException(
                        "Install APK ke ${device.serial} gagal: $detail"
                    )
                }
                updateRecord(device.host) {
                    it.copy(lastSeenMs = System.currentTimeMillis(), lastError = null)
                }
                AdbInstallResult(
                    serial = device.serial,
                    localPath = localFile.absolutePath,
                    size = size,
                    stdout = stdout,
                    stderr = stderr,
                    exitCode = result.exitCode,
                )
            } finally {
                try {
                    stream.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** Screencap PNG perangkat lain (stdout biner shell v2). */
    fun screencapPng(
        serial: String? = null,
        host: String? = null,
        port: Int? = null,
        timeoutSec: Int = 60,
    ): AdbScreencapResult {
        val (device, result) = binaryShell(
            "screencap -p", serial, host, port, timeoutSec,
            MAX_SCREENSHOT_BYTES
        )
        if (result.exitCode != 0 || result.stdout.isEmpty()) {
            val detail = String(result.stderr, Charsets.UTF_8).trim()
                .ifBlank { "exit ${result.exitCode}" }
            throw AdbWirelessException(
                "Screencap ${device.serial} gagal: $detail"
            )
        }
        if (result.stdoutTruncated) {
            throw AdbWirelessException(
                "Screencap ${device.serial} terlalu besar " +
                    "(maks $MAX_SCREENSHOT_BYTES byte)."
            )
        }
        return AdbScreencapResult(device.serial, result.stdout)
    }

    private fun validateRemotePath(raw: String): String {
        val path = raw.trim()
        if (path.isEmpty() || !path.startsWith("/") ||
            path.contains('\n') || path.contains('\r') ||
            path.contains('\u0000')
        ) {
            throw AdbWirelessException(
                "remote_path harus path absolut di HP satunya, " +
                    "mis. /sdcard/Download/file.txt"
            )
        }
        return path
    }

    /**
     * Jalankan operasi stream sync di thread terpisah dengan timeout:
     * read/write socket blocking tidak merespons interrupt, jadi
     * timeout menutup stream supaya operasi lepas.
     */
    private fun runWithStreamTimeout(
        stream: AdbStream,
        device: AdbDevice,
        timeoutSec: Int,
        operation: String,
        block: () -> Unit,
    ) {
        val errorRef = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                block()
            } catch (t: Throwable) {
                errorRef.set(t)
            }
        }.apply {
            isDaemon = true
            name = "devmcp-adb-$operation"
            start()
        }
        worker.join(timeoutSec.coerceAtLeast(1) * 1000L)
        if (worker.isAlive) {
            try {
                stream.close()
            } catch (_: Throwable) {
            }
            worker.join(2_000)
            throw AdbWirelessException(
                "Operasi ADB $operation ke ${device.serial} timeout " +
                    "$timeoutSec detik; stream ditutup."
            )
        }
        errorRef.get()?.let { throw it }
    }

    private fun writeSyncHeader(out: OutputStream, id: String, value: Int) {
        val header = ByteArray(8)
        id.toByteArray(Charsets.US_ASCII).copyInto(header, 0, 0, 4)
        header[4] = (value and 0xFF).toByte()
        header[5] = ((value shr 8) and 0xFF).toByte()
        header[6] = ((value shr 16) and 0xFF).toByte()
        header[7] = ((value shr 24) and 0xFF).toByte()
        out.write(header)
    }

    private fun writeSyncPacket(
        out: OutputStream,
        id: String,
        payload: ByteArray,
        length: Int = payload.size,
    ) {
        writeSyncHeader(out, id, length)
        if (length > 0) out.write(payload, 0, length)
    }

    private fun readSyncHeader(input: InputStream): Pair<String, Int> {
        val header = ByteArray(8)
        if (!readExact(input, header)) {
            throw AdbWirelessException(
                "Stream sync ADB tertutup sebelum respons diterima."
            )
        }
        val id = String(header, 0, 4, Charsets.US_ASCII)
        val length = (header[4].toInt() and 0xFF) or
            ((header[5].toInt() and 0xFF) shl 8) or
            ((header[6].toInt() and 0xFF) shl 16) or
            ((header[7].toInt() and 0xFF) shl 24)
        return id to length
    }

    private fun readSyncMessage(input: InputStream, length: Int): String {
        if (length <= 0) return ""
        if (length > MAX_SYNC_PACKET) {
            throw AdbWirelessException(
                "Respons sync ADB tidak valid (panjang pesan $length)."
            )
        }
        val payload = ByteArray(length)
        if (!readExact(input, payload)) {
            throw AdbWirelessException(
                "Stream sync ADB tertutup di tengah pesan error."
            )
        }
        return String(payload, Charsets.UTF_8).trim()
    }

    private fun readSyncResponse(input: InputStream): Pair<String, String> {
        val (id, length) = readSyncHeader(input)
        val message = if (length > 0) readSyncMessage(input, length) else ""
        return id to message
    }

    internal class ShellPackets(
        val stdout: ByteArray,
        val stderr: ByteArray,
        val exitCode: Int,
        val stdoutTruncated: Boolean,
        val stderrTruncated: Boolean,
    )

    /**
     * Pembaca paket shell v2 di thread terpisah supaya timeout bisa
     * menutup stream (read socket blocking tidak merespons interrupt
     * — pelajaran DrxTool) dan supaya install streaming bisa membaca
     * respons sambil menulis stdin.
     */
    internal class ShellReader(
        private val stream: AdbStream,
        private val device: AdbDevice,
        private val maxBytesPerStream: Int,
    ) {
        private val resultRef = AtomicReference<ShellPackets?>()
        private val errorRef = AtomicReference<Throwable?>()
        private var thread: Thread? = null

        fun start() {
            thread = Thread {
                try {
                    resultRef.set(
                        AdbWirelessManager.parseShellPackets(
                            stream, device, maxBytesPerStream
                        )
                    )
                } catch (t: Throwable) {
                    errorRef.set(t)
                }
            }.apply {
                isDaemon = true
                name = "devmcp-adb-shell-reader"
                start()
            }
        }

        fun join(timeoutMs: Long) {
            thread?.join(timeoutMs)
        }

        fun await(
            timeoutSec: Int,
            streamToClose: AdbStream,
            device: AdbDevice,
        ): ShellPackets {
            val reader = thread
                ?: throw AdbWirelessException("Pembaca shell ADB belum jalan.")
            reader.join(timeoutSec.coerceAtLeast(1) * 1000L)
            if (reader.isAlive) {
                try {
                    streamToClose.close()
                } catch (_: Throwable) {
                }
                reader.join(2_000)
                throw AdbWirelessException(
                    "Perintah ADB di ${device.serial} timeout " +
                        "$timeoutSec detik; stream ditutup."
                )
            }
            errorRef.get()?.let { throw it }
            return resultRef.get()
                ?: throw AdbWirelessException(
                    "Perintah ADB di ${device.serial} tidak menghasilkan respons."
                )
        }
    }

    internal fun readShellPackets(
        stream: AdbStream,
        device: AdbDevice,
        timeoutSec: Int,
        maxBytesPerStream: Int,
    ): ShellPackets {
        val reader = ShellReader(stream, device, maxBytesPerStream)
        reader.start()
        return reader.await(timeoutSec, stream, device)
    }

    private fun parseShellPackets(
        stream: AdbStream,
        device: AdbDevice,
        maxBytesPerStream: Int,
    ): ShellPackets {
        val input = stream.openInputStream()
        val stdout = CappedBuffer(maxBytesPerStream)
        val stderr = CappedBuffer(maxBytesPerStream)
        var exitCode: Int? = null
        val header = ByteArray(5)
        while (true) {
            val gotHeader = try {
                readExact(input, header)
            } catch (_: IOException) {
                false
            }
            if (!gotHeader) break
            val id = header[0].toInt() and 0xFF
            val length = (header[1].toInt() and 0xFF) or
                ((header[2].toInt() and 0xFF) shl 8) or
                ((header[3].toInt() and 0xFF) shl 16) or
                ((header[4].toInt() and 0xFF) shl 24)
            if (length < 0 || length > MAX_SHELL_PACKET) {
                throw AdbWirelessException(
                    "Respons shell ADB dari ${device.serial} tidak " +
                        "valid (panjang paket $length)."
                )
            }
            val payload = ByteArray(length)
            if (length > 0 && !readExact(input, payload)) {
                throw AdbWirelessException(
                    "Stream shell ADB ke ${device.serial} tertutup di " +
                        "tengah paket."
                )
            }
            when (id) {
                SHELL_ID_STDOUT -> stdout.write(payload)
                SHELL_ID_STDERR -> stderr.write(payload)
                SHELL_ID_EXIT -> {
                    exitCode = if (payload.isNotEmpty()) {
                        payload[0].toInt() and 0xFF
                    } else {
                        0
                    }
                    return ShellPackets(
                        stdout.bytes(), stderr.bytes(), exitCode,
                        stdout.truncated, stderr.truncated,
                    )
                }
                // stdin/close-stdin/window-size dari server: abaikan.
                else -> Unit
            }
        }
        val code = exitCode
            ?: throw AdbWirelessException(
                "Stream shell ADB ke ${device.serial} tertutup sebelum " +
                    "perintah selesai (tidak ada exit code). Perangkat " +
                    "mungkin putus atau menolak shell v2."
            )
        return ShellPackets(
            stdout.bytes(), stderr.bytes(), code,
            stdout.truncated, stderr.truncated,
        )
    }

    internal fun writeShellPacket(stream: AdbStream, id: Int, payload: ByteArray) {
        val header = byteArrayOf(
            id.toByte(),
            (payload.size and 0xFF).toByte(),
            ((payload.size shr 8) and 0xFF).toByte(),
            ((payload.size shr 16) and 0xFF).toByte(),
            ((payload.size shr 24) and 0xFF).toByte(),
        )
        val out = stream.openOutputStream()
        out.write(header)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    /** Buffer byte berkapasitas: kelebihan dibuang tapi tetap dihitung. */
    internal class CappedBuffer(private val maxBytes: Int) {
        private val buffer = ByteArrayOutputStream()
        var truncated: Boolean = false
            private set

        fun write(data: ByteArray) {
            val room = maxBytes - buffer.size()
            if (room <= 0) {
                if (data.isNotEmpty()) truncated = true
                return
            }
            if (data.size > room) {
                buffer.write(data, 0, room)
                truncated = true
            } else {
                buffer.write(data)
            }
        }

        fun bytes(): ByteArray = buffer.toByteArray()
    }

    internal fun readExact(input: InputStream, target: ByteArray): Boolean {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) {
                if (offset == 0) return false
                throw EOFException("stream tertutup di tengah data")
            }
            if (read == 0) {
                // AdbInputStream bisa mengembalikan 0 saat belum ada
                // data; baca satu byte supaya tidak busy-loop.
                val single = input.read()
                if (single < 0) {
                    if (offset == 0) return false
                    throw EOFException("stream tertutup di tengah data")
                }
                target[offset] = single.toByte()
                offset++
            } else {
                offset += read
            }
        }
        return true
    }

    // ------------------------------------------------------------------
    // Resolusi perangkat + sesi
    // ------------------------------------------------------------------

    internal fun resolveConnected(
        serial: String?,
        host: String?,
        port: Int?,
    ): Pair<AdbDevice, Session> {
        requireContext()
        connectionLock.withLock { refreshConnectedLocked() }
        val device = resolveRecord(serial, host, port, mustBeConnected = true)
        val session = synchronized(recordsLock) { sessions[hostKey(device.host)] }
            ?: throw AdbWirelessException(
                "Perangkat ${device.serial} belum terhubung. " +
                    "Jalankan adb_connect dulu."
            )
        if (!session.manager.isConnected()) {
            updateRecord(device.host) { it.copy(connected = false) }
            throw AdbWirelessException(
                "Koneksi ADB ke ${device.serial} sudah putus. " +
                    "Jalankan adb_connect lagi (port connect bisa " +
                    "berubah tiap Wireless debugging dinyalakan ulang)."
            )
        }
        return device to session
    }

    private fun resolveRecord(
        serial: String?,
        host: String?,
        port: Int?,
        mustBeConnected: Boolean,
    ): AdbDevice {
        val all = synchronized(recordsLock) { records.values.toList() }
        val serialArg = serial?.trim().orEmpty()
        val hostArg = host?.trim().orEmpty()
        val candidates = when {
            serialArg.isNotEmpty() -> all.filter {
                it.serial == serialArg || it.host == serialArg ||
                    serialArg == "${it.host}:${it.pairingPort}" ||
                    serialArg == "${it.host}:${it.connectPort}"
            }
            hostArg.isNotEmpty() -> all.filter {
                it.host.equals(hostArg, ignoreCase = true) &&
                    (port == null || port == it.connectPort ||
                        port == it.pairingPort)
            }
            else -> all
        }
        if (candidates.isEmpty()) {
            val wanted = when {
                serialArg.isNotEmpty() -> serialArg
                hostArg.isNotEmpty() ->
                    if (port != null) "$hostArg:$port" else hostArg
                else -> ""
            }
            throw AdbWirelessException(
                if (wanted.isEmpty()) {
                    "Belum ada perangkat ADB dikenal. Pair dulu " +
                        "(adb_pair), lalu adb_connect."
                } else {
                    "Perangkat ADB \"$wanted\" tidak dikenal. Pair " +
                        "dulu (adb_pair), lalu adb_connect; lihat " +
                        "adb_devices untuk daftar dikenal."
                }
            )
        }
        val pool = if (mustBeConnected) {
            candidates.filter { it.connected }
        } else {
            candidates
        }
        if (pool.isEmpty()) {
            val known = candidates.joinToString(", ") { it.serial }
            throw AdbWirelessException(
                "Perangkat $known dikenal tapi belum terhubung. " +
                    "Jalankan adb_connect ke port connect HP satunya."
            )
        }
        if (pool.size > 1) {
            val list = pool.joinToString(", ") { it.serial }
            throw AdbWirelessException(
                "Ada ${pool.size} perangkat ADB yang cocok ($list). " +
                    "Sebutkan serial atau host yang dimaksud."
            )
        }
        return pool.first()
    }

    internal fun openStream(
        session: Session,
        destination: String,
        device: AdbDevice,
    ): AdbStream {
        return try {
            session.manager.openStream(destination)
        } catch (t: Throwable) {
            throw AdbWirelessException(
                "Gagal membuka stream ADB ke ${device.serial}: " +
                    safeMessage(t, null)
            )
        }
    }

    private fun sessionFor(host: String): Session {
        val context = requireContext()
        return synchronized(recordsLock) {
            sessions.getOrPut(hostKey(host)) {
                Session(DevMcpAdbConnectionManager(context))
            }
        }
    }

    private fun refreshConnectedLocked() {
        var changed = false
        synchronized(recordsLock) {
            for ((key, record) in records.toMap()) {
                val session = sessions[key]
                val connected = try {
                    session?.manager?.isConnected() == true
                } catch (_: Throwable) {
                    false
                }
                if (record.connected != connected) {
                    records[key] = record.copy(connected = connected)
                    changed = true
                }
            }
            if (changed) {
                persistLocked()
                publishLocked()
            }
        }
    }

    private fun updateRecord(
        host: String,
        transform: (AdbDevice) -> AdbDevice,
    ): AdbDevice {
        return synchronized(recordsLock) {
            val key = hostKey(host)
            val current = records[key] ?: AdbDevice(host = host)
            val updated = transform(current)
            records[key] = updated
            persistLocked()
            publishLocked()
            updated
        }
    }

    private fun markError(host: String, message: String?) {
        try {
            updateRecord(host) {
                it.copy(
                    lastSeenMs = System.currentTimeMillis(),
                    lastError = message,
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun hostKey(host: String): String = host.trim().lowercase()

    private fun publishLocked() {
        _devices.value = records.values.sortedWith(
            compareByDescending<AdbDevice> { it.connected }
                .thenByDescending { it.lastSeenMs }
                .thenBy { it.host }
        )
    }

    private fun loadRecordsLocked() {
        records.clear()
        try {
            val array = JSONArray(settings?.adbDevicesJson ?: "[]")
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val host = obj.optString("host", "").trim()
                if (host.isEmpty()) continue
                records[hostKey(host)] = AdbDevice(
                    host = host,
                    connectPort = obj.optInt("connect_port", 0),
                    pairingPort = obj.optInt("pairing_port", 0),
                    paired = obj.optBoolean("paired", false),
                    connected = false,
                    lastSeenMs = obj.optLong("last_seen_ms", 0L),
                    lastError = obj.optString("last_error", "")
                        .ifEmpty { null },
                )
            }
        } catch (_: Throwable) {
            records.clear()
        }
    }

    private fun persistLocked() {
        try {
            val array = JSONArray()
            for (record in records.values) {
                array.put(
                    JSONObject()
                        .put("host", record.host)
                        .put("connect_port", record.connectPort)
                        .put("pairing_port", record.pairingPort)
                        .put("paired", record.paired)
                        .put("last_seen_ms", record.lastSeenMs)
                        .put("last_error", record.lastError ?: "")
                )
            }
            settings?.adbDevicesJson = array.toString()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------
    // Validasi + pesan aman
    // ------------------------------------------------------------------

    internal fun validateHost(raw: String): String {
        val host = raw.trim()
        if (host.isEmpty() || host.length > 253 ||
            host.any { it.isWhitespace() } ||
            host.contains('/') || host.contains('\\')
        ) {
            throw AdbWirelessException(
                "host tidak valid: \"$raw\". Isi IP/hostname HP " +
                    "satunya tanpa skema, mis. 192.168.1.20."
            )
        }
        return host
    }

    internal fun validatePort(port: Int, label: String) {
        if (port !in 1..65535) {
            throw AdbWirelessException("$label harus 1..65535")
        }
    }

    /** Pesan exception tanpa membocorkan kode pairing. */
    private fun safeMessage(t: Throwable, secret: String?): String {
        var message = t.message?.takeIf { it.isNotBlank() }
            ?: t.javaClass.simpleName
        if (!secret.isNullOrEmpty()) {
            message = message.replace(secret, "***")
        }
        return SecretRedactor.redact(message)
    }

    private const val SHELL_ID_STDIN = 0
    private const val SHELL_ID_STDOUT = 1
    private const val SHELL_ID_STDERR = 2
    private const val SHELL_ID_EXIT = 3
    private const val SHELL_ID_CLOSE_STDIN = 4
    private const val MAX_SHELL_PACKET = 16 * 1024 * 1024
    private const val MAX_SHELL_OUTPUT = 1024 * 1024
    private const val SYNC_CHUNK = 64 * 1024
    private const val MAX_SYNC_PACKET = 16 * 1024 * 1024
    private const val MAX_TRANSFER_BYTES = 2_000_000_000L
    private const val MAX_SCREENSHOT_BYTES = 50 * 1024 * 1024

    /** Mode file sync: 0100644 oktal sebagai nilai desimal mode_t. */
    private const val SYNC_FILE_MODE = 33188
}

/**
 * AbsAdbConnectionManager DevMCP: kunci dari AdbKeyStore privat,
 * nama perangkat "DevMCP" (yang tampil di HP satunya saat pairing).
 */
internal class DevMcpAdbConnectionManager(
    context: Context,
) : AbsAdbConnectionManager() {
    private val appContext = context.applicationContext

    @Volatile
    private var keyPair: KeyPair? = null

    @Volatile
    private var cachedCertificate: Certificate? = null

    init {
        setApi(Build.VERSION.SDK_INT)
        setHostAddress("127.0.0.1")
        setTimeout(15, TimeUnit.SECONDS)
    }

    private fun getKeyPair(): KeyPair = keyPair ?: synchronized(this) {
        keyPair ?: AdbKeyStore.getOrCreate(appContext).also { keyPair = it }
    }

    private fun getCachedCertificate(): Certificate =
        cachedCertificate ?: synchronized(this) {
            cachedCertificate
                ?: AdbKeyStore.getCertificate(appContext)
                    .also { cachedCertificate = it }
        }

    override fun getPrivateKey(): PrivateKey = getKeyPair().private

    override fun getCertificate(): Certificate = getCachedCertificate()

    override fun getDeviceName(): String = "DevMCP"
}
