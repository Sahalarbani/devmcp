package com.arbdevai.devmcp.core

/**
 * Klasifikasi aksi layar + mesin keadaan indikator kendali layar
 * (v0.7.5). Murni tanpa Android supaya bisa di-unit-test di JVM:
 * waktu selalu diinjeksi pemanggil (nowMs), tidak ada Thread.sleep
 * atau jam sistem di sini.
 *
 * Aturan user 2026-12-28: indikator HANYA tampil saat agen
 * memerlukan layar HP (geser, klik, jalanin aplikasi, lihat
 * layar). Kerja latar belakang (exec, file, install, ADB ke HP
 * lain, dll) tidak memunculkan indikator sama sekali.
 */

/**
 * Label Indonesia untuk tool yang memerlukan layar HP user, atau
 * null bila tool/aksi itu kerja latar belakang (tanpa indikator).
 * [action] adalah argumen "action" tool (kosong bila tidak ada).
 */
fun screenActionLabel(name: String, action: String): String? = when (name) {
    "input" -> when (action) {
        "tap" -> "Tap"
        "swipe" -> "Geser"
        "keyevent" -> "Tombol"
        "text" -> "Ketik"
        else -> null
    }
    "ui_tap" -> "Tap"
    "app" -> if (action == "launch") "Buka aplikasi" else null
    "screencap" -> "Screenshot"
    "screenrecord" -> "Rekam layar"
    "ui_dump", "ui_find" -> "Lihat layar"
    "device" -> if (action == "lock") "Kunci layar" else null
    "wake" -> if (action == "on") "Nyalakan layar" else null
    else -> null
}

/** Keadaan indikator yang dilihat user di layar. */
enum class ScreenIndicatorState {
    /** Tidak ada sesi layar; indikator tidak tampil. */
    IDLE,

    /** Tool layar sedang jalan (atau baru saja selesai). */
    ACTIVE,

    /** Sesi masih dipegang agen, sedang jeda mikir antar perintah. */
    THINKING,

    /** Sesi selesai; tampil sebentar lalu hilang. */
    DONE,

    /** User menjeda kendali layar lewat tap pill. */
    PAUSED,
}

/**
 * Mesin keadaan + tenggang (lease) sesi layar.
 *
 * - Tiap aksi layar memperpanjang lease [LEASE_MS] dari aksi
 *   terakhir; selama lease hidup sesi dianggap masih dipegang
 *   agen (THINKING) walau layar diam.
 * - Lease habis sendiri = sesi selesai (DONE sebentar lalu IDLE),
 *   jadi indikator tidak pernah nyangkut nyala bila agen crash
 *   atau lupa menutup sesi.
 * - [sessionEnd] menutup sesi sekarang juga (agen selesai kerja
 *   layar), kecuali user sedang menjeda: jeda adalah gerbang
 *   user, agen tidak bisa mencabutnya lewat session_end.
 * - Jeda (PAUSED) tidak kedaluwarsa sendiri; jalan keluarnya tap
 *   pill lagi atau toggle di Pengaturan (clearPause).
 *
 * Tidak thread-safe dengan sendirinya: pemanggil wajib
 * menyinkronkan akses (server MCP multi-thread).
 */
class ScreenLease {

    var lastLabel: String = ""
        private set

    private var runningTools = 0

    /**
     * Rekaman layar berjalan (v0.7.6). Terpisah dari runningTools
     * karena exec_bg screenrecord selesai di handler jauh sebelum
     * rekamannya selesai: lease tidak boleh kedaluwarsa di tengah
     * rekaman, dan pill harus kembali tampil sesudahnya.
     */
    private var runningRecordings = 0
    private var activeUntilMs = 0L
    private var leaseUntilMs = 0L
    private var doneUntilMs = 0L
    private var sessionOpen = false

    var paused: Boolean = false
        private set

    /**
     * Tool layar mulai jalan: sesi dibuka/diperpanjang.
     * Return true bila ini membuka sesi baru (sebelumnya tidak
     * ada sesi terbuka) — pemanggil memakai ini untuk snapshot
     * rotasi awal sesi.
     */
    fun onToolStarted(nowMs: Long, label: String): Boolean {
        val openedNew = !sessionOpen
        sessionOpen = true
        doneUntilMs = 0L
        lastLabel = label
        runningTools++
        leaseUntilMs = nowMs + LEASE_MS
        return openedNew
    }

    fun isSessionOpen(): Boolean = sessionOpen

    /**
     * Tool layar selesai: tetap ACTIVE sebentar, lalu THINKING
     * sampai lease habis. Lease dihitung dari selesai tool supaya
     * tool lama (mis. screenrecord) tidak memakan tenggang mikir.
     */
    fun onToolFinished(nowMs: Long) {
        if (runningTools > 0) runningTools--
        if (!sessionOpen) return
        activeUntilMs = nowMs + ACTIVE_GRACE_MS
        leaseUntilMs = nowMs + LEASE_MS
    }

    /** Rekaman layar mulai (pill sembunyi, notif status bar). */
    fun onRecordingStarted(nowMs: Long) {
        runningRecordings++
        if (sessionOpen) {
            leaseUntilMs = maxOf(leaseUntilMs, nowMs + LEASE_MS)
        }
    }

    /**
     * Rekaman selesai: lease diperpanjang dari sekarang supaya
     * pill kembali tampil sebagai tanda sesi masih dipegang.
     * Bila sesi sudah ditutup session_end di tengah rekaman,
     * tidak menghidupkan sesi lagi.
     */
    fun onRecordingFinished(nowMs: Long) {
        if (runningRecordings > 0) runningRecordings--
        if (!sessionOpen || paused) return
        activeUntilMs = nowMs + ACTIVE_GRACE_MS
        leaseUntilMs = nowMs + LEASE_MS
    }

    fun isRecording(): Boolean = runningRecordings > 0

    /** Perpanjangan lease tanpa tool baru (mis. sesudah screencap). */
    fun extendLease(nowMs: Long) {
        if (!sessionOpen || paused) return
        leaseUntilMs = maxOf(leaseUntilMs, nowMs + LEASE_MS)
    }

    /**
     * Agen menutup sesi layar sekarang. Return true bila ada sesi
     * yang ditutup ke DONE; false bila tidak ada sesi atau user
     * sedang menjeda (jeda tetap berlaku).
     */
    fun sessionEnd(nowMs: Long): Boolean {
        if (!sessionOpen || paused) return false
        sessionOpen = false
        runningTools = 0
        // runningRecordings sengaja tidak direset: rekaman yang
        // masih jalan tetap harus menutup notifikasinya sendiri
        // lewat onRecordingFinished, tanpa menghidupkan sesi.
        activeUntilMs = 0L
        leaseUntilMs = 0L
        doneUntilMs = nowMs + DONE_MS
        return true
    }

    /**
     * Tap pill: jeda <-> lanjut. Return keadaan jeda sesudah tap,
     * atau null bila tap diabaikan (tidak ada sesi yang tampil).
     */
    fun togglePause(nowMs: Long): Boolean? {
        if (paused) {
            paused = false
            // Lanjut: beri tenggang mikir penuh dari sekarang.
            leaseUntilMs = nowMs + LEASE_MS
            activeUntilMs = nowMs + ACTIVE_GRACE_MS
            return false
        }
        if (!sessionOpen) return null
        // Selama rekaman pill sembunyi; jeda lewat pill memang
        // tidak tersedia (notifikasi hanya info, tanpa tombol).
        if (runningRecordings > 0) return null
        paused = true
        return true
    }

    /** Cabut jeda dari Pengaturan (toggle indikator dimatikan). */
    fun clearPauseAndSession() {
        paused = false
        sessionOpen = false
        runningTools = 0
        runningRecordings = 0
        activeUntilMs = 0L
        leaseUntilMs = 0L
        doneUntilMs = 0L
    }

    /**
     * Keadaan pada [nowMs]. Sekalian memproses kedaluwarsa:
     * lease habis saat sesi terbuka -> DONE sebentar; DONE lewat
     * -> IDLE. Dipanggil berkala oleh penggambar indikator.
     */
    fun stateAt(nowMs: Long): ScreenIndicatorState {
        if (paused) return ScreenIndicatorState.PAUSED
        if (sessionOpen && runningTools == 0 &&
            runningRecordings == 0 && nowMs >= leaseUntilMs
        ) {
            sessionOpen = false
            activeUntilMs = 0L
            leaseUntilMs = 0L
            doneUntilMs = nowMs + DONE_MS
        }
        if (nowMs < doneUntilMs) return ScreenIndicatorState.DONE
        if (!sessionOpen) return ScreenIndicatorState.IDLE
        if (runningTools > 0 || runningRecordings > 0 ||
            nowMs < activeUntilMs
        ) {
            return ScreenIndicatorState.ACTIVE
        }
        return ScreenIndicatorState.THINKING
    }

    /** Sisa tenggang mikir dalam detik (0 bila tidak relevan). */
    fun remainingSeconds(nowMs: Long): Long {
        if (!sessionOpen || paused) return 0L
        val left = leaseUntilMs - nowMs
        if (left <= 0L) return 0L
        return (left + 999L) / 1000L
    }

    companion object {
        /** Tenggang sejak aksi layar terakhir: 90 detik. */
        const val LEASE_MS = 90_000L

        /** Pill tetap terang sesudah tool selesai: 3 detik. */
        const val ACTIVE_GRACE_MS = 3_000L

        /** Tulisan selesai tampil: 2 detik. */
        const val DONE_MS = 2_000L
    }
}
