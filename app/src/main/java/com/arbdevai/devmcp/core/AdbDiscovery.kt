package com.arbdevai.devmcp.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Layanan ADB wireless yang ditemukan di jaringan lokal lewat mDNS.
 *  [detectedAtMs] ditampilkan di kartu deteksi supaya user bisa
 *  memastikan deteksinya segar, bukan sisa dialog lama. */
data class DiscoveredAdbService(
    val host: String,
    val port: Int,
    val detectedAtMs: Long = 0L,
)

/**
 * Mendeteksi satu layanan ADB Wireless debugging lewat mDNS
 * (NsdManager) — adaptasi pola PairingDiscovery/ConnectDiscovery
 * DrxTool yang terbukti: user tidak perlu mengetik IP dan port,
 * aplikasi yang menemukan HP targetnya.
 *
 * Dua instance dipakai form ADB wireless (v0.6.1):
 * - `_adb-tls-pairing._tcp`: hanya diiklankan selama dialog
 *   "Pair device with pairing code" terbuka di HP target.
 * - `_adb-tls-connect._tcp`: diiklankan selama Wireless debugging
 *   menyala, jadi port connect biasanya sudah ketemu sebelum
 *   pairing dimulai — inilah yang membuat satu tombol
 *   "Pair & Sambung" bisa langsung menyambung sesudah pairing.
 *
 * Satu nilai terakhir yang disimpan per layanan. Bila ada dua HP
 * yang mengiklankan layanan yang sama, yang tampil adalah yang
 * terakhir ter-resolve; port connect hanya boleh dipakai bila
 * host-nya cocok dengan host yang di-pair (lihat
 * [resolveAdbConnectPort]) — jangan pernah memakai port dari
 * host lain.
 *
 * Discovery hanya jalan selama form ADB tampil di layar
 * (start/stop dari DisposableEffect), bukan background permanen.
 *
 * Perbaikan 2026-12-24 (vivo V2310: pairing terdeteksi + berhasil
 * 2x, connect tidak pernah terdeteksi, user terpaksa isi port
 * manual): semua peristiwa found/lost/resolve dicatat apa adanya
 * supaya "tidak pernah ditemukan" bisa dibedakan dari "ditemukan
 * tapi resolve gagal"; resolve diantre satu-satu dengan listener
 * baru per percobaan dan di-retry backoff (NsdManager tidak
 * memanggil ulang onServiceFound untuk layanan yang sama, jadi
 * resolve gagal tanpa retry = buta permanen); MulticastLock
 * dilepas di semua jalur berhenti/gagal.
 */
class AdbServiceDiscovery(
    context: Context,
    private val serviceType: String,
    /** Tag log pola DrxTool: "Pairing" atau "ConnectDisc". */
    private val logTag: String,
) {
    private val appContext = context.applicationContext
    private val nsdManager =
        appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val _discovered = MutableStateFlow<DiscoveredAdbService?>(null)
    val discovered: StateFlow<DiscoveredAdbService?> = _discovered.asStateFlow()

    /** Semua state di bawah hanya disentuh di main thread: callback
     *  NsdManager diposting ke handler ini, start/stop dari Compose
     *  juga di main thread. */
    private val handler = Handler(Looper.getMainLooper())
    private var discovering = false

    /** Naik tiap start/stop: callback sesi lama (stop asinkron,
     *  toggle cepat) diabaikan, tidak menimpa sesi baru. */
    private var generation = 0
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    /** Nama layanan yang sedang ditampilkan di _discovered — dipakai
     *  membedakan "layanan ini hilang" dari "layanan lain masih ada". */
    private var discoveredServiceName: String? = null

    /** Antrean resolve: NsdManager hanya mengizinkan satu resolve
     *  aktif, jadi layanan yang ditemukan di-resolve bergantian,
     *  bukan bersamaan dengan listener yang sama. */
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    /** Token percobaan resolve aktif: watchdog timeout dan callback
     *  telat dibedakan dari percobaan berikutnya dengan token ini. */
    private var resolveToken = 0

    /** Jumlah resolve gagal berturut-turut per nama layanan, untuk
     *  backoff retry. Direset saat resolve berhasil/layanan hilang. */
    private val resolveFailures = mutableMapOf<String, Int>()

    /** Multicast lock selama discovery jalan: sebagian ROM membuang
     *  paket multicast mDNS saat WiFi hemat daya, discovery jadi
     *  tidak pernah menemukan apa-apa. Gagal mengambil lock tidak
     *  menggagalkan discovery (pola DrxTool tanpa lock tetap jalan). */
    private var multicastLock: WifiManager.MulticastLock? = null

    private fun enqueueResolve(serviceInfo: NsdServiceInfo, gen: Int) {
        if (gen != generation || !discovering) return
        if (resolveQueue.any { it.serviceName == serviceInfo.serviceName }) {
            return
        }
        resolveQueue.addLast(serviceInfo)
        processResolveQueue(gen)
    }

    private fun processResolveQueue(gen: Int) {
        if (gen != generation || !discovering || resolving) return
        val serviceInfo = resolveQueue.removeFirstOrNull() ?: return
        resolving = true
        val token = ++resolveToken
        // Watchdog: callback resolve yang tidak pernah kembali
        // (menggantung) tidak boleh menghentikan antrean selamanya.
        handler.postDelayed({
            if (gen == generation && resolving && token == resolveToken) {
                resolving = false
                resolveToken++
                val failures =
                    (resolveFailures[serviceInfo.serviceName] ?: 0) + 1
                resolveFailures[serviceInfo.serviceName] = failures
                AdbLog.e(
                    logTag,
                    "Resolve timeout: ${serviceInfo.serviceName} " +
                        "(gagal ke-$failures)",
                )
                val delayMs = adbResolveRetryDelayMs(failures)
                if (delayMs != null && discovering) {
                    handler.postDelayed(
                        { enqueueResolve(serviceInfo, gen) },
                        delayMs,
                    )
                }
                processResolveQueue(gen)
            }
        }, 10_000L)
        // Listener BARU per percobaan: memakai ulang satu listener
        // untuk resolve bersamaan membuat resolve berikutnya gagal
        // ALREADY_ACTIVE (audit 2026-12-24).
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                handler.post {
                    if (gen != generation || token != resolveToken) {
                        return@post
                    }
                    resolving = false
                    val failures =
                        (resolveFailures[info.serviceName] ?: 0) + 1
                    resolveFailures[info.serviceName] = failures
                    val delayMs = adbResolveRetryDelayMs(failures)
                    AdbLog.d(
                        logTag,
                        "Resolve gagal: ${info.serviceName} " +
                            "(kode $errorCode, gagal ke-$failures" +
                            (if (delayMs != null) {
                                ", retry ${delayMs}ms)"
                            } else {
                                ", retry habis)"
                            }),
                    )
                    if (delayMs != null && discovering) {
                        handler.postDelayed(
                            { enqueueResolve(info, gen) },
                            delayMs,
                        )
                    }
                    processResolveQueue(gen)
                }
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                handler.post {
                    if (gen != generation || token != resolveToken) {
                        return@post
                    }
                    resolving = false
                    @Suppress("DEPRECATION")
                    val host = info.host?.hostAddress
                    val port = info.port
                    // Hasil mentah selalu dicatat, termasuk yang
                    // tidak valid — dulu host null/port 0 dibuang
                    // diam-diam sehingga tidak bisa didiagnosis.
                    AdbLog.d(
                        logTag,
                        "Resolve hasil: ${info.serviceName} " +
                            "host=$host port=$port",
                    )
                    if (host != null && port > 0) {
                        resolveFailures.remove(info.serviceName)
                        val previous = _discovered.value
                        _discovered.value = DiscoveredAdbService(
                            host, port, System.currentTimeMillis()
                        )
                        discoveredServiceName = info.serviceName
                        if (previous?.host != host ||
                            previous.port != port
                        ) {
                            AdbLog.d(
                                logTag,
                                "Layanan ditemukan: $host:$port",
                            )
                        }
                    } else {
                        // Host/port tidak valid diperlakukan seperti
                        // resolve gagal: retry terbatas, bukan dibuang.
                        val failures =
                            (resolveFailures[info.serviceName] ?: 0) + 1
                        resolveFailures[info.serviceName] = failures
                        val delayMs = adbResolveRetryDelayMs(failures)
                        if (delayMs != null && discovering) {
                            handler.postDelayed(
                                { enqueueResolve(info, gen) },
                                delayMs,
                            )
                        }
                    }
                    processResolveQueue(gen)
                }
            }
        }
        try {
            @Suppress("DEPRECATION")
            nsdManager.resolveService(serviceInfo, listener)
        } catch (e: Exception) {
            resolving = false
            AdbLog.e(
                logTag,
                "Resolve ${serviceInfo.serviceName} melempar: " +
                    "${e.message}",
            )
            processResolveQueue(gen)
        }
    }

    private fun newDiscoveryListener(
        gen: Int,
    ): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {
                handler.post {
                    if (gen == generation) {
                        AdbLog.d(logTag, "Discovery mulai: $type")
                    }
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                handler.post {
                    if (gen != generation) return@post
                    // Dicatat SELALU: tanpa ini "layanan tidak pernah
                    // ditemukan" dan "ditemukan tapi resolve gagal"
                    // tidak bisa dibedakan di log (kejadian vivo
                    // 2026-12-24: ConnectDisc kosong total).
                    AdbLog.d(
                        logTag,
                        "Layanan terdeteksi: " +
                            "${serviceInfo.serviceName} " +
                            "(${serviceInfo.serviceType}), resolve...",
                    )
                    enqueueResolve(serviceInfo, gen)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                handler.post {
                    if (gen != generation) return@post
                    AdbLog.d(
                        logTag,
                        "Layanan hilang terdeteksi: " +
                            serviceInfo.serviceName,
                    )
                    resolveQueue.removeAll {
                        it.serviceName == serviceInfo.serviceName
                    }
                    resolveFailures.remove(serviceInfo.serviceName)
                    // Hanya hapus kalau layanan yang hilang adalah
                    // yang sedang ditampilkan — layanan lain yang
                    // masih ter-resolve tetap berlaku.
                    if (serviceInfo.serviceName ==
                        discoveredServiceName
                    ) {
                        val lost = _discovered.value
                        _discovered.value = null
                        discoveredServiceName = null
                        AdbLog.d(
                            logTag,
                            "Layanan hilang: ${lost?.host}:" +
                                "${lost?.port} (dialog tertutup/" +
                                "port berubah)",
                        )
                    }
                }
            }

            override fun onDiscoveryStopped(type: String) {
                handler.post {
                    if (gen != generation) return@post
                    discovering = false
                    discoveryListener = null
                    releaseMulticastLock()
                    AdbLog.d(logTag, "Discovery berhenti: $type")
                }
            }

            override fun onStartDiscoveryFailed(
                type: String,
                errorCode: Int,
            ) {
                handler.post {
                    if (gen != generation) return@post
                    discovering = false
                    discoveryListener = null
                    // Dulu lock tidak dilepas di jalur ini dan stop()
                    // sesudahnya return dini: lock bocor permanen.
                    releaseMulticastLock()
                    AdbLog.e(
                        logTag,
                        "Discovery gagal dimulai (kode $errorCode)",
                    )
                }
            }

            override fun onStopDiscoveryFailed(
                type: String,
                errorCode: Int,
            ) {
                handler.post {
                    if (gen != generation) return@post
                    discovering = false
                    discoveryListener = null
                    releaseMulticastLock()
                    AdbLog.e(
                        logTag,
                        "Discovery gagal dihentikan (kode $errorCode)",
                    )
                }
            }
        }

    fun start() {
        if (discovering) return
        discovering = true
        generation++
        val gen = generation
        resolveQueue.clear()
        resolving = false
        try {
            if (multicastLock == null) {
                val wifi =
                    appContext.getSystemService(WifiManager::class.java)
                multicastLock =
                    wifi?.createMulticastLock("devmcp-adb-discovery")
                        ?.apply {
                            setReferenceCounted(false)
                            acquire()
                        }
            }
        } catch (_: Exception) {
            multicastLock = null
        }
        try {
            val listener = newDiscoveryListener(gen)
            discoveryListener = listener
            nsdManager.discoverServices(
                serviceType,
                NsdManager.PROTOCOL_DNS_SD,
                listener,
            )
            AdbLog.d(logTag, "Mencari layanan $serviceType...")
        } catch (e: Exception) {
            discovering = false
            discoveryListener = null
            releaseMulticastLock()
            AdbLog.e(logTag, "Discovery gagal: ${e.message}")
        }
    }

    fun stop() {
        // Selalu bersihkan, walau discovering sudah false karena
        // callback gagal/berhenti: dulu return dini di sini yang
        // membuat MulticastLock bocor.
        generation++
        handler.removeCallbacksAndMessages(null)
        resolveQueue.clear()
        resolving = false
        val listener = discoveryListener
        discoveryListener = null
        if (discovering && listener != null) {
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
        discovering = false
        releaseMulticastLock()
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    /**
     * Tunggu sampai layanan untuk host ini ditemukan (atau timeout) —
     * dipakai sesudah pairing berhasil bila port connect belum
     * ketemu: layanan connect biasanya muncul tidak lama sesudah
     * Wireless debugging menyala, jadi tunggu sebentar sebelum
     * menyuruh user mengisi port manual.
     */
    suspend fun awaitFor(host: String, timeoutMillis: Long): DiscoveredAdbService? {
        return try {
            withTimeoutOrNull(timeoutMillis) {
                discovered.first { it != null && sameAdbHost(it.host, host) }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** True bila discovery sedang jalan (saklar user menyala).
     *  Restart sesudah pairing hanya boleh bila ini true — saklar
     *  mati berarti user memang tidak mau discovery jalan. */
    val isDiscovering: Boolean
        get() = discovering

    /**
     * Restart discovery sekali: stop lalu start dengan listener
     * baru, hasil deteksi lama dibuang. Dipakai sesudah pairing
     * berhasil bila port connect belum ketemu — pengumuman mDNS
     * connect bisa terlewat sebelum discovery mulai dan
     * NsdManager tidak memutarnya ulang, jadi menunggu StateFlow
     * saja (awaitFor lama, 8 detik) tidak mengubah apa-apa
     * (kejadian vivo 2026-12-24). Query baru memaksa layanan
     * yang masih mengiklankan diri ditemukan lagi.
     *
     * Hanya bila discovery sedang jalan; mengembalikan false bila
     * saklar user mati (tidak menyalakan discovery diam-diam).
     * Harus dipanggil dari main thread, sama seperti start/stop.
     */
    fun restart(): Boolean {
        if (!discovering) return false
        AdbLog.i(logTag, "Discovery di-restart untuk query ulang")
        stop()
        _discovered.value = null
        discoveredServiceName = null
        resolveFailures.clear()
        start()
        return discovering
    }

    /**
     * Sesudah pairing: bila layanan untuk [host] belum ketemu dan
     * discovery jalan, restart sekali lalu tunggu sampai
     * [timeoutMillis]. Bila sudah ketemu, langsung kembalikan
     * tanpa restart. Bila discovery mati (saklar user), hanya
     * menunggu nilai yang sudah ada — tidak menyalakan sendiri.
     */
    suspend fun restartAndAwaitFor(
        host: String,
        timeoutMillis: Long,
    ): DiscoveredAdbService? {
        val current = _discovered.value
        if (current != null && sameAdbHost(current.host, host)) {
            return current
        }
        if (shouldRestartAdbDiscovery(current, host, discovering)) {
            restart()
        }
        return awaitFor(host, timeoutMillis)
    }
}

/**
 * Keputusan restart discovery sesudah pairing: restart hanya bila
 * discovery sedang jalan (saklar user menyala) dan layanan yang
 * terdeteksi sekarang bukan untuk host yang baru di-pair.
 */
fun shouldRestartAdbDiscovery(
    discovered: DiscoveredAdbService?,
    host: String,
    discovering: Boolean,
): Boolean {
    if (!discovering || host.isBlank()) return false
    return discovered == null || !sameAdbHost(discovered.host, host)
}

/**
 * Jeda retry resolve sesudah kegagalan ke-[failures] (1-based):
 * 1 dtk, 2 dtk, 4 dtk, 8 dtk, lalu berhenti (null) supaya layanan
 * yang memang mati tidak di-resolve selamanya. Retry wajib ada
 * karena NsdManager tidak memanggil ulang onServiceFound untuk
 * layanan yang sama selama discovery berjalan.
 */
fun adbResolveRetryDelayMs(failures: Int): Long? = when (failures) {
    1 -> 1_000L
    2 -> 2_000L
    3 -> 4_000L
    4 -> 8_000L
    else -> null
}

/** Dua host dianggap sama kalau alamatnya sama setelah dibersihkan
 *  (spasi + huruf besar/kecil); "localhost" sama dengan 127.0.0.1. */
fun sameAdbHost(a: String, b: String): Boolean {
    fun norm(h: String): String {
        val t = h.trim().lowercase()
        return if (t == "localhost") "127.0.0.1" else t
    }
    val na = norm(a)
    val nb = norm(b)
    return na.isNotEmpty() && na == nb
}

/**
 * Port connect untuk host yang baru/sudah di-pair, berlapis:
 * (1) layanan connect yang ditemukan di jaringan untuk host itu,
 * (2) port connect yang diisi user di form manual,
 * (3) port connect tersimpan dari koneksi sebelumnya ke host itu,
 * (4) null — belum ketemu, user isi manual lalu coba sambung lagi.
 * Port dari host LAIN tidak pernah dipakai: kalau ada dua HP yang
 * mengiklankan layanan connect, yang salah bisa menyambung ke HP
 * yang keliru.
 */
fun resolveAdbConnectPort(
    host: String,
    discovered: DiscoveredAdbService?,
    manualPort: Int?,
    savedPort: Int?,
): Int? {
    val h = host.trim()
    if (h.isEmpty()) return null
    if (discovered != null && sameAdbHost(discovered.host, h) &&
        discovered.port > 0
    ) {
        return discovered.port
    }
    if (manualPort != null && manualPort > 0) return manualPort
    if (savedPort != null && savedPort > 0) return savedPort
    return null
}

/** Target pairing yang akan dipakai tombol "Pair & Sambung". */
data class AdbPairingTarget(
    val host: String,
    val port: Int,
    val fromDiscovery: Boolean,
)

/**
 * Pilih target pairing: hasil discovery segar SELALU menang atas
 * field manual lama. Port pairing bersifat ephemeral — ganti tiap
 * dialog "Pair device with pairing code" dibuka ulang — jadi
 * ketikan lama tidak boleh mengalahkan deteksi terbaru.
 *
 * Kejadian nyata 2026-12-17 (log DrxTool, HP tamu 192.168.1.5):
 * discovery menemukan port pairing 35971 lalu 35403 lalu 42847,
 * tetapi tombol Pair tetap memakai 36235 dari field lama dan
 * ECONNREFUSED tiga kali. Di DevMCP pairing manual justru sukses
 * karena user mengetik port segar dari dialog saat itu. Aturan
 * "prefill tidak menimpa ketikan user" adalah akar bug-nya untuk
 * port ephemeral; manual hanya dipakai bila discovery belum
 * menemukan apa-apa.
 */
fun chooseAdbPairingTarget(
    discovered: DiscoveredAdbService?,
    manualHost: String,
    manualPort: Int?,
): AdbPairingTarget? {
    if (discovered != null && discovered.port > 0) {
        return AdbPairingTarget(discovered.host, discovered.port, true)
    }
    val host = manualHost.trim()
    if (host.isNotEmpty() && manualPort != null && manualPort > 0) {
        return AdbPairingTarget(host, manualPort, false)
    }
    return null
}

/** True bila port manual yang akan dipakai sama dengan port deteksi
 *  yang layanannya sudah hilang (dialog ditutup/port ganti) —
 *  port basi itu tidak boleh dicoba lagi sampai ada deteksi segar
 *  atau user mengganti field-nya dengan port dari dialog baru. */
fun isStaleAdbPairingPort(port: Int?, stalePort: Int?): Boolean =
    port != null && stalePort != null && port == stalePort

/** True bila pesan error jaringan berarti koneksi ditolak target
 *  (ECONNREFUSED) — diterjemahkan ke bahasa manusia + langkah
 *  berikutnya di AdbWirelessManager, bukan ditampilkan mentah. */
fun isAdbConnectionRefused(message: String): Boolean {
    val lower = message.lowercase()
    return "econnrefused" in lower || "connection refused" in lower
}
