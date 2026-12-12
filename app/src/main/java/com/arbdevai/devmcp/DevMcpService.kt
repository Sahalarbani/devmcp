package com.arbdevai.devmcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.arbdevai.devmcp.core.CommandLog
import com.arbdevai.devmcp.core.JobManager
import com.arbdevai.devmcp.core.McpHttpServer
import com.arbdevai.devmcp.core.RootExec
import com.arbdevai.devmcp.core.RootShell
import com.arbdevai.devmcp.core.SecretRedactor
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.Settings
import com.arbdevai.devmcp.core.Tools
import com.arbdevai.devmcp.core.TunnelManager
import com.arbdevai.devmcp.core.TunnelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service yang memegang server MCP + tunnel cloudflared.
 * Start: cek token, cek root (prompt Magisk), nyalakan HTTP server di
 * 127.0.0.1:8000, lalu tunnel bila token tunnel terisi.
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
    private var autoStopRunnable: Runnable? = null
    @Volatile
    private var starting = false

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything("dihentikan user")
                stopSelf()
            }
            else -> startEverything()
        }
        return START_STICKY
    }

    override fun onDestroy() {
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
                val baseDir = filesDir
                val commandLog = CommandLog(baseDir)
                commandLog.ensureExists()
                val shell = RootShell(cacheDir, baseDir)
                val jobs = JobManager(cacheDir, commandLog)
                val tools = Tools(baseDir, shell, jobs, commandLog)
                val server = McpHttpServer(
                    context = this@DevMcpService,
                    port = Settings.PORT,
                    tokenProvider = { settings.mcpToken },
                    tools = tools,
                    jobManager = jobs,
                )
                try {
                    server.start()
                } catch (e: Exception) {
                    failStart(
                        "Gagal membuka port ${Settings.PORT}: ${e.message}. " +
                            "Mungkin server lama (DevBox) masih jalan; matikan dulu."
                    )
                    return@launch
                }
                rootShell = shell
                jobManager = jobs
                httpServer = server
                acquireWakeLock()
                ServerState.update {
                    it.copy(
                        running = true,
                        startedAtMs = System.currentTimeMillis(),
                        lastError = null,
                        jobsRunning = 0,
                    )
                }
                ServerState.log("server MCP jalan di 127.0.0.1:${Settings.PORT} (${tools.registry.size} tool)")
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
            } catch (e: Exception) {
                failStart("Gagal Start: ${e.message}")
            } finally {
                starting = false
            }
        }
    }

    private fun failStart(message: String) {
        ServerState.update { it.copy(running = false, lastError = message) }
        ServerState.log("GAGAL Start: $message")
        mainHandler.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopEverything(reason: String) {
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null
        tunnelManager?.stop()
        tunnelManager = null
        httpServer?.stop()
        httpServer = null
        jobManager?.killAll()
        jobManager = null
        rootShell?.shutdown()
        rootShell = null
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
        if (ServerState.status.value.running) {
            ServerState.log("server berhenti ($reason)")
        }
        ServerState.update {
            it.copy(
                running = false,
                tunnelState = TunnelState.MATI,
                tunnelConnections = 0,
                jobsRunning = 0,
            )
        }
    }

    private fun scheduleAutoStop() {
        if (!settings.autoStopEnabled) return
        val minutes = settings.autoStopMinutes
        val runnable = Runnable {
            ServerState.log("auto-stop setelah $minutes menit")
            stopEverything("auto-stop")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        autoStopRunnable = runnable
        mainHandler.postDelayed(runnable, minutes * 60_000L)
        ServerState.log("auto-stop aktif: mati sendiri setelah $minutes menit")
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "devmcp:server").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            ServerState.log("wakelock gagal: ${e.message}")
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
            TunnelState.TERSAMBUNG -> "MCP :${Settings.PORT} - tunnel tersambung (${status.tunnelConnections})"
            TunnelState.MENYAMBUNG -> "MCP :${Settings.PORT} - tunnel menyambung..."
            TunnelState.ERROR -> "MCP :${Settings.PORT} - tunnel error"
            TunnelState.MATI -> "MCP :${Settings.PORT} - tunnel mati (lokal saja)"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_START = "com.arbdevai.devmcp.action.START"
        const val ACTION_STOP = "com.arbdevai.devmcp.action.STOP"
        private const val CHANNEL_ID = "devmcp_service"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, DevMcpService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, DevMcpService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
