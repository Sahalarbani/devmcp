package com.arbdevai.devmcp.core

/**
 * Keputusan indikator selama rekam layar (v0.7.6, keputusan user
 * 2026-12-28): pill yang ikut terekam di video bisa bikin salah
 * paham, jadi selama screenrecord pill sembunyi dan tandanya
 * cukup notifikasi ongoing di status bar yang hilang sendiri
 * sesudah rekaman selesai. Murni tanpa Android supaya bisa
 * di-unit-test; pengecekan izin notifikasi yang sebenarnya ada
 * di ScreenRecordNotification.
 */

/** Tanda yang dipakai selama rekaman berjalan. */
enum class RecordIndicatorMode {
    /** Pill sembunyi, notifikasi status bar ongoing. */
    NOTIFICATION,

    /**
     * Izin notifikasi ditolak/tidak ada: pill TETAP tampil selama
     * rekaman. Rekam diam-diam tanpa tanda apa pun tidak boleh.
     */
    PILL_FALLBACK,
}

fun recordIndicatorMode(
    notificationsEnabled: Boolean,
): RecordIndicatorMode =
    if (notificationsEnabled) {
        RecordIndicatorMode.NOTIFICATION
    } else {
        RecordIndicatorMode.PILL_FALLBACK
    }

/**
 * Batas hidup notifikasi rekaman (setTimeoutAfter) sebagai
 * pengaman anti-nyangkut: durasi rekaman + buffer. Durasi tidak
 * diketahui (exec screenrecord tanpa --time-limit) memakai batas
 * bawaan screenrecord Android 180 detik. Notifikasi normalnya
 * dibatalkan eksplisit di finally/callback selesai job; timeout
 * ini hanya jaring pengaman bila jalur itu terlewat.
 */
fun recordNotificationTimeoutMs(durationSec: Int?): Long {
    val duration = (durationSec ?: DEFAULT_RECORD_SEC)
        .coerceIn(1, MAX_RECORD_SEC)
    return (duration + TIMEOUT_BUFFER_SEC) * 1000L
}

private const val DEFAULT_RECORD_SEC = 180
private const val MAX_RECORD_SEC = 180
private const val TIMEOUT_BUFFER_SEC = 30
