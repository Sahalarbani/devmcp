package com.arbdevai.devmcp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Logika murni alur ADB wireless: pemilihan port anti-basi.
 * Skenario utama dari kejadian nyata 2026-12-17 (HP tamu
 * 192.168.1.5): discovery menemukan port pairing 35971, lalu
 * 35403, lalu 42847 tiap dialog dibuka ulang, tetapi tombol Pair
 * tetap memakai 36235 dari field lama dan ECONNREFUSED tiga kali.
 */
class AdbDiscoveryTest {

    @Test
    fun `deteksi segar menang atas port manual basi`() {
        val target = chooseAdbPairingTarget(
            discovered = DiscoveredAdbService("192.168.1.5", 42847),
            manualHost = "192.168.1.5",
            manualPort = 36235,
        )
        assertEquals("192.168.1.5", target?.host)
        assertEquals(42847, target?.port)
        assertTrue(target?.fromDiscovery == true)
    }

    @Test
    fun `manual hanya dipakai bila discovery belum menemukan`() {
        val target = chooseAdbPairingTarget(
            discovered = null,
            manualHost = "192.168.1.5",
            manualPort = 41231,
        )
        assertEquals(41231, target?.port)
        assertFalse(target?.fromDiscovery == true)
    }

    @Test
    fun `tanpa deteksi dan manual kosong tidak ada target`() {
        assertNull(chooseAdbPairingTarget(null, "", null))
        assertNull(chooseAdbPairingTarget(null, "192.168.1.5", null))
        assertNull(chooseAdbPairingTarget(null, "", 41231))
    }

    @Test
    fun `port deteksi yang hilang ditandai basi`() {
        assertTrue(isStaleAdbPairingPort(36235, 36235))
        assertFalse(isStaleAdbPairingPort(42847, 36235))
        assertFalse(isStaleAdbPairingPort(36235, null))
        assertFalse(isStaleAdbPairingPort(null, 36235))
    }

    @Test
    fun `port connect discovery host lain tidak pernah dipakai`() {
        val port = resolveAdbConnectPort(
            host = "192.168.1.5",
            discovered = DiscoveredAdbService("192.168.1.9", 35263),
            manualPort = null,
            savedPort = null,
        )
        assertNull(port)
    }

    @Test
    fun `port connect berlapis discovery lalu manual lalu tersimpan`() {
        val discovered = DiscoveredAdbService("192.168.1.5", 35263)
        assertEquals(
            35263,
            resolveAdbConnectPort("192.168.1.5", discovered, 11111, 22222),
        )
        assertEquals(
            11111,
            resolveAdbConnectPort("192.168.1.5", null, 11111, 22222),
        )
        assertEquals(
            22222,
            resolveAdbConnectPort("192.168.1.5", null, null, 22222),
        )
        assertNull(resolveAdbConnectPort("192.168.1.5", null, null, null))
    }

    @Test
    fun `econnrefused dikenali untuk diterjemahkan`() {
        assertTrue(
            isAdbConnectionRefused(
                "failed to connect to /192.168.1.5 (port 36235): " +
                    "connect failed: ECONNREFUSED (Connection refused)"
            )
        )
        assertTrue(isAdbConnectionRefused("Connection refused"))
        assertFalse(isAdbConnectionRefused("pairing code salah"))
    }

    @Test
    fun `same host membersihkan spasi dan localhost`() {
        assertTrue(sameAdbHost(" 192.168.1.5 ", "192.168.1.5"))
        assertTrue(sameAdbHost("localhost", "127.0.0.1"))
        assertFalse(sameAdbHost("192.168.1.5", "192.168.1.9"))
        assertFalse(sameAdbHost("", "192.168.1.5"))
    }

    @Test
    fun `retry resolve backoff lalu berhenti`() {
        // Kejadian vivo 2026-12-24: resolve gagal tidak pernah
        // dicoba lagi karena NsdManager tidak memanggil ulang
        // onServiceFound untuk layanan yang sama.
        assertEquals(1_000L, adbResolveRetryDelayMs(1))
        assertEquals(2_000L, adbResolveRetryDelayMs(2))
        assertEquals(4_000L, adbResolveRetryDelayMs(3))
        assertEquals(8_000L, adbResolveRetryDelayMs(4))
        assertNull(adbResolveRetryDelayMs(5))
        assertNull(adbResolveRetryDelayMs(0))
        assertNull(adbResolveRetryDelayMs(-1))
    }

    @Test
    fun `restart discovery sesudah pairing hanya bila perlu`() {
        // Kejadian vivo 2026-12-24: sesudah pairing port connect
        // belum ketemu, menunggu StateFlow 8 detik tidak cukup —
        // discovery harus di-restart sekali untuk query ulang.
        assertTrue(
            shouldRestartAdbDiscovery(null, "192.168.1.3", true)
        )
        assertTrue(
            shouldRestartAdbDiscovery(
                DiscoveredAdbService("192.168.1.9", 35263),
                "192.168.1.3",
                true,
            )
        )
        // Sudah ketemu untuk host yang sama: tidak restart.
        assertFalse(
            shouldRestartAdbDiscovery(
                DiscoveredAdbService("192.168.1.3", 33661),
                "192.168.1.3",
                true,
            )
        )
        // Saklar discovery user mati: jangan nyalakan diam-diam.
        assertFalse(
            shouldRestartAdbDiscovery(null, "192.168.1.3", false)
        )
        assertFalse(shouldRestartAdbDiscovery(null, "", true))
    }
}
