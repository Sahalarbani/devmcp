package com.arbdevai.devmcp.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.FileProvider
import com.arbdevai.devmcp.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Keadaan in-app update yang dibaca tab Pengaturan. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val latestVersion: String) : UpdateState
    data class Available(
        val version: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256: String?,
    ) : UpdateState

    data class Downloading(
        val version: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateState

    data class ReadyToInstall(val version: String, val apkFile: File) : UpdateState
    data class Error(val message: String) : UpdateState
}

/**
 * In-app update dari GitHub Releases Sahalarbani/devmcp (repo publik,
 * tanpa auth). Alur: cek rilis terbaru -> bandingkan SemVer numerik ->
 * download asset DevMCP-vX.Y.Z.apk ke folder update milik app dengan
 * progress -> verifikasi ukuran + SHA-256 (bila digest ada di API) +
 * package/versionCode APK -> install via FileProvider.
 *
 * File update lama di folder update app dibersihkan otomatis sebelum
 * download baru, dan file lain di folder itu dibersihkan sesudah
 * install terpicu (file yang sedang diinstall tidak dihapus supaya
 * installer tidak kehilangan sumbernya). Tidak pernah menyentuh
 * /sdcard/Download atau folder user lain — keluhan "file APK numpuk"
 * selesai karena update tidak lagi lewat folder Download.
 *
 * Semua error menjadi UpdateState.Error dengan pesan Indonesia; tidak
 * ada yang melempar ke pemanggil, server/tunnel tidak terganggu.
 */
object UpdateManager {

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/Sahalarbani/devmcp/releases/latest"

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var busy = false

    /** Folder update milik app: folder kerja bila izin ada, cache bila tidak. */
    fun updateDir(context: Context): File {
        val granted = Build.VERSION.SDK_INT >= 30 &&
            Environment.isExternalStorageManager()
        return if (granted) {
            File("/sdcard/DevMCP/updates")
        } else {
            File(context.cacheDir, "updates")
        }
    }

    /** True bila app sudah boleh memicu install APK (izin install). */
    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /**
     * Cek rilis terbaru. [silent] untuk cek otomatis saat Start: tidak
     * auto-download, hanya baris log bila ada pembaruan; kegagalan cek
     * tidak di-log supaya tidak mengotori log (status tetap terlihat
     * di tab Pengaturan).
     */
    fun check(silent: Boolean) {
        if (busy) return
        busy = true
        _state.value = UpdateState.Checking
        scope.launch {
            try {
                val json = httpGetJson(LATEST_RELEASE_URL)
                val tag = json.optString("tag_name").trim()
                val latest = tag.removePrefix("v")
                if (latest.isEmpty()) {
                    throw IllegalStateException("respons GitHub tanpa tag_name")
                }
                val assetName = "DevMCP-v$latest.apk"
                val assets = json.optJSONArray("assets")
                var downloadUrl = ""
                var sizeBytes = 0L
                var sha256: String? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        if (asset.optString("name") == assetName) {
                            downloadUrl = asset.optString("browser_download_url")
                            sizeBytes = asset.optLong("size", 0L)
                            // Field digest format "sha256:<hex>", tidak
                            // selalu ada di respons API.
                            val digest = asset.optString("digest")
                            if (digest.startsWith("sha256:")) {
                                sha256 = digest.removePrefix("sha256:").lowercase()
                            }
                            break
                        }
                    }
                }
                if (compareSemVer(latest, BuildConfig.VERSION_NAME) > 0) {
                    if (downloadUrl.isEmpty()) {
                        throw IllegalStateException(
                            "rilis v$latest tidak punya asset $assetName"
                        )
                    }
                    _state.value = UpdateState.Available(
                        version = latest,
                        downloadUrl = downloadUrl,
                        sizeBytes = sizeBytes,
                        sha256 = sha256,
                    )
                    if (silent) {
                        ServerState.log(
                            "pembaruan tersedia: v$latest " +
                                "(terpasang v${BuildConfig.VERSION_NAME}) — " +
                                "buka tab Pengaturan untuk download & install"
                        )
                    }
                } else {
                    _state.value = UpdateState.UpToDate(latest)
                }
            } catch (e: Exception) {
                _state.value = UpdateState.Error(
                    "gagal cek pembaruan: ${e.message ?: e.javaClass.simpleName}"
                )
            } finally {
                busy = false
            }
        }
    }

    /** Download + verifikasi APK dari state Available, lalu picu install. */
    fun downloadAndInstall(context: Context) {
        val available = _state.value as? UpdateState.Available ?: return
        if (busy) return
        busy = true
        val appContext = context.applicationContext
        scope.launch {
            try {
                val dir = updateDir(appContext)
                if (!dir.exists()) dir.mkdirs()
                // Bersihkan file update lama milik app sebelum download.
                dir.listFiles()?.forEach { it.delete() }

                val partFile = File(dir, "DevMCP-v${available.version}.apk.part")
                val apkFile = File(dir, "DevMCP-v${available.version}.apk")
                _state.value = UpdateState.Downloading(
                    available.version, 0L, available.sizeBytes,
                )
                downloadTo(available.downloadUrl, partFile) { downloaded ->
                    _state.value = UpdateState.Downloading(
                        available.version, downloaded, available.sizeBytes,
                    )
                }

                verifyDownload(appContext, partFile, available)

                if (apkFile.exists()) apkFile.delete()
                if (!partFile.renameTo(apkFile)) {
                    partFile.copyTo(apkFile, overwrite = true)
                    partFile.delete()
                }
                _state.value = UpdateState.ReadyToInstall(available.version, apkFile)
                ServerState.log(
                    "pembaruan v${available.version} selesai diunduh dan " +
                        "terverifikasi, siap diinstall"
                )
                if (canInstall(appContext)) {
                    launchInstall(appContext, apkFile)
                } else {
                    ServerState.log(
                        "PERINGATAN: izin install aplikasi belum diberikan; " +
                            "beri izin lewat tab Pengaturan lalu tekan Install"
                    )
                }
            } catch (e: Exception) {
                _state.value = UpdateState.Error(
                    "gagal download pembaruan: ${e.message ?: e.javaClass.simpleName}"
                )
                ServerState.log(
                    "gagal download pembaruan v${available.version}: ${e.message}"
                )
            } finally {
                busy = false
            }
        }
    }

    /** Picu install dari state ReadyToInstall (sesudah izin diberikan). */
    fun install(context: Context) {
        val ready = _state.value as? UpdateState.ReadyToInstall ?: return
        if (!ready.apkFile.exists()) {
            _state.value = UpdateState.Error(
                "file pembaruan v${ready.version} tidak ditemukan, " +
                    "cek pembaruan lagi"
            )
            return
        }
        launchInstall(context.applicationContext, ready.apkFile)
    }

    private fun launchInstall(context: Context, apkFile: File) {
        try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ServerState.log("installer dibuka untuk ${apkFile.name}")
            // Bersihkan file update lain milik app; file yang sedang
            // diinstall dibiarkan (dibersihkan pada download berikut).
            apkFile.parentFile?.listFiles()?.forEach { file ->
                if (file.absolutePath != apkFile.absolutePath) file.delete()
            }
        } catch (e: Exception) {
            _state.value = UpdateState.Error(
                "gagal membuka installer: ${e.message ?: e.javaClass.simpleName}"
            )
            ServerState.log("gagal membuka installer: ${e.message}")
        }
    }

    /** Verifikasi ukuran, SHA-256 (bila ada), package, dan versionCode. */
    private fun verifyDownload(
        context: Context,
        file: File,
        available: UpdateState.Available,
    ) {
        if (available.sizeBytes > 0 && file.length() != available.sizeBytes) {
            file.delete()
            throw IllegalStateException(
                "ukuran file ${file.length()} byte, seharusnya " +
                    "${available.sizeBytes} byte"
            )
        }
        if (available.sha256 != null) {
            val actual = sha256Hex(file)
            if (!actual.equals(available.sha256, ignoreCase = true)) {
                file.delete()
                throw IllegalStateException("SHA-256 tidak cocok, file rusak")
            }
        }
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(file.absolutePath, 0)
        } ?: run {
            file.delete()
            throw IllegalStateException("file bukan APK yang valid")
        }
        if (info.packageName != context.packageName) {
            file.delete()
            throw IllegalStateException(
                "package APK ${info.packageName}, bukan ${context.packageName}"
            )
        }
        val archiveVersionCode = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        if (archiveVersionCode <= BuildConfig.VERSION_CODE) {
            file.delete()
            throw IllegalStateException(
                "versionCode APK $archiveVersionCode tidak lebih besar " +
                    "dari terpasang ${BuildConfig.VERSION_CODE}"
            )
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun httpGetJson(url: String): JSONObject {
        val connection = openConnection(url, readTimeoutMs = 30_000)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("GitHub menjawab HTTP $code")
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadTo(url: String, target: File, onProgress: (Long) -> Unit) {
        val connection = openConnection(url, readTimeoutMs = 60_000)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("download menjawab HTTP $code")
            }
            var downloaded = 0L
            var lastReported = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReported >= 256 * 1024) {
                            lastReported = downloaded
                            onProgress(downloaded)
                        }
                    }
                }
            }
            onProgress(downloaded)
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, readTimeoutMs: Int): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = readTimeoutMs
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        connection.setRequestProperty(
            "User-Agent",
            "DevMCP/${BuildConfig.VERSION_NAME}",
        )
        return connection
    }

    /** Bandingkan SemVer numerik "0.3.0" vs "0.2.5" (tanpa awalan v). */
    private fun compareSemVer(a: String, b: String): Int {
        val partsA = a.split(".").map { it.toIntOrNull() ?: 0 }
        val partsB = b.split(".").map { it.toIntOrNull() ?: 0 }
        val length = maxOf(partsA.size, partsB.size)
        for (i in 0 until length) {
            val diff = (partsA.getOrElse(i) { 0 }) - (partsB.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }
}
