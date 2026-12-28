package com.arbdevai.devmcp

import android.content.Context
import android.provider.Settings as AndroidSettings
import com.arbdevai.devmcp.core.RotationSnapshot
import com.arbdevai.devmcp.core.RootExec
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.rotationRestoreNeeded

/**
 * Jaring pengaman rotasi layar selama sesi kendali (v0.7.5).
 *
 * Keluhan user 2026-12-28: rotasi layar suka aktif sendiri
 * sesudah agen memakai HP. Akar penyebab belum terbukti — code
 * DevMCP tidak menyentuh accelerometer_rotation/user_rotation
 * (grep bersih); hipotesis: tap agen mengenai tile Auto-rotate
 * QS, exec agen mengubah setting, atau app yang dibuka memaksa
 * orientasi. Mitigasi ini tidak bergantung hipotesis mana yang
 * benar: snapshot rotasi di awal sesi layar, di akhir sesi
 * (session_end / lease habis / server Stop) bila berubah selama
 * sesi, kembalikan ke nilai awal + log jelas.
 *
 * User menjeda kendali (tap pill) = dia ambil alih: snapshot
 * dibuang, perubahan rotasi sesudahnya keputusannya dan tidak
 * dikembalikan paksa. Saat dia melanjutkan, snapshot diambil
 * ulang dari titik itu.
 */
object RotationGuard {

    private val lock = Any()
    private var initial: RotationSnapshot? = null

    @Volatile
    private var appContext: Context? = null

    /** Pencatat commands.log dari Tools (logNote), bila terdaftar. */
    @Volatile
    var commandLogger: ((String) -> Unit)? = null

    fun onSessionOpened(context: Context) {
        appContext = context.applicationContext
        synchronized(lock) { initial = readRotation() }
    }

    fun onUserTakeover() {
        synchronized(lock) { initial = null }
    }

    fun onSessionResumed(context: Context) {
        appContext = context.applicationContext
        synchronized(lock) { initial = readRotation() }
    }

    /**
     * Sesi layar berakhir: kembalikan rotasi bila berubah.
     * Snapshot dikonsumsi sekali; panggilan berikutnya no-op.
     * Restore jalan di thread latar (fallback root bisa blocking).
     */
    fun onSessionEnded() {
        val snapshot = synchronized(lock) {
            val value = initial
            initial = null
            value
        } ?: return
        val ctx = appContext ?: return
        Thread {
            try {
                val current = readRotation()
                if (!rotationRestoreNeeded(snapshot, current, false)) {
                    return@Thread
                }
                var restored = writeRotation(ctx, snapshot)
                if (!restored) {
                    // WRITE_SETTINGS belum tentu diizinkan app;
                    // root shell jalan terakhir.
                    val accel = if (snapshot.accelerometerRotation >= 0) {
                        "settings put system accelerometer_rotation " +
                            "${snapshot.accelerometerRotation}; "
                    } else {
                        ""
                    }
                    RootExec.run(
                        accel + "settings put system user_rotation " +
                            "${snapshot.userRotation}",
                        timeoutSec = 15,
                    )
                    restored = readRotation() == snapshot
                }
                val message = if (restored) {
                    "rotasi berubah selama sesi layar " +
                        "(${current?.describe()}), dikembalikan ke " +
                        snapshot.describe()
                } else {
                    "peringatan: rotasi berubah selama sesi layar " +
                        "(${current?.describe()}) dan gagal " +
                        "dikembalikan ke ${snapshot.describe()}"
                }
                ServerState.log(message)
                try {
                    commandLogger?.invoke(message)
                } catch (e: Exception) {
                    // Logger gagal tidak boleh menjatuhkan apa pun.
                }
            } catch (e: Exception) {
                ServerState.log(
                    "peringatan: guard rotasi gagal: ${e.message}"
                )
            }
        }.apply {
            isDaemon = true
            name = "devmcp-rotation-guard"
            start()
        }
    }

    private fun writeRotation(
        ctx: Context,
        snapshot: RotationSnapshot,
    ): Boolean = try {
        val resolver = ctx.contentResolver
        if (snapshot.accelerometerRotation >= 0) {
            AndroidSettings.System.putInt(
                resolver,
                AndroidSettings.System.ACCELEROMETER_ROTATION,
                snapshot.accelerometerRotation,
            )
        }
        AndroidSettings.System.putInt(
            resolver,
            AndroidSettings.System.USER_ROTATION,
            snapshot.userRotation,
        )
        readRotation() == snapshot
    } catch (e: Exception) {
        false
    }

    private fun readRotation(): RotationSnapshot? {
        val ctx = appContext ?: return null
        return try {
            val resolver = ctx.contentResolver
            RotationSnapshot(
                accelerometerRotation = AndroidSettings.System.getInt(
                    resolver,
                    AndroidSettings.System.ACCELEROMETER_ROTATION,
                    -1,
                ),
                userRotation = AndroidSettings.System.getInt(
                    resolver,
                    AndroidSettings.System.USER_ROTATION,
                    0,
                ),
            )
        } catch (e: Exception) {
            null
        }
    }
}
