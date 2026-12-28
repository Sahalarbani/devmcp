package com.arbdevai.devmcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.arbdevai.devmcp.core.AdbLog
import com.arbdevai.devmcp.core.CommandLog
import com.arbdevai.devmcp.core.CrashReporter
import com.arbdevai.devmcp.core.JobManager
import com.arbdevai.devmcp.core.McpHttpServer
import com.arbdevai.devmcp.core.RootExec
import com.arbdevai.devmcp.core.RootShell
import com.arbdevai.devmcp.core.SecretRedactor
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.Settings
import com.arbdevai.devmcp.core.StatsStore
import com.arbdevai.devmcp.core.Tools
import com.arbdevai.devmcp.core.TunnelManager
import com.arbdevai.devmcp.core.TunnelState
import com.arbdevai.devmcp.core.UpdateManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service yang memegang server MCP + tunnel cloudflared.
 * Start: cek token, cek root (prompt Magisk), nyalakan HTTP server di
 * 127.0.0.1:24711 (default, bisa diganti di Pengaturan), lalu tunnel bila token tunnel terisi.
 * Stop: matikan tunnel, server, shell root, dan semua background job.
 */
class DevMcpService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var settings: Settings
    private var httpServer: McpHttpServer? = null
    private var tunnelManager: TunnelManager? = null
    private var rootShell: RootShell? = null
    private var jobManager: JobManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var screenOn = true
    private var autoStopRunnable: Runnable? = null
    @Volatile
    private var starting = false
    @Volatile
    private var batteryWarned = false

    /**
     * Receiver baterai (v0.3.4): status tab Server + peringatan
     * sekali saat melewati ambang <=20% tidak dicas (tidak spam;
     * reset saat dicas / naik di atas ambang).
     */
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return
            val percent = level * 100 / scale
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            ServerState.update {
                it.copy(batteryLevel = percent, batteryCharging = charging)
            }
            if (percent <= 20 && !charging && !batteryWarned) {
                batteryWarned = true
                ServerState.log(
                    "peringatan: baterai rendah $percent% dan tidak dicas; " +
                        "server bisa mati bila HP kehabisan baterai"
                )
            } else if (percent > 20 || charging) {
                batteryWarned = false
            }
        }
    }

    /**
     * Receiver layar (v0.5.2, wake lock pintar): wake lock hanya
     * ditahan saat layar mati dan server jalan; layar menyala CPU
     * memang bangun sendiri, menahan wake lock hanya boros baterai.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    updateWakeLock()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    updateWakeLock()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
        settings = Settings(this)
        instance = this
        createNotificationChannel()
        registerReceiver(
            batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        screenOn = pm.isInteractive
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                // Stop manual user: was_running dimatikan, service
                // tidak boleh bangkit sendiri sesudah ini.
                settings.wasRunning = false
                stopEverything("dihentikan user")
                stopSelf()
                START_NOT_STICKY
            }
            ACTION_START -> {
                startEverything()
                START_STICKY
            }
            else -> {
                // Intent null/kosong = service dihidupkan lagi oleh
                // sistem (START_STICKY) sesudah proses dibunuh.
                // Auto-restart hanya bila server memang sedang jalan
                // menurut niat user (was_running).
                if (settings.wasRunning) {
                    ServerState.log(
                        "service hidup lagi sesudah dibunuh sistem; " +
                            "server + tunnel dinyalakan kembali sendiri"
                    )
                    startEverything()
                    START_STICKY
                } else {
                    stopSelf()
                    START_NOT_STICKY
                }
            }
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try {
            unregisterReceiver(batteryReceiver)
        } catch (e: Exception) {
            // sudah ter-unregister
        }
        try {
            unregisterReceiver(screenReceiver)
        } catch (e: Exception) {
            // sudah ter-unregister
        }
        stopEverything("service berhenti")
        scope.cancel()
        super.onDestroy()
    }

    private fun startEverything() {
        if (ServerState.status.value.running || starting) return
        starting = true
        startForegroundWithNotification("Menyiapkan server...")
        scope.launch {
            try {
                val mcpToken = settings.mcpToken
                // Daftarkan secret untuk redaksi log sebelum log apa pun
                // ditulis: token tidak boleh muncul di log app maupun
                // commands.log (lihat SecretRedactor).
                SecretRedactor.register(mcpToken, settings.tunnelToken)
                if (mcpToken.isEmpty()) {
                    failStart("Token MCP belum diisi. Isi token MCP di setting dulu, lalu Start lagi.")
                    return@launch
                }
                ServerState.log("cek akses root...")
                val rootOk = RootExec.checkRoot()
                ServerState.update { it.copy(rootOk = rootOk) }
                if (!rootOk) {
                    failStart(
                        "Akses root ditolak. DevMCP butuh root: izinkan DevMCP " +
                            "di Magisk (Superuser), lalu Start lagi."
                    )
                    return@launch
                }
                val baseDir = resolveWorkDir()
                ServerState.update {
                    it.copy(
                        workDirPath = baseDir.absolutePath,
                        toolCallsToday = settings.toolCallsToday(),
                    )
                }
                reportNewCrashes(baseDir)
                val commandLog = CommandLog(baseDir)
                commandLog.ensureExists()
                // Peristiwa ADB wireless masuk commands.log + log UI
                // yang sama (v0.6.1).
                AdbLog.attach(commandLog)
                val shell = RootShell(cacheDir, baseDir)
                val jobs = JobManager(cacheDir, commandLog)
                val tools = Tools(applicationContext, baseDir, shell, jobs, commandLog, settings)
                val port = settings.port
                val server = McpHttpServer(
                    context = this@DevMcpService,
                    port = port,
                    tokenProvider = { settings.mcpToken },
                    tools = tools,
                    jobManager = jobs,
                )
                try {
                    server.start()
                } catch (e: java.net.BindException) {
                    // Port dipakai aplikasi lain: gagal bersih dengan
                    // pesan jelas, tanpa restart loop.
                    failStart(
                        "Gagal membuka port $port: port sedang dipakai " +
                            "aplikasi lain. Ganti port server di tab " +
                            "Pengaturan (seksi Perilaku), lalu Start lagi."
                    )
                    return@launch
                } catch (e: Exception) {
                    failStart(
                        "Gagal membuka port $port: ${e.message}. " +
                            "Coba ganti port server di tab Pengaturan " +
                            "(seksi Perilaku), lalu Start lagi."
                    )
                    return@launch
                }
                rootShell = shell
                jobManager = jobs
                activeJobManager = jobs
                httpServer = server
                // Niat user: server jalan. Bila proses dibunuh sistem,
                // service yang hidup lagi menyalakan ulang (v0.4.1).
                settings.wasRunning = true
                StatsStore.init(applicationContext)
                StatsStore.startSampling()
                ServerState.update {
                    it.copy(
                        running = true,
                        startedAtMs = System.currentTimeMillis(),
                        lastError = null,
                        jobsRunning = 0,
                        port = port,
                    )
                }
                // Wake lock pintar: sesudah running=true supaya
                // updateWakeLock melihat server jalan; diambil hanya
                // bila layar sedang mati.
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                screenOn = pm.isInteractive
                updateWakeLock()
                ServerState.log("server MCP jalan di 127.0.0.1:$port (${tools.registry.size} tool)")
                val tunnelToken = settings.tunnelToken
                if (tunnelToken.isNotEmpty()) {
                    val tunnel = TunnelManager(this@DevMcpService)
                    tunnelManager = tunnel
                    tunnel.start(tunnelToken)
                } else {
                    ServerState.update { it.copy(tunnelState = TunnelState.MATI) }
                    ServerState.log("token tunnel kosong: server hanya lokal, tidak terekspos internet")
                }
                scheduleAutoStop()
                updateNotification()
                // Cek pembaruan diam-diam (tanpa auto-download) bila
                // setting menyala; hasil hanya baris log + status di
                // tab Pengaturan, tidak mengganggu server/tunnel.
                if (settings.autoCheckUpdate) {
                    UpdateManager.check(silent = true)
                }
            } catch (e: Exception) {
                failStart("Gagal Start: ${e.message}")
            } finally {
                starting = false
            }
        }
    }

    /**
     * Tentukan folder kerja saat Start.
     *
     * Bila izin akses semua file (MANAGE_EXTERNAL_STORAGE) diberikan,
     * folder kerja adalah /sdcard/DevMCP: semua path relatif tool
     * file, cwd default exec/exec_bg, commands.log, screencap, dan
     * rekaman resolve ke sana, dan user bisa membuka isinya dari file
     * manager biasa tanpa root. App menulis langsung lewat
     * java.io.File — izin itulah yang membuat penulisan andal; root
     * shell hanya dipakai membuat folder bila mkdir app gagal (mis.
     * folder lama milik root).
     *
     * Bila izin belum diberikan/ditolak: fallback ke filesDir seperti
     * versi sebelumnya + peringatan jelas di log. Start tidak pernah
     * gagal gara-gara folder kerja. Token file + bundel CA tetap di
     * filesDir privat (TunnelManager), tidak ikut pindah.
     */
    private fun resolveWorkDir(): File {
        val granted = Build.VERSION.SDK_INT >= 30 &&
            Environment.isExternalStorageManager()
        if (!granted) {
            ServerState.log(
                "PERINGATAN: izin akses semua file belum diberikan, folder " +
                    "kerja fallback ke penyimpanan privat app " +
                    "(${filesDir.absolutePath}). Beri izin lewat tombol di " +
                    "UI supaya hasil kerja tersimpan di $WORK_DIR_PATH " +
                    "dan bisa dibuka dari file manager."
            )
            return filesDir
        }
        val dir = File(WORK_DIR_PATH)
        val subdirs = listOf(
            "", "logs", "logs/jobs", "screencaps", "recordings", "ui_dumps",
            "crashes",
        )
        fun allReady(): Boolean = subdirs.all { sub ->
            val d = if (sub.isEmpty()) dir else File(dir, sub)
            d.isDirectory && d.canWrite()
        }
        for (sub in subdirs) {
            val d = if (sub.isEmpty()) dir else File(dir, sub)
            if (!d.isDirectory) d.mkdirs()
        }
        if (!allReady()) {
            val paths = subdirs.joinToString(" ") { sub ->
                if (sub.isEmpty()) WORK_DIR_PATH else "$WORK_DIR_PATH/$sub"
            }
            try {
                RootExec.run("mkdir -p $paths; chmod 777 $paths", timeoutSec = 15)
            } catch (e: Exception) {
                ServerState.log("gagal membuat folder kerja lewat root: ${e.message}")
            }
        }
        if (allReady()) {
            ServerState.log("folder kerja: ${dir.absolutePath}")
            return dir
        }
        ServerState.log(
            "PERINGATAN: $WORK_DIR_PATH tidak bisa ditulis walau izin " +
                "akses semua file diberikan; folder kerja fallback ke " +
                filesDir.absolutePath
        )
        return filesDir
    }

    /**
     * Sebut crash report baru (v0.3.4) di log saat Start: file di
     * crashes/ yang lebih baru dari yang terakhir disebut. Hanya
     * log lokal, tidak mengirim ke mana pun.
     */
    private fun reportNewCrashes(baseDir: File) {
        try {
            val dir = CrashReporter.crashesDir(baseDir)
            val files = dir.listFiles { f -> f.isFile && f.name.startsWith("crash-") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            val newest = files.firstOrNull() ?: return
            if (newest.lastModified() > settings.lastCrashReportedMs) {
                settings.lastCrashReportedMs = newest.lastModified()
                ServerState.log(
                    "peringatan: ada crash report baru di " +
                        "crashes/${newest.name} (total ${files.size} file); " +
                        "buka folder kerja untuk melihat stack trace-nya"
                )
            }
        } catch (e: Exception) {
            // crash report tidak boleh menggagalkan Start
        }
    }

    private fun failStart(message: String) {
        // Start gagal bukan niat jalan: jangan auto-restart.
        settings.wasRunning = false
        ServerState.update { it.copy(running = false, lastError = message) }
        ServerState.log("GAGAL Start: $message")
        mainHandler.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopEverything(reason: String) {
        // Indikator kendali layar dilepas total saat server
        // berhenti: tidak boleh ada window nyangkut tanpa lease.
        ScreenIndicator.forceStop()
        StatsStore.stopSampling()
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null
        tunnelManager?.stop()
        tunnelManager = null
        httpServer?.stop()
        httpServer = null
        jobManager?.killAll()
        jobManager = null
        activeJobManager = null
        rootShell?.shutdown()
        rootShell = null
        releaseWakeLock("server berhenti")
        if (ServerState.status.value.running) {
            ServerState.log("server berhenti ($reason)")
        }
        ServerState.update {
            it.copy(
                running = false,
                tunnelState = TunnelState.MATI,
                tunnelConnections = 0,
                tunnelConnectedSinceMs = 0L,
                jobsRunning = 0,
            )
        }
    }

    private fun scheduleAutoStop() {
        if (!settings.autoStopEnabled) return
        val minutes = settings.autoStopMinutes
        val runnable = Runnable {
            ServerState.log("auto-stop setelah $minutes menit")
            // Auto-stop adalah berhenti yang disengaja: tidak bangkit lagi.
            settings.wasRunning = false
            stopEverything("auto-stop")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        autoStopRunnable = runnable
        mainHandler.postDelayed(runnable, minutes * 60_000L)
        ServerState.log("auto-stop aktif: mati sendiri setelah $minutes menit")
    }

    /**
     * Wake lock pintar (v0.4.1 toggle, v0.5.2 perilaku): toggle
     * "Jaga CPU tetap bangun" ON berarti partial wake lock ditahan
     * HANYA saat layar mati dan server jalan — saat itulah CPU bisa
     * tidur dalam dan tunnel putus. Layar menyala wake lock dilepas
     * (CPU bangun sendiri, menahannya hanya boros baterai).
     * Default toggle OFF. Transisi ambil/lepas selalu di-log supaya
     * bisa diverifikasi dari log app.
     */
    private fun updateWakeLock() {
        val shouldHold = ServerState.status.value.running &&
            settings.wakeLockEnabled && !screenOn
        if (shouldHold) {
            acquireWakeLock()
        } else {
            releaseWakeLock(
                when {
                    !settings.wakeLockEnabled -> "toggle dimatikan"
                    screenOn -> "layar menyala"
                    else -> "server tidak jalan"
                }
            )
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "devmcp:server").apply {
                setReferenceCounted(false)
                acquire()
            }
            ServerState.log(
                "wake lock diambil: layar mati, CPU dijaga tetap bangun " +
                    "selama server jalan"
            )
        } catch (e: Exception) {
            ServerState.log("wakelock gagal: ${e.message}")
        }
    }

    private fun releaseWakeLock(reason: String) {
        val held = wakeLock?.isHeld == true
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (e: Exception) {
            // wake lock sudah lepas
        }
        wakeLock = null
        if (held) {
            ServerState.log("wake lock dilepas: $reason")
        }
    }

    /** Toggle wake lock diubah UI saat server jalan: berlaku langsung. */
    private fun applyWakeLockSetting() {
        if (!ServerState.status.value.running) return
        updateWakeLock()
        if (settings.wakeLockEnabled && screenOn) {
            ServerState.log(
                "wake lock pintar aktif: diambil otomatis saat layar mati, " +
                    "dilepas saat layar menyala"
            )
        }
    }

    // ------------------------------------------------------------------
    // Notifikasi foreground
    // ------------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Server DevMCP",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Status server MCP dan tunnel DevMCP"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DevMcpService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("DevMCP jalan")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun startForegroundWithNotification(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val status = ServerState.status.value
        val text = when (status.tunnelState) {
            TunnelState.TERSAMBUNG -> "MCP :${status.port} - tunnel tersambung (${status.tunnelConnections})"
            TunnelState.MENYAMBUNG -> "MCP :${status.port} - tunnel menyambung..."
            TunnelState.ERROR -> "MCP :${status.port} - tunnel error"
            TunnelState.MATI -> "MCP :${status.port} - tunnel mati (lokal saja)"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_START = "com.arbdevai.devmcp.action.START"
        const val ACTION_STOP = "com.arbdevai.devmcp.action.STOP"
        /** Folder kerja lokal di penyimpanan bersama (dibuka file manager). */
        const val WORK_DIR_PATH = "/sdcard/DevMCP"
        private const val CHANNEL_ID = "devmcp_service"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, DevMcpService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        /** JobManager aktif untuk tombol Stop job di UI (v0.3.4). */
        @Volatile
        var activeJobManager: JobManager? = null
            private set

        @Volatile
        private var instance: DevMcpService? = null

        /** Terapkan toggle wake lock ke service yang sedang jalan. */
        fun applyWakeLockSetting() {
            instance?.applyWakeLockSetting()
        }

        fun killJob(jobId: String) {
            Thread {
                try {
                    activeJobManager?.kill(jobId)
                } catch (e: Exception) {
                    ServerState.log("gagal menghentikan job $jobId: ${e.message}")
                }
            }.apply { isDaemon = true; name = "devmcp-ui-kill-job"; start() }
        }

        fun stop(context: Context) {
            val intent = Intent(context, DevMcpService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
