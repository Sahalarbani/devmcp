package com.arbdevai.devmcp.core

import android.content.Context
import android.os.Build
import android.os.Environment
import com.arbdevai.devmcp.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Crash report lokal (v0.3.4): uncaught exception handler menyimpan
 * stack trace + waktu + versi app ke folder kerja (crashes/), supaya
 * crash bisa didiagnosis dari file tanpa logcat. Tidak mengirim ke
 * mana pun. Handler lama tetap dipanggil sesudahnya (perilaku crash
 * sistem tidak berubah).
 *
 * Folder tujuan mengikuti folder kerja: /sdcard/DevMCP/crashes bila
 * izin akses semua file diberikan, filesDir/crashes bila tidak.
 * Saat Start berikutnya service menyebut crash report baru di log
 * (lihat DevMcpService.reportNewCrashes).
 */
object CrashReporter {
    private val installed = AtomicBoolean(false)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeReport(appContext, thread, throwable)
            } catch (e: Exception) {
                // crash handler tidak boleh ikut crash
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /** Folder crash report untuk baseDir folder kerja tertentu. */
    fun crashesDir(baseDir: File): File = File(baseDir, "crashes")

    private fun writeReport(context: Context, thread: Thread, throwable: Throwable) {
        val baseDir = if (Build.VERSION.SDK_INT >= 30 &&
            Environment.isExternalStorageManager()
        ) {
            File("/sdcard/DevMCP")
        } else {
            context.filesDir
        }
        val dir = crashesDir(baseDir)
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "crash-$stamp.txt")
        val stack = StringWriter().also {
            throwable.printStackTrace(PrintWriter(it))
        }.toString()
        val text = buildString {
            append("DevMCP crash report\n")
            append("waktu: ")
            append(
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            )
            append('\n')
            append("versi app: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
            append("perangkat: ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
            append("thread: ${thread.name}\n")
            append("exception: ${throwable.javaClass.name}: ${throwable.message}\n\n")
            append(SecretRedactor.redact(stack))
        }
        file.writeText(text, Charsets.UTF_8)
    }
}
