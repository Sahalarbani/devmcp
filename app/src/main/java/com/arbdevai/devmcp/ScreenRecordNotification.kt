package com.arbdevai.devmcp

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.arbdevai.devmcp.core.recordNotificationTimeoutMs

/**
 * Notifikasi status bar selama rekam layar (v0.7.6, keputusan
 * user 2026-12-28): pill indikator sembunyi selama screenrecord
 * supaya tidak ikut terekam di video dan bikin salah paham;
 * tandanya cukup notifikasi ongoing ini, yang dibatalkan sendiri
 * saat rekaman selesai/gagal dan punya setTimeoutAfter sebagai
 * pengaman anti-nyangkut.
 *
 * Satu id tetap: rekaman bersamaan/berurutan memperbarui
 * notifikasi yang sama, tidak menumpuk. Semua kegagalan ditangkap
 * — notifikasi tidak boleh menggagalkan tool rekaman; pemanggil
 * (ScreenIndicator) memutuskan fallback pill dari
 * [notificationsEnabled].
 */
object ScreenRecordNotification {

    private const val CHANNEL_ID = "devmcp_screenrecord"
    private const val NOTIFICATION_ID = 1003

    /**
     * Notifikasi benar-benar akan tampil? Izin runtime
     * POST_NOTIFICATIONS (API 33+, diminta MainActivity), toggle
     * notifikasi app, dan channel yang tidak dimatikan user.
     * Channel dibuat di sini supaya pengecekannya jujur.
     */
    fun notificationsEnabled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val manager = manager(context) ?: return false
            if (!manager.areNotificationsEnabled()) return false
            ensureChannel(manager)
            val channel = manager.getNotificationChannel(CHANNEL_ID)
            channel == null ||
                channel.importance != NotificationManager.IMPORTANCE_NONE
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Tampilkan/perbarui notifikasi rekaman. [startedAtMs] untuk
     * chronometer durasi berjalan; [durationSec] menentukan
     * setTimeoutAfter anti-nyangkut (null = batas bawaan
     * screenrecord). Return false bila gagal tampil.
     */
    fun show(
        context: Context,
        startedAtMs: Long,
        durationSec: Int?,
    ): Boolean {
        return try {
            val manager = manager(context) ?: return false
            ensureChannel(manager)
            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE,
            )
            val notification =
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("Pablo lagi rekam layar")
                    .setContentText(
                        "Layar HP direkam DevMCP; notifikasi ini " +
                            "hilang sendiri sesudah rekaman selesai"
                    )
                    .setContentIntent(openIntent)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setSilent(true)
                    .setShowWhen(true)
                    .setWhen(startedAtMs)
                    .setUsesChronometer(true)
                    .setTimeoutAfter(
                        recordNotificationTimeoutMs(durationSec)
                    )
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .build()
            manager.notify(NOTIFICATION_ID, notification)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Hilangkan notifikasi rekaman (selesai/gagal/server Stop). */
    fun cancel(context: Context) {
        try {
            manager(context)?.cancel(NOTIFICATION_ID)
        } catch (e: Exception) {
            // Notifikasi sudah hilang / manager tidak tersedia.
        }
    }

    private fun manager(context: Context): NotificationManager? =
        context.getSystemService(NotificationManager::class.java)

    private fun ensureChannel(manager: NotificationManager) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Rekam layar DevMCP",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description =
                "Tanda layar HP sedang direkam lewat DevMCP"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }
}
