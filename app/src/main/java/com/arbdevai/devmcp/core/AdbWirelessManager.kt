package com.arbdevai.devmcp.core

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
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
            paired -> "sudah pair, isi port connect"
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
                updateRecord(host) {
                    it.copy(
                        pairingPort = port,
                        paired = true,
                        lastSeenMs = System.currentTimeMillis(),
                        lastError = null,
                    )
                }
            } catch (e: AdbWirelessException) {
                markError(host, e.message)
                throw e
            } catch (t: Throwable) {
                val msg = "Pairing ke $host:$port gagal: " +
                    safeMessage(t, code) +
                    ". Pastikan Wireless debugging aktif, dialog pairing " +
                    "tetap terbuka, dan kedua HP di jaringan yang sama."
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
                updateRecord(host) {
                    it.copy(
                        connectPort = port,
                        connected = true,
                        lastSeenMs = System.currentTimeMillis(),
                        lastError = null,
                    )
                }
            } catch (e: AdbWirelessException) {
                markError(host, e.message)
                throw e
            } catch (t: Throwable) {
                val msg = "Connect ke $host:$port gagal: " +
                    safeMessage(t, null) +
                    ". Pastikan sudah pair, Wireless debugging aktif, " +
                    "dan kedua HP di jaringan yang sama."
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
        val (device, session) = resolveConnected(serial, host, port)
        return session.lock.withLock {
            val stream = openStream(session, "shell,v2,raw:$command", device)
            try {
                // Tutup stdin sejak awal: perintah tidak menerima
                // input, dan yang membaca stdin langsung dapat EOF.
                writeShellPacket(stream, SHELL_ID_CLOSE_STDIN, ByteArray(0))
                val result = readShellPackets(
                    stream, device, timeoutSec, MAX_SHELL_OUTPUT
                )
                AdbShellResult(
                    serial = device.serial,
                    stdout = String(result.stdout, Charsets.UTF_8),
                    stderr = String(result.stderr, Charsets.UTF_8),
                    exitCode = result.exitCode,
                    stdoutTruncated = result.stdoutTruncated,
                    stderrTruncated = result.stderrTruncated,
                )
            } finally {
                try {
                    stream.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    internal class ShellPackets(
        val stdout: ByteArray,
        val stderr: ByteArray,
        val exitCode: Int,
        val stdoutTruncated: Boolean,
        val stderrTruncated: Boolean,
    )

    /**
     * Baca paket shell v2 sampai paket exit tiba. Berjalan di thread
     * pembaca terpisah supaya timeout bisa menutup stream (read
     * socket blocking tidak merespons interrupt — pelajaran DrxTool).
     */
    internal fun readShellPackets(
        stream: AdbStream,
        device: AdbDevice,
        timeoutSec: Int,
        maxBytesPerStream: Int,
    ): ShellPackets {
        val resultRef = AtomicReference<ShellPackets?>()
        val errorRef = AtomicReference<Throwable?>()
        val reader = Thread {
            try {
                resultRef.set(
                    parseShellPackets(stream, device, maxBytesPerStream)
                )
            } catch (t: Throwable) {
                errorRef.set(t)
            }
        }.apply {
            isDaemon = true
            name = "devmcp-adb-shell-reader"
            start()
        }
        reader.join(timeoutSec.coerceAtLeast(1) * 1000L)
        if (reader.isAlive) {
            try {
                stream.close()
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
