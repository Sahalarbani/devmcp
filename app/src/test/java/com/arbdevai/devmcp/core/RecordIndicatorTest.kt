package com.arbdevai.devmcp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Indikator rekam layar v0.7.6 (keputusan user 2026-12-28):
 * pill sembunyi selama screenrecord supaya tidak ikut terekam,
 * tanda cukup notifikasi status bar yang hilang sendiri; izin
 * notifikasi ditolak = pill tetap tampil (jangan rekam diam-diam).
 */
class RecordIndicatorTest {

    @Test
    fun `izin notifikasi ada berarti mode notifikasi`() {
        assertEquals(
            RecordIndicatorMode.NOTIFICATION,
            recordIndicatorMode(notificationsEnabled = true),
        )
    }

    @Test
    fun `izin notifikasi ditolak berarti fallback pill`() {
        assertEquals(
            RecordIndicatorMode.PILL_FALLBACK,
            recordIndicatorMode(notificationsEnabled = false),
        )
    }

    @Test
    fun `timeout notifikasi durasi plus buffer`() {
        assertEquals(40_000L, recordNotificationTimeoutMs(10))
        assertEquals(210_000L, recordNotificationTimeoutMs(180))
    }

    @Test
    fun `timeout durasi tidak diketahui pakai batas screenrecord`() {
        assertEquals(210_000L, recordNotificationTimeoutMs(null))
    }

    @Test
    fun `timeout durasi di luar wajar dijepit`() {
        assertEquals(31_000L, recordNotificationTimeoutMs(0))
        assertEquals(31_000L, recordNotificationTimeoutMs(-5))
        assertEquals(210_000L, recordNotificationTimeoutMs(9999))
    }

    @Test
    fun `exec screenrecord terdeteksi beserta durasi`() {
        val action = classifyExecCommand(
            "screenrecord --time-limit 5 /sdcard/a.mp4"
        )
        assertEquals("Rekam layar", action?.label)
        assertTrue(action?.screenrecord == true)
        assertEquals(5, action?.recordDurationSec)
    }

    @Test
    fun `exec screenrecord time-limit sama-dengan dan tanpa durasi`() {
        val eq = classifyExecCommand(
            "screenrecord --time-limit=30 /sdcard/a.mp4"
        )
        assertEquals(30, eq?.recordDurationSec)
        val plain = classifyExecCommand("screenrecord /sdcard/a.mp4")
        assertTrue(plain?.screenrecord == true)
        assertNull(plain?.recordDurationSec)
    }

    @Test
    fun `screenrecord di tengah rantai exec tetap terdeteksi`() {
        val action = classifyExecCommand(
            "echo mulai && screenrecord --time-limit 7 /sdcard/a.mp4; echo selesai"
        )
        assertTrue(action?.screenrecord == true)
        assertEquals(7, action?.recordDurationSec)
    }

    @Test
    fun `menyebut screenrecord saja tidak merekam`() {
        assertNull(classifyExecCommand("echo screenrecord"))
        assertNull(
            classifyExecCommand("grep screenrecord /sdcard/log.txt")
        )
    }

    @Test
    fun `lease tidak kedaluwarsa di tengah rekaman exec_bg`() {
        val lease = ScreenLease()
        lease.onToolStarted(0L, "Rekam layar")
        lease.onRecordingStarted(0L)
        // Handler exec_bg selesai jauh sebelum rekamannya.
        lease.onToolFinished(1_000L)
        // Lewat lease 90 detik: sesi masih terbuka, bukan DONE.
        assertEquals(
            ScreenIndicatorState.ACTIVE,
            lease.stateAt(120_000L),
        )
        assertTrue(lease.isSessionOpen())
        assertTrue(lease.isRecording())
    }

    @Test
    fun `pill kembali sesudah rekaman dengan lease baru`() {
        val lease = ScreenLease()
        lease.onToolStarted(0L, "Rekam layar")
        lease.onRecordingStarted(0L)
        lease.onToolFinished(1_000L)
        lease.onRecordingFinished(120_000L)
        assertFalse(lease.isRecording())
        assertEquals(
            ScreenIndicatorState.ACTIVE,
            lease.stateAt(121_000L),
        )
        assertEquals(
            ScreenIndicatorState.THINKING,
            lease.stateAt(130_000L),
        )
        // Lease baru habis sendiri: DONE lalu IDLE seperti biasa.
        assertEquals(
            ScreenIndicatorState.DONE,
            lease.stateAt(211_000L),
        )
        assertEquals(
            ScreenIndicatorState.IDLE,
            lease.stateAt(214_000L),
        )
    }

    @Test
    fun `session_end di tengah rekaman tidak dihidupkan lagi`() {
        val lease = ScreenLease()
        lease.onToolStarted(0L, "Rekam layar")
        lease.onRecordingStarted(0L)
        lease.onToolFinished(1_000L)
        assertTrue(lease.sessionEnd(5_000L))
        assertEquals(
            ScreenIndicatorState.DONE,
            lease.stateAt(6_000L),
        )
        // Rekaman selesai belakangan: sesi tetap tertutup.
        lease.onRecordingFinished(60_000L)
        assertFalse(lease.isRecording())
        assertFalse(lease.isSessionOpen())
        assertEquals(
            ScreenIndicatorState.IDLE,
            lease.stateAt(61_000L),
        )
    }

    @Test
    fun `jeda pill tidak tersedia selama rekaman`() {
        val lease = ScreenLease()
        lease.onToolStarted(0L, "Rekam layar")
        lease.onRecordingStarted(0L)
        assertNull(lease.togglePause(1_000L))
        assertFalse(lease.paused)
        lease.onRecordingFinished(10_000L)
        assertEquals(true, lease.togglePause(11_000L))
    }

    @Test
    fun `rekaman bersamaan hitungan tidak negatif`() {
        val lease = ScreenLease()
        lease.onToolStarted(0L, "Rekam layar")
        lease.onRecordingStarted(0L)
        lease.onRecordingStarted(1_000L)
        lease.onRecordingFinished(5_000L)
        assertTrue(lease.isRecording())
        lease.onRecordingFinished(6_000L)
        assertFalse(lease.isRecording())
        // Selesai ekstra tidak mengacaukan keadaan.
        lease.onRecordingFinished(7_000L)
        assertFalse(lease.isRecording())
        assertTrue(lease.isSessionOpen())
    }
}
