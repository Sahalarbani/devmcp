package com.arbdevai.devmcp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deteksi perintah layar di exec mentah (v0.7.5): trigger
 * indikator tidak boleh bocor di jalur exec, dan perintah baca
 * yang hanya menyebut kata layar tidak boleh menyalakannya.
 */
class ExecScreenActionTest {

    @Test
    fun `input tap swipe keyevent text terdeteksi dengan koordinat`() {
        val tap = classifyExecCommand("input tap 540 1200")
        assertEquals("Tap", tap?.label)
        assertEquals(540, tap?.rippleX)
        assertEquals(1200, tap?.rippleY)

        val swipe = classifyExecCommand(
            "/system/bin/input swipe 100 800 100 300 250"
        )
        assertEquals("Geser", swipe?.label)
        assertEquals(100, swipe?.rippleX)
        assertEquals(800, swipe?.rippleY)
        assertEquals(300, swipe?.rippleY2)
        assertEquals(250, swipe?.swipeDurationMs)

        assertEquals(
            "Tombol",
            classifyExecCommand("input keyevent 4")?.label,
        )
        assertEquals(
            "Ketik",
            classifyExecCommand("input text halo")?.label,
        )
        assertEquals(
            "Tap",
            classifyExecCommand("cmd input tap 10 20")?.label,
        )
    }

    @Test
    fun `buka aplikasi screenshot rekam dan lihat layar terdeteksi`() {
        assertEquals(
            "Buka aplikasi",
            classifyExecCommand(
                "am start -n com.whatsapp/.Main"
            )?.label,
        )
        assertEquals(
            "Buka aplikasi",
            classifyExecCommand(
                "monkey -p com.whatsapp -c " +
                    "android.intent.category.LAUNCHER 1"
            )?.label,
        )
        val shot = classifyExecCommand(
            "screencap -p /data/local/tmp/a.png"
        )
        assertEquals("Screenshot", shot?.label)
        assertTrue(shot?.screencap == true)
        assertEquals(
            "Rekam layar",
            classifyExecCommand(
                "screenrecord --time-limit 5 /sdcard/a.mp4"
            )?.label,
        )
        assertEquals(
            "Lihat layar",
            classifyExecCommand(
                "uiautomator dump /data/local/tmp/ui.xml"
            )?.label,
        )
    }

    @Test
    fun `perintah layar di tengah rantai dan dalam sh -c terdeteksi`() {
        assertEquals(
            "Tap",
            classifyExecCommand(
                "cd /sdcard && input tap 1 2; echo selesai"
            )?.label,
        )
        assertEquals(
            "Geser",
            classifyExecCommand(
                "sh -c 'input swipe 1 2 3 4 100'"
            )?.label,
        )
        assertEquals(
            "Tap",
            classifyExecCommand("FOO=bar input tap 7 8")?.label,
        )
        // Flag screencap dari segmen mana pun ikut terbawa.
        val mixed = classifyExecCommand(
            "input tap 1 2 && screencap -p /tmp/a.png"
        )
        assertEquals("Tap", mixed?.label)
        assertTrue(mixed?.screencap == true)
    }

    @Test
    fun `menyebut kata layar saja tidak menyalakan indikator`() {
        val negatives = listOf(
            "echo input tap 540 1200",
            "echo 'a; input tap 1 2'",
            "grep -r 'input tap' /sdcard/DevMCP",
            "cat /sdcard/catatan-screencap.txt",
            "ls /sdcard/screencaps",
            "dumpsys activity activities",
            "settings get system accelerometer_rotation",
            "wm user-rotation",
            "am broadcast -a android.intent.action.BOOT_COMPLETED",
            "pm list packages",
            "getprop ro.product.model",
            "monkey --help",
        )
        for (command in negatives) {
            assertNull(
                "harus latar belakang: $command",
                classifyExecCommand(command),
            )
        }
    }

    @Test
    fun `ubah rotasi terdeteksi untuk dicatat dan dikembalikan`() {
        val accel = classifyExecCommand(
            "settings put system accelerometer_rotation 1"
        )
        assertEquals("Ubah rotasi", accel?.label)
        assertTrue(accel?.rotationChange == true)
        val user = classifyExecCommand(
            "settings put system user_rotation 1"
        )
        assertTrue(user?.rotationChange == true)
        val wm = classifyExecCommand("wm user-rotation lock 0")
        assertTrue(wm?.rotationChange == true)
        // Setting lain bukan urusan guard rotasi.
        assertNull(
            classifyExecCommand(
                "settings put system screen_brightness 120"
            )
        )
    }

    @Test
    fun `keputusan restore rotasi`() {
        val initial = RotationSnapshot(0, 0)
        // Berubah selama sesi -> kembalikan.
        assertTrue(
            rotationRestoreNeeded(
                initial, RotationSnapshot(1, 0), userPaused = false
            )
        )
        // Tidak berubah -> tidak usah.
        assertFalse(
            rotationRestoreNeeded(
                initial, RotationSnapshot(0, 0), userPaused = false
            )
        )
        // User ambil alih (jeda pill) -> jangan paksa.
        assertFalse(
            rotationRestoreNeeded(
                initial, RotationSnapshot(1, 1), userPaused = true
            )
        )
        // Snapshot/gagal baca -> tidak menebak.
        assertFalse(
            rotationRestoreNeeded(null, RotationSnapshot(1, 0), false)
        )
        assertFalse(rotationRestoreNeeded(initial, null, false))
    }

    @Test
    fun `panel auto-minimize sesudah 10 menit kecuali mengetik`() {
        val t0 = 1_000_000L
        assertFalse(
            shouldAutoMinimizePanel(
                t0 + 9 * 60_000, t0, minimized = false,
                userTyping = false,
            )
        )
        assertTrue(
            shouldAutoMinimizePanel(
                t0 + 10 * 60_000, t0, minimized = false,
                userTyping = false,
            )
        )
        // Sedang mengetik balasan: jangan diganggu.
        assertFalse(
            shouldAutoMinimizePanel(
                t0 + 30 * 60_000, t0, minimized = false,
                userTyping = true,
            )
        )
        // Sudah gelembung: tidak ada yang perlu dilakukan.
        assertFalse(
            shouldAutoMinimizePanel(
                t0 + 30 * 60_000, t0, minimized = true,
                userTyping = false,
            )
        )
    }
}
