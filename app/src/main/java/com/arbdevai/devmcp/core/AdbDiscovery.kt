package com.arbdevai.devmcp.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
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
    private var discovering = false

    /** Nama layanan yang sedang ditampilkan di _discovered — dipakai
     *  membedakan "layanan ini hilang" dari "layanan lain masih ada". */
    private var discoveredServiceName: String? = null

    /** Multicast lock selama discovery jalan: sebagian ROM membuang
     *  paket multicast mDNS saat WiFi hemat daya, discovery jadi
     *  tidak pernah menemukan apa-apa. Gagal mengambil lock tidak
     *  menggagalkan discovery (pola DrxTool tanpa lock tetap jalan). */
    private var multicastLock: WifiManager.MulticastLock? = null

    private val resolveListener = object : NsdManager.ResolveListener {
        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            // Resolve bisa gagal sesaat (layanan baru muncul); discovery
            // tetap jalan dan layanan yang sama akan ditemukan lagi.
            AdbLog.d(logTag, "Resolve gagal (kode $errorCode), discovery lanjut")
        }

        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
            @Suppress("DEPRECATION")
            val host = serviceInfo.host?.hostAddress
            val port = serviceInfo.port
            if (host != null && port > 0) {
                val previous = _discovered.value
                _discovered.value = DiscoveredAdbService(
                    host, port, System.currentTimeMillis()
                )
                discoveredServiceName = serviceInfo.serviceName
                // Hanya catat perubahan nyata, resolve berulang
                // layanan yang sama tidak membanjiri log.
                if (previous?.host != host || previous.port != port) {
                    AdbLog.d(
                        logTag,
                        "Layanan ditemukan: $host:$port",
                    )
                }
            }
        }
    }

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) {}

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            try {
                @Suppress("DEPRECATION")
                nsdManager.resolveService(serviceInfo, resolveListener)
            } catch (_: Exception) {
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            // Hanya hapus kalau layanan yang hilang adalah yang sedang
            // ditampilkan — layanan lain yang masih ter-resolve tetap
            // berlaku.
            if (serviceInfo.serviceName == discoveredServiceName) {
                val lost = _discovered.value
                _discovered.value = null
                discoveredServiceName = null
                AdbLog.d(
                    logTag,
                    "Layanan hilang: ${lost?.host}:${lost?.port} " +
                        "(dialog tertutup/port berubah)",
                )
            }
        }

        override fun onDiscoveryStopped(type: String) {
            discovering = false
        }

        override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
            discovering = false
            AdbLog.e(logTag, "Discovery gagal dimulai (kode $errorCode)")
        }

        override fun onStopDiscoveryFailed(type: String, errorCode: Int) {
            discovering = false
        }
    }

    fun start() {
        if (discovering) return
        discovering = true
        try {
            val wifi = appContext.getSystemService(WifiManager::class.java)
            multicastLock = wifi?.createMulticastLock("devmcp-adb-discovery")
                ?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
        } catch (_: Exception) {
            multicastLock = null
        }
        try {
            nsdManager.discoverServices(
                serviceType,
                NsdManager.PROTOCOL_DNS_SD,
                discoveryListener,
            )
            AdbLog.d(logTag, "Mencari layanan $serviceType...")
        } catch (e: Exception) {
            discovering = false
            releaseMulticastLock()
            AdbLog.e(logTag, "Discovery gagal: ${e.message}")
        }
    }

    fun stop() {
        if (!discovering) return
        try {
            nsdManager.stopServiceDiscovery(discoveryListener)
        } catch (_: Exception) {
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
