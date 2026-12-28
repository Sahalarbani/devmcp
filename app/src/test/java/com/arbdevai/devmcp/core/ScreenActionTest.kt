package com.arbdevai.devmcp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Indikator kendali layar v0.7.5: klasifikasi layar vs latar
 * belakang (aturan user 2026-12-28: indikator hanya saat agen
 * memerlukan layar HP) + mesin lease tiga keadaan.
 */
class ScreenActionTest {

    @Test
    fun `aksi yang memerlukan layar dapat label`() {
        assertEquals("Tap", screenActionLabel("input", "tap"))
        assertEquals("Geser", screenActionLabel("input", "swipe"))
        assertEquals("Tombol", screenActionLabel("input", "keyevent"))
        assertEquals("Ketik", screenActionLabel("input", "text"))
        assertEquals("Tap", screenActionLabel("ui_tap", ""))
        assertEquals("Buka aplikasi", screenActionLabel("app", "launch"))
        assertEquals("Screenshot", screenActionLabel("screencap", ""))
        assertEquals("Rekam layar", screenActionLabel("screenrecord", ""))
        assertEquals("Lihat layar", screenActionLabel("ui_dump", ""))
        assertEquals("Lihat layar", screenActionLabel("ui_find", ""))
        assertEquals("Kunci layar", screenActionLabel("device", "lock"))
        assertEquals("Nyalakan layar", screenActionLabel("wake", "on"))
    }

    @Test
    fun `kerja latar belakang tanpa indikator`() {
        val background = listOf(
            "exec" to "", "exec_bg" to "", "job_status" to "",
            "job_kill" to "", "list_dir" to "", "tail_log" to "",
            "logcat" to "", "read_file" to "", "write_file" to "",
            "read_file_chunk" to "", "write_file_chunk" to "",
            "install_apk" to "", "clipboard" to "get",
            "clipboard" to "set", "network" to "info",
            "process" to "top", "archive" to "zip",
            "app" to "current", "app" to "list", "app" to "info",
            "app" to "icon", "device" to "torch",
            "device" to "volume", "device" to "brightness",
            "wake" to "off", "wake" to "status",
            "overlay" to "show", "overlay" to "set_message",
            "overlay" to "status", "overlay" to "session_end",
            "adb_pair" to "", "adb_connect" to "",
            "adb_disconnect" to "", "adb_devices" to "",
            "adb_shell" to "", "adb_push" to "", "adb_pull" to "",
            "adb_install" to "", "adb_screencap" to "",
            "input" to "tidak-ada", "tool-asing" to "",
        )
        for ((name, action) in background) {
            assertNull(
                "$name/$action harus latar belakang",
                screenActionLabel(name, action),
            )
        }
    }

    @Test
    fun `aktif lalu jeda mikir lalu selesai sendiri saat lease habis`() {
        val lease = ScreenLease()
        val t0 = 1_000_000L
        assertEquals(
            ScreenIndicatorState.IDLE, lease.stateAt(t0)
        )
        lease.onToolStarted(t0, "Tap")
        assertEquals(
            ScreenIndicatorState.ACTIVE, lease.stateAt(t0)
        )
        lease.onToolFinished(t0 + 500)
        // Grace aktif 3 detik sesudah tool selesai.
        assertEquals(
            ScreenIndicatorState.ACTIVE, lease.stateAt(t0 + 3_000)
        )
        // Sesudahnya jeda mikir dengan hitung mundur lease 90 dtk
        // dari tool selesai.
        assertEquals(
            ScreenIndicatorState.THINKING, lease.stateAt(t0 + 4_000)
        )
        assertEquals(87L, lease.remainingSeconds(t0 + 4_000))
        // Lease habis = selesai sebentar, lalu hilang (anti-nyangkut).
        val expiry = t0 + 500 + ScreenLease.LEASE_MS
        assertEquals(
            ScreenIndicatorState.DONE, lease.stateAt(expiry)
        )
        assertEquals(
            ScreenIndicatorState.IDLE,
            lease.stateAt(expiry + ScreenLease.DONE_MS),
        )
    }

    @Test
    fun `aksi layar baru memperpanjang lease`() {
        val lease = ScreenLease()
        val t0 = 2_000_000L
        lease.onToolStarted(t0, "Tap")
        lease.onToolFinished(t0)
        lease.onToolStarted(t0 + 80_000, "Geser")
        lease.onToolFinished(t0 + 80_000)
        assertEquals("Geser", lease.lastLabel)
        // Lease lama (t0+90 dtk) sudah lewat, sesi masih hidup.
        assertEquals(
            ScreenIndicatorState.THINKING,
            lease.stateAt(t0 + 100_000),
        )
    }

    @Test
    fun `tool lama tetap aktif selama jalan`() {
        val lease = ScreenLease()
        val t0 = 3_000_000L
        lease.onToolStarted(t0, "Rekam layar")
        // Screenrecord 120 detik: lease awal lewat tapi tool
        // masih jalan, keadaan tetap ACTIVE bukan DONE.
        assertEquals(
            ScreenIndicatorState.ACTIVE,
            lease.stateAt(t0 + 120_000),
        )
        lease.onToolFinished(t0 + 120_000)
        assertEquals(
            ScreenIndicatorState.THINKING,
            lease.stateAt(t0 + 130_000),
        )
    }

    @Test
    fun `session_end menutup sesi sekarang juga`() {
        val lease = ScreenLease()
        val t0 = 4_000_000L
        assertFalse(lease.sessionEnd(t0))
        lease.onToolStarted(t0, "Screenshot")
        lease.onToolFinished(t0 + 100)
        assertTrue(lease.sessionEnd(t0 + 200))
        assertEquals(
            ScreenIndicatorState.DONE, lease.stateAt(t0 + 200)
        )
        assertEquals(
            ScreenIndicatorState.IDLE,
            lease.stateAt(t0 + 200 + ScreenLease.DONE_MS),
        )
    }

    @Test
    fun `jeda user tidak bisa dicabut session_end dan tidak kedaluwarsa`() {
        val lease = ScreenLease()
        val t0 = 5_000_000L
        lease.onToolStarted(t0, "Tap")
        lease.onToolFinished(t0)
        assertEquals(true, lease.togglePause(t0 + 1_000))
        assertTrue(lease.paused)
        assertEquals(
            ScreenIndicatorState.PAUSED,
            lease.stateAt(t0 + 10 * 60_000),
        )
        // Agen menutup sesi tidak mencabut gerbang user.
        assertFalse(lease.sessionEnd(t0 + 2_000))
        assertTrue(lease.paused)
        // Tap pill lagi = lanjut dengan tenggang penuh.
        assertEquals(false, lease.togglePause(t0 + 3_000))
        assertFalse(lease.paused)
        assertEquals(
            ScreenIndicatorState.THINKING,
            lease.stateAt(t0 + 10_000),
        )
    }

    @Test
    fun `tap pill tanpa sesi diabaikan dan clear dari pengaturan bersih`() {
        val lease = ScreenLease()
        val t0 = 6_000_000L
        assertNull(lease.togglePause(t0))
        lease.onToolStarted(t0, "Tap")
        lease.togglePause(t0)
        lease.clearPauseAndSession()
        assertFalse(lease.paused)
        assertEquals(
            ScreenIndicatorState.IDLE, lease.stateAt(t0)
        )
    }
}
