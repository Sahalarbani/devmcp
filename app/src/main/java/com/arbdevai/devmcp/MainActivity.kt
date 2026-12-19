package com.arbdevai.devmcp

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.arbdevai.devmcp.core.AdbDevice
import com.arbdevai.devmcp.core.AdbLog
import com.arbdevai.devmcp.core.AdbServiceDiscovery
import com.arbdevai.devmcp.core.AdbWirelessManager
import com.arbdevai.devmcp.core.DiscoveredAdbService
import com.arbdevai.devmcp.core.chooseAdbPairingTarget
import com.arbdevai.devmcp.core.isStaleAdbPairingPort
import com.arbdevai.devmcp.core.resolveAdbConnectPort
import com.arbdevai.devmcp.core.sameAdbHost
import com.arbdevai.devmcp.core.CommandHistory
import com.arbdevai.devmcp.core.CommandHistoryEntry
import com.arbdevai.devmcp.core.CommandResult
import com.arbdevai.devmcp.core.LogClassifier
import com.arbdevai.devmcp.core.LogKind
import com.arbdevai.devmcp.core.OverlayStore
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.Settings
import com.arbdevai.devmcp.core.SettingsBackup
import com.arbdevai.devmcp.core.TunnelState
import com.arbdevai.devmcp.core.UpdateManager
import com.arbdevai.devmcp.core.UpdateState
import com.arbdevai.devmcp.core.randomHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Palet mockup redesain v0.3.0: dark OLED + volt lime, kartu #141414.
private val Lime = Color(0xFFC6F135)
private val BgBlack = Color(0xFF000000)
private val Surface = Color(0xFF141414)
private val SurfaceVariant = Color(0xFF1E1E1E)
private val Border = Color(0xFF262626)
private val DividerColor = Color(0xFF1E1E1E)
private val TextMain = Color(0xFFEEEEEE)
private val TextMuted = Color(0xFF9A9A9A)
private val ErrorRed = Color(0xFFFF5C5C)
private val WarningYellow = Color(0xFFFFC94D)
private val CommandCyan = Color(0xFF7DD3FC)
private val LogDim = Color(0xFF777777)
private val LogTimestamp = Color(0xFF555555)
private val LogInfo = Color(0xFFBBBBBB)
private val LogBoxBg = Color(0xFF0A0A0A)

private enum class Tab(val label: String, val iconRes: Int) {
    SERVER("Server", R.drawable.ic_tab_server),
    LOG("Log", R.drawable.ic_tab_log),
    SETTINGS("Pengaturan", R.drawable.ic_tab_settings),
}

private enum class LogFilter(val label: String) {
    SEMUA("Semua"),
    ERROR("Error"),
    TUNNEL("Tunnel"),
    // Riwayat perintah terstruktur dari commands.log (v0.4.1),
    // bukan filter baris log UI.
    PERINTAH("Perintah"),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.arbdevai.devmcp.core.CrashReporter.install(this)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Lime,
                    onPrimary = Color.Black,
                    background = BgBlack,
                    onBackground = TextMain,
                    surface = Surface,
                    onSurface = TextMain,
                    surfaceVariant = SurfaceVariant,
                    onSurfaceVariant = TextMuted,
                    outline = Border,
                    error = ErrorRed,
                )
            ) {
                DevMcpScreen()
            }
        }
    }
}

@Composable
private fun DevMcpScreen() {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val status by ServerState.status.collectAsStateWithLifecycle()
    val logLines by ServerState.logLines.collectAsStateWithLifecycle()
    var tab by remember { mutableStateOf(Tab.SERVER) }

    // Badge error tab Log (v0.3.2): penanda merah bila ada baris
    // error baru sejak tab Log terakhir dibuka. Nilai awal = errorSeq
    // saat layar pertama digambar, jadi baris lama tidak dihitung.
    val errorSeq by ServerState.errorSeq.collectAsStateWithLifecycle()
    var seenErrorSeq by remember { mutableLongStateOf(ServerState.errorSeq.value) }
    LaunchedEffect(tab, errorSeq) {
        if (tab == Tab.LOG) seenErrorSeq = errorSeq
    }
    val logErrorBadge = tab != Tab.LOG && errorSeq > seenErrorSeq

    var mcpToken by remember { mutableStateOf(settings.mcpToken) }
    var tunnelToken by remember { mutableStateOf(settings.tunnelToken) }
    var autostart by remember { mutableStateOf(settings.autostart) }
    var autoStop by remember { mutableStateOf(settings.autoStopEnabled) }
    var autoStopMinutes by remember { mutableStateOf(settings.autoStopMinutes.toString()) }
    var autoCheckUpdate by remember { mutableStateOf(settings.autoCheckUpdate) }
    var portText by remember { mutableStateOf(settings.port.toString()) }
    var readOnly by remember { mutableStateOf(settings.readOnly) }
    var allowExec by remember { mutableStateOf(settings.allowExec) }
    var allowInput by remember { mutableStateOf(settings.allowInput) }
    var allowInstall by remember { mutableStateOf(settings.allowInstall) }
    var allowAdb by remember { mutableStateOf(settings.allowAdb) }
    var tunnelNotifications by remember {
        mutableStateOf(settings.tunnelNotifications)
    }
    var wakeLock by remember { mutableStateOf(settings.wakeLockEnabled) }
    var tunnelProtocol by remember { mutableStateOf(settings.tunnelProtocol) }
    var tunnelReplicas by remember { mutableStateOf(settings.tunnelReplicas) }

    // Sesudah import pengaturan: baca ulang semua state UI dari
    // Settings supaya toggle/field langsung mencerminkan nilai baru.
    fun reloadSettingsFromStore() {
        autostart = settings.autostart
        autoStop = settings.autoStopEnabled
        autoStopMinutes = settings.autoStopMinutes.toString()
        autoCheckUpdate = settings.autoCheckUpdate
        portText = settings.port.toString()
        readOnly = settings.readOnly
        allowExec = settings.allowExec
        allowInput = settings.allowInput
        allowInstall = settings.allowInstall
        allowAdb = settings.allowAdb
        tunnelNotifications = settings.tunnelNotifications
        wakeLock = settings.wakeLockEnabled
        tunnelProtocol = settings.tunnelProtocol
        tunnelReplicas = settings.tunnelReplicas
    }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* service tetap jalan walau izin ditolak */ }

    // Izin akses semua file untuk folder kerja /sdcard/DevMCP; dibaca
    // ulang tiap UI resume (user baru balik dari pengaturan sistem).
    var storageGranted by remember { mutableStateOf(isStorageGranted()) }
    // Izin install aplikasi untuk in-app update; sama, dibaca ulang
    // tiap resume sesudah user balik dari pengaturan sistem.
    var installGranted by remember { mutableStateOf(UpdateManager.canInstall(context)) }
    // Izin panel arahan melayang (v0.6.0); dibaca ulang tiap resume
    // sesudah user balik dari pengaturan sistem.
    var overlayGranted by remember { mutableStateOf(OverlayService.canDraw(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                storageGranted = isStorageGranted()
                installGranted = UpdateManager.canInstall(context)
                overlayGranted = OverlayService.canDraw(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun onStart() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val pm = context.getSystemService(PowerManager::class.java)
        if (!isStorageGranted() && !settings.storagePermissionAsked) {
            // Minta izin folder kerja sekali; service tetap Start
            // (fallback filesDir) walau user belum memberi izin.
            settings.storagePermissionAsked = true
            openStorageSettings(context)
        } else if (!pm.isIgnoringBatteryOptimizations(context.packageName) &&
            !settings.batteryExemptionAsked
        ) {
            settings.batteryExemptionAsked = true
            try {
                context.startActivity(
                    Intent(
                        AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${context.packageName}")
                    )
                )
            } catch (e: Exception) {
                ServerState.log("gagal membuka setting baterai: ${e.message}")
            }
        }
        DevMcpService.start(context)
    }

    Scaffold(containerColor = BgBlack) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .padding(horizontal = 14.dp)
                .padding(top = 12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "DevMCP",
                    color = TextMain,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "v${BuildConfig.VERSION_NAME}",
                    color = Color(0xFF888888),
                    fontSize = 12.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    if (status.running) "JALAN" else "MATI",
                    color = if (status.running) Lime else TextMuted,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(12.dp))

            Box(modifier = Modifier.weight(1f)) {
                when (tab) {
                    Tab.SERVER -> ServerTab(
                        status = status,
                        readOnly = readOnly,
                        onStart = { onStart() },
                        onStop = { DevMcpService.stop(context) },
                    )
                    Tab.LOG -> LogTab(logLines, status.workDirPath)
                    Tab.SETTINGS -> SettingsTab(
                        overlayGranted = overlayGranted,
                        storageGranted = storageGranted,
                        installGranted = installGranted,
                        autoCheckUpdate = autoCheckUpdate,
                        onAutoCheckUpdateChange = { value ->
                            autoCheckUpdate = value
                            settings.autoCheckUpdate = value
                        },
                        serverRunning = status.running,
                        activePort = status.port,
                        portText = portText,
                        onPortTextChange = { value ->
                            portText = value.filter { c -> c.isDigit() }.take(5)
                            portText.toIntOrNull()?.let { port ->
                                if (port in Settings.MIN_PORT..Settings.MAX_PORT) {
                                    settings.port = port
                                }
                            }
                        },
                        workDirPath = status.workDirPath.ifEmpty { DevMcpService.WORK_DIR_PATH },
                        mcpToken = mcpToken,
                        onMcpTokenChange = { value ->
                            mcpToken = value
                            settings.mcpToken = value
                        },
                        tunnelToken = tunnelToken,
                        onTunnelTokenChange = { value ->
                            tunnelToken = value
                            settings.tunnelToken = value
                        },
                        autostart = autostart,
                        onAutostartChange = { value ->
                            autostart = value
                            settings.autostart = value
                        },
                        autoStop = autoStop,
                        onAutoStopChange = { value ->
                            autoStop = value
                            settings.autoStopEnabled = value
                        },
                        autoStopMinutes = autoStopMinutes,
                        onAutoStopMinutesChange = { value ->
                            autoStopMinutes = value.filter { c -> c.isDigit() }.take(4)
                            autoStopMinutes.toIntOrNull()?.let { minutes ->
                                settings.autoStopMinutes = minutes
                            }
                        },
                        readOnly = readOnly,
                        onReadOnlyChange = { value ->
                            readOnly = value
                            settings.readOnly = value
                        },
                        allowExec = allowExec,
                        onAllowExecChange = { value ->
                            allowExec = value
                            settings.allowExec = value
                        },
                        allowInput = allowInput,
                        onAllowInputChange = { value ->
                            allowInput = value
                            settings.allowInput = value
                        },
                        allowInstall = allowInstall,
                        onAllowInstallChange = { value ->
                            allowInstall = value
                            settings.allowInstall = value
                        },
                        allowAdb = allowAdb,
                        onAllowAdbChange = { value ->
                            allowAdb = value
                            settings.allowAdb = value
                        },
                        tunnelNotifications = tunnelNotifications,
                        onTunnelNotificationsChange = { value ->
                            tunnelNotifications = value
                            settings.tunnelNotifications = value
                        },
                        wakeLock = wakeLock,
                        onWakeLockChange = { value ->
                            wakeLock = value
                            settings.wakeLockEnabled = value
                            DevMcpService.applyWakeLockSetting()
                        },
                        tunnelProtocol = tunnelProtocol,
                        onTunnelProtocolChange = { value ->
                            tunnelProtocol = value
                            settings.tunnelProtocol = value
                        },
                        tunnelReplicas = tunnelReplicas,
                        onTunnelReplicasChange = { value ->
                            tunnelReplicas = value
                            settings.tunnelReplicas = value
                        },
                        onSettingsImported = { reloadSettingsFromStore() },
                    )
                }
            }

            TabBar(tab, logErrorBadge) { tab = it }
        }
    }
}

@Composable
private fun TabBar(current: Tab, logErrorBadge: Boolean, onSelect: (Tab) -> Unit) {
    Column {
        HorizontalDivider(color = Color(0xFF222222))
        Row(modifier = Modifier.fillMaxWidth()) {
            Tab.entries.forEach { item ->
                val active = item == current
                val color = if (active) Lime else Color(0xFF888888)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onSelect(item) }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Box {
                        Icon(
                            painter = painterResource(item.iconRes),
                            contentDescription = item.label,
                            tint = color,
                            modifier = Modifier.size(22.dp),
                        )
                        if (item == Tab.LOG && logErrorBadge) {
                            // Titik merah: ada error baru di log sejak
                            // tab Log terakhir dibuka.
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(9.dp)
                                    .background(ErrorRed, RoundedCornerShape(50)),
                            )
                        }
                    }
                    Text(item.label, color = color, fontSize = 12.sp)
                }
            }
        }
    }
}

/** Tab Server: kartu status + tombol Start/Stop saja (mockup). */
@Composable
private fun ServerTab(
    status: com.arbdevai.devmcp.core.ServerStatus,
    readOnly: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (readOnly) {
            // Badge jelas supaya user tidak lupa mode read-only aktif:
            // agen hanya bisa membaca, tool pengubah keadaan ditolak.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF2A2107), RoundedCornerShape(14.dp))
                    .border(1.dp, WarningYellow, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "READ-ONLY",
                    color = WarningYellow,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    "Agen hanya bisa membaca; exec, tulis file, input, " +
                        "dan install ditolak. Matikan di Pengaturan > Keamanan.",
                    color = TextMain,
                    fontSize = 12.sp,
                )
            }
        }
        StatusCard(status)
        if (status.running) {
            OutlinedButton(
                onClick = onStop,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
                border = androidx.compose.foundation.BorderStroke(1.5.dp, ErrorRed),
            ) {
                Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Stop", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        } else {
            Button(
                onClick = onStart,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Lime,
                    contentColor = Color.Black,
                ),
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("Start", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
        status.lastError?.let { error ->
            Text(error, color = ErrorRed, fontSize = 12.sp)
        }
        if (status.jobs.isNotEmpty()) {
            JobsCard(status)
        }
        Text(
            "Token dan pengaturan lain ada di tab Pengaturan.",
            color = LogDim,
            fontSize = 12.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun StatusCard(status: com.arbdevai.devmcp.core.ServerStatus) {
    val context = LocalContext.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(status.running) {
        while (status.running) {
            nowMs = System.currentTimeMillis()
            delay(1000)
        }
    }
    val uptime = if (status.running && status.startedAtMs > 0) {
        formatUptime(nowMs - status.startedAtMs)
    } else {
        "-"
    }
    val protocolLabel =
        com.arbdevai.devmcp.core.Settings.tunnelProtocolLabel(status.tunnelProtocol)
    val tunnelText = when (status.tunnelState) {
        TunnelState.TERSAMBUNG ->
            "tersambung (${status.tunnelConnections} koneksi, $protocolLabel)"
        TunnelState.MENYAMBUNG -> "menyambung... ($protocolLabel)"
        TunnelState.ERROR -> "error"
        TunnelState.MATI -> "mati"
    }
    val tunnelColor = when (status.tunnelState) {
        TunnelState.TERSAMBUNG -> Lime
        TunnelState.ERROR -> ErrorRed
        else -> TextMain
    }
    val rootText = when (status.rootOk) {
        true -> "terdeteksi"
        false -> "ditolak"
        null -> "belum dicek"
    }
    CardBox {
        StatusRow(
            "Server MCP",
            if (status.running) "jalan di 127.0.0.1:${status.port}" else "mati",
        )
        StatusRow("Umur proses", uptime)
        StatusRow("Tunnel", tunnelText, tunnelColor)
        StatusRow(
            "Root",
            rootText,
            if (status.rootOk == false) ErrorRed else TextMain,
        )
        StatusRow("Job background", status.jobsRunning.toString())
        val batteryText = status.batteryLevel?.let { level ->
            "$level%" + when {
                status.batteryWarning -> " (tidak dicas) - rendah"
                status.batteryCharging -> " (dicas)"
                else -> " (tidak dicas)"
            }
        } ?: "-"
        StatusRow(
            "Baterai",
            batteryText,
            if (status.batteryWarning) WarningYellow else TextMain,
        )
        // Statistik ringkas (v0.3.4): perintah hari ini, uptime
        // tunnel, job jalan — sebaris kecil di bawah kartu status.
        val tunnelUptime = if (status.tunnelConnectedSinceMs > 0) {
            formatUptime(nowMs - status.tunnelConnectedSinceMs)
        } else {
            "-"
        }
        Text(
            "Hari ini ${status.toolCallsToday} perintah tool - " +
                "tunnel nyambung $tunnelUptime - " +
                "${status.jobsRunning} job jalan",
            color = TextMuted,
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 10.dp),
        )
        HorizontalDivider(color = DividerColor)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Folder kerja", color = TextMuted, fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            Text(
                status.workDirPath.ifEmpty { DevMcpService.WORK_DIR_PATH },
                color = TextMain,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                "Buka folder",
                color = Lime,
                fontSize = 14.sp,
                modifier = Modifier.clickable {
                    openWorkFolder(
                        context,
                        status.workDirPath.ifEmpty { DevMcpService.WORK_DIR_PATH },
                    )
                },
            )
        }
    }
}

/** Daftar job background terakhir + tombol Stop (v0.3.4). */
@Composable
private fun JobsCard(status: com.arbdevai.devmcp.core.ServerStatus) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel("Job background")
        CardBox {
            status.jobs.forEachIndexed { index, job ->
                if (index > 0) HorizontalDivider(color = DividerColor)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            job.command.ifEmpty { job.id },
                            color = TextMain,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val (label, color) = when (job.status) {
                            "running" -> "jalan" to Lime
                            "done" -> "selesai (exit ${job.exitCode ?: 0})" to TextMuted
                            "killed" -> "dihentikan" to WarningYellow
                            else -> "gagal (exit ${job.exitCode ?: "?"})" to ErrorRed
                        }
                        Text(label, color = color, fontSize = 12.sp)
                    }
                    if (job.status == "running") {
                        Spacer(Modifier.width(12.dp))
                        Text(
                            "Stop",
                            color = ErrorRed,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable {
                                DevMcpService.killJob(job.id)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String, valueColor: Color = TextMain) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = TextMuted, fontSize = 14.sp)
        Spacer(Modifier.weight(1f))
        Text(value, color = valueColor, fontSize = 14.sp)
    }
    HorizontalDivider(color = DividerColor)
}

@Composable
private fun CardBox(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Surface, RoundedCornerShape(16.dp))
            .border(1.dp, Border, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp),
    ) {
        content()
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        color = Color(0xFF8A8A8A),
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 2.dp, top = 6.dp, bottom = 2.dp),
    )
}

/** Tab Log: layar penuh, berwarna per baris, chip filter (mockup). */
@Composable
private fun LogTab(logLines: List<String>, workDirPath: String) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var filter by remember { mutableStateOf(LogFilter.SEMUA) }
    val visible = remember(logLines, filter) {
        when (filter) {
            LogFilter.SEMUA -> logLines
            LogFilter.ERROR -> logLines.filter { LogClassifier.isErrorOrWarning(it) }
            LogFilter.TUNNEL -> logLines.filter { LogClassifier.isTunnel(it) }
            LogFilter.PERINTAH -> emptyList()
        }
    }
    // Riwayat perintah (v0.4.1): parse commands.log di folder kerja,
    // dimuat ulang saat chip Perintah dipilih dan saat log bertambah.
    var history by remember { mutableStateOf<List<CommandHistoryEntry>>(emptyList()) }
    LaunchedEffect(filter, logLines.size, workDirPath) {
        if (filter == LogFilter.PERINTAH) {
            history = withContext(Dispatchers.IO) {
                val base = workDirPath.ifEmpty { DevMcpService.WORK_DIR_PATH }
                CommandHistory.load(java.io.File(base, "logs/commands.log"))
            }
        }
    }
    val copyText = if (filter == LogFilter.PERINTAH) {
        history.joinToString("\n") { entry ->
            "[${entry.time}] ${entry.tool} (${entry.result.name.lowercase()}): " +
                entry.summary
        }
    } else {
        visible.joinToString("\n")
    }
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LogFilter.entries.forEach { item ->
                    val active = item == filter
                    Box(
                        modifier = Modifier
                            .background(
                                if (active) Lime else Color.Transparent,
                                RoundedCornerShape(999.dp),
                            )
                            .border(
                                1.dp,
                                if (active) Lime else Color(0xFF333333),
                                RoundedCornerShape(999.dp),
                            )
                            .clickable { filter = item }
                            .padding(horizontal = 13.dp, vertical = 5.dp),
                    ) {
                        Text(
                            item.label,
                            color = if (active) Color.Black else Color(0xFFBBBBBB),
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                        )
                    }
                }
            }
            Text(
                "Salin log",
                color = Lime,
                fontSize = 13.sp,
                modifier = Modifier.clickable(enabled = copyText.isNotEmpty()) {
                    clipboard.setText(AnnotatedString(copyText))
                    Toast.makeText(context, "Log disalin", Toast.LENGTH_SHORT).show()
                },
            )
            Spacer(Modifier.width(4.dp))
            Text(
                "Bersihkan",
                color = Color(0xFF999999),
                fontSize = 13.sp,
                modifier = Modifier.clickable(enabled = logLines.isNotEmpty()) {
                    ServerState.clearLog()
                },
            )
        }
        Spacer(Modifier.height(10.dp))
        if (filter == LogFilter.PERINTAH) {
            HistoryView(history, Modifier.weight(1f))
        } else {
            LogView(visible, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * Riwayat perintah terstruktur (v0.4.1): waktu, nama tool,
 * ringkasan, hasil berwarna (sukses lime, gagal merah, ditolak
 * kuning), terbaru di atas, maks 200 dari commands.log.
 */
@Composable
private fun HistoryView(
    entries: List<CommandHistoryEntry>,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(LogBoxBg, RoundedCornerShape(14.dp))
            .border(1.dp, Border, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (entries.isEmpty()) {
            Text(
                "Belum ada riwayat perintah. Riwayat dibaca dari " +
                    "logs/commands.log di folder kerja sesudah agen " +
                    "menjalankan tool.",
                color = TextMuted,
                fontSize = 11.sp,
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                itemsIndexed(entries) { index, entry ->
                    if (index > 0) HorizontalDivider(color = DividerColor)
                    val (resultLabel, resultColor) = when (entry.result) {
                        CommandResult.SUKSES -> "sukses" to Lime
                        CommandResult.GAGAL -> "gagal" to ErrorRed
                        CommandResult.DITOLAK -> "ditolak" to WarningYellow
                    }
                    Column(modifier = Modifier.padding(vertical = 7.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                entry.time,
                                color = LogTimestamp,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                entry.tool,
                                color = CommandCyan,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                            )
                            Spacer(Modifier.weight(1f))
                            Text(resultLabel, color = resultColor, fontSize = 11.sp)
                        }
                        Text(
                            entry.summary,
                            color = LogInfo,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LogView(lines: List<String>, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    var lastSize by remember { mutableIntStateOf(0) }
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            // Ikuti baris baru hanya bila user sedang di dekat bawah,
            // atau daftar menyusut (ganti filter / bersihkan).
            if (lastVisible >= lastSize - 3 || lines.size < lastSize) {
                listState.scrollToItem(lines.size - 1)
            }
        }
        lastSize = lines.size
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(LogBoxBg, RoundedCornerShape(14.dp))
            .border(1.dp, Border, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (lines.isEmpty()) {
            Text("Belum ada log. Tekan Start di tab Server.", color = TextMuted, fontSize = 11.sp)
        } else {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                itemsIndexed(lines) { _, line ->
                    Text(
                        coloredLogLine(line),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 16.sp,
                    )
                }
            }
        }
    }
}

/** Stempel waktu abu gelap, isi baris sesuai kategori warna. */
private fun coloredLogLine(line: String): AnnotatedString {
    val color = when (LogClassifier.classify(line)) {
        LogKind.ERROR -> ErrorRed
        LogKind.WARNING -> WarningYellow
        LogKind.SUCCESS -> Lime
        LogKind.COMMAND -> CommandCyan
        LogKind.CLOUDFLARED -> LogDim
        LogKind.INFO -> LogInfo
    }
    return buildAnnotatedString {
        if (line.length > 11 && line[0] == '[' && line[9] == ']') {
            withStyle(SpanStyle(color = LogTimestamp)) { append(line.substring(0, 11)) }
            withStyle(SpanStyle(color = color)) { append(line.substring(11)) }
        } else {
            withStyle(SpanStyle(color = color)) { append(line) }
        }
    }
}

/** Tab Pengaturan: pembaruan aplikasi + token + perilaku (mockup). */
@Composable
private fun SettingsTab(
    overlayGranted: Boolean,
    storageGranted: Boolean,
    installGranted: Boolean,
    autoCheckUpdate: Boolean,
    onAutoCheckUpdateChange: (Boolean) -> Unit,
    serverRunning: Boolean,
    activePort: Int,
    portText: String,
    onPortTextChange: (String) -> Unit,
    workDirPath: String,
    mcpToken: String,
    onMcpTokenChange: (String) -> Unit,
    tunnelToken: String,
    onTunnelTokenChange: (String) -> Unit,
    autostart: Boolean,
    onAutostartChange: (Boolean) -> Unit,
    autoStop: Boolean,
    onAutoStopChange: (Boolean) -> Unit,
    autoStopMinutes: String,
    onAutoStopMinutesChange: (String) -> Unit,
    readOnly: Boolean,
    onReadOnlyChange: (Boolean) -> Unit,
    allowExec: Boolean,
    onAllowExecChange: (Boolean) -> Unit,
    allowInput: Boolean,
    onAllowInputChange: (Boolean) -> Unit,
    allowInstall: Boolean,
    onAllowInstallChange: (Boolean) -> Unit,
    allowAdb: Boolean,
    onAllowAdbChange: (Boolean) -> Unit,
    tunnelNotifications: Boolean,
    onTunnelNotificationsChange: (Boolean) -> Unit,
    wakeLock: Boolean,
    onWakeLockChange: (Boolean) -> Unit,
    tunnelProtocol: String,
    onTunnelProtocolChange: (String) -> Unit,
    tunnelReplicas: Int,
    onTunnelReplicasChange: (Int) -> Unit,
    onSettingsImported: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!storageGranted) {
            StoragePermissionCard(onGrantClick = { openStorageSettings(context) })
        }

        SectionLabel("Pembaruan aplikasi")
        UpdateCard(
            installGranted = installGranted,
            autoCheckUpdate = autoCheckUpdate,
            onAutoCheckUpdateChange = onAutoCheckUpdateChange,
        )

        SectionLabel("Token")
        CardBox {
            Column(
                modifier = Modifier.padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TokenField(
                    label = "Token MCP (wajib, sama dengan yang di klien)",
                    value = mcpToken,
                    onValueChange = onMcpTokenChange,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onMcpTokenChange(randomHex(16)) }) {
                        Text("Buat token acak", color = Lime, fontSize = 12.sp)
                    }
                    TextButton(
                        onClick = { clipboard.setText(AnnotatedString(mcpToken)) },
                        enabled = mcpToken.isNotEmpty(),
                    ) {
                        Text("Salin", color = Lime, fontSize = 12.sp)
                    }
                }
                TokenField(
                    label = "Token tunnel Cloudflare (kosong = lokal saja)",
                    value = tunnelToken,
                    onValueChange = onTunnelTokenChange,
                )
            }
        }

        SectionLabel("Perilaku")
        CardBox {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Autostart setelah boot", color = TextMain, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                DevMcpSwitch(autostart, onAutostartChange)
            }
            HorizontalDivider(color = DividerColor)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Auto-stop", color = TextMain, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                OutlinedTextField(
                    value = autoStopMinutes,
                    onValueChange = onAutoStopMinutesChange,
                    modifier = Modifier.width(88.dp),
                    singleLine = true,
                    enabled = autoStop,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    suffix = { Text("mnt", fontSize = 11.sp, color = TextMuted) },
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = TextMain),
                    colors = tokenFieldColors(),
                )
                Spacer(Modifier.width(10.dp))
                DevMcpSwitch(autoStop, onAutoStopChange)
            }
            HorizontalDivider(color = DividerColor)
            SwitchRow(
                label = "Notifikasi tunnel",
                description = "Notifikasi sistem saat tunnel putus dan " +
                    "saat tersambung lagi. Start/Stop manual tidak " +
                    "dinotifikasi.",
                checked = tunnelNotifications,
                onCheckedChange = onTunnelNotificationsChange,
            )
            HorizontalDivider(color = DividerColor)
            SwitchRow(
                label = "Jaga CPU tetap bangun",
                description = "Wake lock pintar: hanya ditahan saat " +
                    "layar mati dan server jalan (CPU tidak tidur dalam, " +
                    "tunnel tidak putus), dilepas saat layar menyala " +
                    "supaya hemat baterai. Default mati.",
                checked = wakeLock,
                onCheckedChange = onWakeLockChange,
            )
            HorizontalDivider(color = DividerColor)
            Column(modifier = Modifier.padding(vertical = 10.dp)) {
                Text("Protokol tunnel", color = TextMain, fontSize = 14.sp)
                Text(
                    "Otomatis = QUIC (UDP) dengan fallback. HTTP2 (TCP) " +
                        "lebih tahan jaringan/ISP yang membuang paket UDP " +
                        "— pilih HTTP2 bila tunnel sering putus. Berlaku " +
                        "saat Start berikutnya.",
                    color = TextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.arbdevai.devmcp.core.Settings.TUNNEL_PROTOCOLS.forEach { value ->
                        val active = value == tunnelProtocol
                        Box(
                            modifier = Modifier
                                .background(
                                    if (active) Lime else Color.Transparent,
                                    RoundedCornerShape(999.dp),
                                )
                                .border(
                                    1.dp,
                                    if (active) Lime else Color(0xFF333333),
                                    RoundedCornerShape(999.dp),
                                )
                                .clickable { onTunnelProtocolChange(value) }
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text(
                                com.arbdevai.devmcp.core.Settings
                                    .tunnelProtocolLabel(value),
                                color = if (active) Color.Black else TextMain,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = DividerColor)
            Column(modifier = Modifier.padding(vertical = 10.dp)) {
                Text("Connector tunnel", color = TextMain, fontSize = 14.sp)
                Text(
                    "Jumlah proses cloudflared (replica) dengan token " +
                        "yang sama. Lebih banyak = transfer paralel lebih " +
                        "kencang, tapi CPU/baterai lebih boros. 1 = " +
                        "perilaku lama. Berlaku saat Start berikutnya.",
                    color = TextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (1..com.arbdevai.devmcp.core.Settings.MAX_TUNNEL_REPLICAS)
                        .forEach { value ->
                            val active = value == tunnelReplicas
                            Box(
                                modifier = Modifier
                                    .background(
                                        if (active) Lime else Color.Transparent,
                                        RoundedCornerShape(999.dp),
                                    )
                                    .border(
                                        1.dp,
                                        if (active) Lime else Color(0xFF333333),
                                        RoundedCornerShape(999.dp),
                                    )
                                    .clickable { onTunnelReplicasChange(value) }
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    value.toString(),
                                    color = if (active) Color.Black else TextMain,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                }
            }
            HorizontalDivider(color = DividerColor)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Folder kerja", color = TextMuted, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                Text(
                    workDirPath,
                    color = TextMain,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    "Buka",
                    color = Lime,
                    fontSize = 14.sp,
                    modifier = Modifier.clickable { openWorkFolder(context, workDirPath) },
                )
            }
            HorizontalDivider(color = DividerColor)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Port server", color = TextMain, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                OutlinedTextField(
                    value = portText,
                    onValueChange = onPortTextChange,
                    modifier = Modifier.width(96.dp),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = TextMain),
                    colors = tokenFieldColors(),
                )
            }
            val portValue = portText.toIntOrNull()
            val portValid = portValue != null &&
                portValue in Settings.MIN_PORT..Settings.MAX_PORT
            Text(
                when {
                    !portValid ->
                        "Port harus ${Settings.MIN_PORT}-${Settings.MAX_PORT}. " +
                            "Default ${Settings.DEFAULT_PORT}."
                    serverRunning ->
                        "Berlaku saat Start berikutnya " +
                            "(sekarang jalan di 127.0.0.1:$activePort). " +
                            "Ingress tunnel harus menunjuk port yang sama."
                    else ->
                        "Server bind 127.0.0.1:$portValue. " +
                            "Ingress tunnel harus menunjuk port yang sama."
                },
                color = if (portValid) TextMuted else ErrorRed,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 10.dp),
            )
        }

        SectionLabel("Panel arahan")
        OverlayCard(overlayGranted = overlayGranted)

        SectionLabel("ADB wireless")
        AdbWirelessCard()

        SectionLabel("Keamanan")
        CardBox {
            SwitchRow(
                label = "Mode read-only",
                description = "Agen hanya bisa membaca. Exec, tulis file, " +
                    "input, install, dan tool pengubah keadaan lain ditolak.",
                checked = readOnly,
                onCheckedChange = onReadOnlyChange,
            )
            HorizontalDivider(color = DividerColor)
            SwitchRow(
                label = "Izinkan exec",
                description = "Perintah shell root (exec dan exec_bg).",
                checked = allowExec,
                onCheckedChange = onAllowExecChange,
            )
            HorizontalDivider(color = DividerColor)
            SwitchRow(
                label = "Izinkan input & ui_tap",
                description = "Tap, swipe, ketik, dan tap elemen by teks.",
                checked = allowInput,
                onCheckedChange = onAllowInputChange,
            )
            HorizontalDivider(color = DividerColor)
            SwitchRow(
                label = "Izinkan install_apk",
                description = "Install APK dari file di HP.",
                checked = allowInstall,
                onCheckedChange = onAllowInstallChange,
            )
            HorizontalDivider(color = DividerColor)
            SwitchRow(
                label = "Izinkan ADB",
                description = "Pair, connect, shell, transfer file, dan " +
                    "install ke HP lain lewat ADB wireless. Daftar " +
                    "perangkat tetap bisa dibaca saat mati.",
                checked = allowAdb,
                onCheckedChange = onAllowAdbChange,
            )
            Text(
                "Berlaku langsung tanpa restart server. Mode read-only " +
                    "paling ketat: selama aktif, toggle di atas tidak " +
                    "mengizinkan apa pun yang mengubah keadaan HP.",
                color = TextMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 10.dp),
            )
        }

        SectionLabel("Cadangan pengaturan")
        SettingsBackupCard(onSettingsImported = onSettingsImported)
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * Export/import pengaturan non-rahasia (v0.4.1) lewat SAF.
 * Export JSON: port, autostart, auto-stop, cek update, notifikasi
 * tunnel, wake lock, toggle keamanan. Token MCP/tunnel TIDAK ikut.
 * Import: file divalidasi dulu, dialog konfirmasi berisi ringkasan
 * perubahan, baru diterapkan; file tidak valid = error jelas dan
 * tidak ada setting yang berubah.
 */
@Composable
private fun SettingsBackupCard(onSettingsImported: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { Settings(context) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageError by remember { mutableStateOf(false) }
    var pendingImport by remember {
        mutableStateOf<SettingsBackup.Data?>(null)
    }
    var pendingChanges by remember { mutableStateOf<List<String>>(emptyList()) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val json = SettingsBackup.exportJson(settings)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException(
                        "file tujuan tidak bisa dibuka untuk ditulis"
                    )
                }
                messageError = false
                message = "Pengaturan diexport. Token tidak ikut di file ini."
            } catch (e: Exception) {
                messageError = true
                message = "Export gagal: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    val text = context.contentResolver
                        .openInputStream(uri)?.use { input ->
                            input.readBytes().toString(Charsets.UTF_8)
                        } ?: throw IllegalStateException(
                            "file tidak bisa dibuka untuk dibaca"
                        )
                    SettingsBackup.parse(text)
                }
                pendingChanges = SettingsBackup.changeSummary(
                    SettingsBackup.current(settings), data
                )
                pendingImport = data
                message = null
            } catch (e: Exception) {
                messageError = true
                message = "Import gagal: ${e.message} " +
                    "Tidak ada pengaturan yang berubah."
            } finally {
                busy = false
            }
        }
    }

    CardBox {
        Column(
            modifier = Modifier.padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Simpan pengaturan ke file JSON atau pulihkan dari " +
                    "file, misalnya saat pindah HP. Token MCP dan " +
                    "token tunnel tidak ikut export demi keamanan; " +
                    "isi ulang manual sesudah import.",
                color = TextMuted,
                fontSize = 12.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(modifier = Modifier.weight(1f)) {
                    UpdateOutlinedButton(
                        text = if (busy) "Memproses..." else "Export",
                        enabled = !busy,
                    ) {
                        exportLauncher.launch("devmcp-pengaturan.json")
                    }
                }
                Box(modifier = Modifier.weight(1f)) {
                    UpdateOutlinedButton(
                        text = if (busy) "Memproses..." else "Import",
                        enabled = !busy,
                    ) {
                        importLauncher.launch(arrayOf("*/*"))
                    }
                }
            }
            message?.let { text ->
                Text(
                    text,
                    color = if (messageError) ErrorRed else Lime,
                    fontSize = 12.sp,
                )
            }
        }
    }

    pendingImport?.let { data ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            containerColor = Surface,
            title = {
                Text(
                    "Terapkan pengaturan import?",
                    color = TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Text(
                    if (pendingChanges.isEmpty()) {
                        "Isi file sama persis dengan pengaturan " +
                            "sekarang; tidak ada yang berubah."
                    } else {
                        "Perubahan yang akan diterapkan:\n" +
                            pendingChanges.joinToString("\n") { change -> "- $change" } +
                            "\n\nPort berlaku saat Start berikutnya; " +
                            "toggle keamanan dan wake lock berlaku " +
                            "langsung. Token tidak berubah."
                    },
                    color = TextMuted,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    SettingsBackup.apply(settings, data)
                    DevMcpService.applyWakeLockSetting()
                    onSettingsImported()
                    pendingImport = null
                    messageError = false
                    message = "Pengaturan import diterapkan."
                    ServerState.log("pengaturan diimport dari file cadangan")
                }) {
                    Text("Terapkan", color = Lime, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingImport = null }) {
                    Text("Batal", color = TextMuted)
                }
            },
        )
    }
}

/**
 * Seksi ADB wireless (v0.6.1): form satu tombol "Pair & Sambung".
 *
 * Latar: form lama (v0.4.0-v0.6.0) menampilkan 4 field + dua port +
 * dua tombol (Pair dan Sambung) sekaligus tanpa urutan jelas. User
 * berhasil pairing HP tamu tapi connect tidak pernah terjadi karena
 * bingung langkah berikutnya, dan pemilik HP keburu pulang
 * (2026-12-17, "form lu bikin bingung").
 *
 * Sekarang HP target ditemukan otomatis lewat mDNS
 * (_adb-tls-pairing._tcp + _adb-tls-connect._tcp, pola
 * PairingDiscovery/ConnectDiscovery DrxTool yang terbukti): user
 * hanya mengetik kode 6 digit, satu tombol menjalankan pairing lalu
 * langsung menyambung memakai port connect hasil discovery
 * (fallback port manual/tersimpan, lalu menunggu discovery sebentar
 * sebelum menyerah). Field manual (host, port pairing, port
 * connect) disembunyikan di balik "Isi manual". Anti port basi
 * (data log DrxTool kejadian yang sama): discovery di sana
 * BEKERJA (connect 35263 + pairing 35971 ketemu) tetapi tombol
 * Pair tetap memakai port lama 36235 dan ECONNREFUSED tiga kali
 * sementara port pairing berganti 35403 lalu 42847 tiap dialog
 * dibuka ulang — aturan "prefill tidak menimpa ketikan user"
 * kalah oleh port ephemeral. Di sini deteksi segar SELALU
 * menimpa field dan target tombol (chooseAdbPairingTarget),
 * kartu deteksi menampilkan IP + port pairing + port connect +
 * waktu deteksi, layanan hilang menandai port lama basi +
 * membersihkan kode sesi lama + menonaktifkan tombol sampai
 * deteksi segar (atau field diganti port dialog baru), port
 * berubah saat kode diketik memunculkan pengingat kode mungkin
 * ikut ganti, tidak ada fallback loopback untuk host remote, dan
 * ECONNREFUSED diterjemahkan ke langkah berikutnya. Bila connect
 * gagal
 * sesudah pairing sukses, tombol menjadi "Coba sambung lagi" —
 * retry connect saja, tidak pairing ulang karena trust sudah
 * tersimpan. Perangkat yang sudah paired tapi belum terhubung
 * (mis. entri lama) punya tombol Sambung yang jelas di daftar.
 * Kode pairing tidak disimpan dan dibersihkan sesudah dicoba.
 */
@Composable
private fun AdbWirelessCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices by AdbWirelessManager.devices.collectAsStateWithLifecycle()

    // Discovery mDNS hanya selama kartu ini tampil di layar.
    val pairingDiscovery = remember(context) {
        AdbServiceDiscovery(context, "_adb-tls-pairing._tcp", "Pairing")
    }
    val connectDiscovery = remember(context) {
        AdbServiceDiscovery(context, "_adb-tls-connect._tcp", "ConnectDisc")
    }
    val discoveredPairing by pairingDiscovery.discovered
        .collectAsStateWithLifecycle()
    val discoveredConnect by connectDiscovery.discovered
        .collectAsStateWithLifecycle()
    DisposableEffect(pairingDiscovery, connectDiscovery) {
        pairingDiscovery.start()
        connectDiscovery.start()
        onDispose {
            pairingDiscovery.stop()
            connectDiscovery.stop()
        }
    }

    var pairingCode by remember { mutableStateOf("") }
    var manualOpen by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    var pairingPort by remember { mutableStateOf("") }
    var connectPort by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageError by remember { mutableStateOf(false) }
    // Pesan hasil operasi daftar perangkat ditampilkan dekat daftar,
    // pesan form dekat tombol utama — bukan terpisah jauh dari aksi.
    var messageNearDevices by remember { mutableStateOf(false) }
    // Host yang sudah berhasil di-pair tapi belum terhubung: tombol
    // utama menjadi "Coba sambung lagi" untuk host ini.
    var retryHost by remember { mutableStateOf<String?>(null) }
    // Anti port basi (kejadian 2026-12-17): deteksi pairing
    // sebelumnya + port deteksi yang layanannya sudah hilang.
    // Port pairing ephemeral, ganti tiap dialog dibuka ulang;
    // deteksi segar selalu menimpa field, deteksi hilang menandai
    // port lama basi dan menonaktifkan tombol sampai segar lagi.
    var previousPairing by remember {
        mutableStateOf<DiscoveredAdbService?>(null)
    }
    var stalePairingPort by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(context) {
        withContext(Dispatchers.IO) {
            AdbWirelessManager.init(context)
            AdbWirelessManager.devices()
        }
    }

    fun showMessage(text: String, error: Boolean, nearDevices: Boolean) {
        message = text
        messageError = error
        messageNearDevices = nearDevices
    }

    // Deteksi segar SELALU menimpa field host/port pairing — port
    // pairing ephemeral dan ganti tiap dialog dibuka ulang, jadi
    // ketikan lama tidak boleh menang (akar bug ECONNREFUSED
    // berulang 2026-12-17: discovery 35971/35403/42847, tombol
    // tetap memakai 36235 basi). Kode terikat sesi deteksi: port
    // berubah saat kode sudah diketik = ingatkan kode mungkin ikut
    // ganti; layanan hilang = kode sesi lama dibersihkan dan port
    // lama ditandai basi.
    LaunchedEffect(discoveredPairing) {
        val found = discoveredPairing
        val previous = previousPairing
        when {
            found != null -> {
                if (previous != null &&
                    (previous.port != found.port ||
                        !sameAdbHost(previous.host, found.host)) &&
                    pairingCode.isNotEmpty()
                ) {
                    AdbLog.i(
                        "ADB",
                        "Port pairing berubah ${previous.port} -> " +
                            "${found.port}, kode mungkin ikut ganti",
                    )
                    showMessage(
                        "Port pairing berubah jadi ${found.port} " +
                            "(dialog di HP satunya dibuka ulang). Kode " +
                            "6 digit mungkin ikut ganti — cocokkan lagi " +
                            "dengan layar HP itu sebelum tap Pair & " +
                            "Sambung.",
                        error = false,
                        nearDevices = false,
                    )
                }
                host = found.host
                pairingPort = found.port.toString()
                stalePairingPort = null
            }
            previous != null -> {
                stalePairingPort = previous.port
                pairingCode = ""
            }
        }
        previousPairing = found
    }
    LaunchedEffect(discoveredConnect) {
        val found = discoveredConnect
        if (found != null &&
            (host.isBlank() || sameAdbHost(found.host, host))
        ) {
            // Port connect juga bisa ganti saat Wireless debugging
            // dimatikan-dinyalakan; deteksi segar menimpa field.
            connectPort = found.port.toString()
        }
    }

    /** Port connect terbaik yang diketahui sekarang untuk [targetHost]. */
    fun knownConnectPort(targetHost: String): Int? =
        resolveAdbConnectPort(
            host = targetHost,
            discovered = connectDiscovery.discovered.value,
            // Port manual hanya untuk host yang sama dengan field
            // host — jangan memakai port HP lain dari field lama.
            manualPort = if (host.isBlank() ||
                sameAdbHost(host, targetHost)
            ) {
                connectPort.toIntOrNull()
            } else {
                null
            },
            savedPort = devices.firstOrNull {
                sameAdbHost(it.host, targetHost)
            }?.connectPort,
        )

    /** Sambungkan ke host yang sudah paired; dipakai tombol
     *  "Coba sambung lagi" dan tombol Sambung di daftar perangkat. */
    fun connectPaired(
        targetHost: String,
        nearDevices: Boolean,
        retry: Boolean = false,
    ) {
        if (busy) return
        val port = knownConnectPort(targetHost)
        if (port == null) {
            // Sudah pair, tinggal port connect yang belum ketemu:
            // buka form manual terisi host-nya dan arahkan user ke
            // satu-satunya field yang perlu diisi.
            retryHost = targetHost
            manualOpen = true
            host = targetHost
            showMessage(
                "$targetHost sudah pair, tinggal menyambung. Port " +
                    "connect belum ketemu otomatis — isi Port connect " +
                    "dari layar utama Wireless debugging HP satunya " +
                    "(bukan port pairing), lalu tap Coba sambung lagi. " +
                    "Tidak perlu pairing ulang.",
                error = false,
                nearDevices = false,
            )
            return
        }
        busy = true
        AdbLog.i(
            "ADB",
            (if (retry) "Retry connect" else "Connect") +
                " ditekan: $targetHost:$port",
        )
        showMessage(
            "Menyambungkan ke $targetHost:$port...",
            error = false,
            nearDevices = nearDevices,
        )
        scope.launch {
            try {
                val connected = withContext(Dispatchers.IO) {
                    AdbWirelessManager.connect(targetHost, port)
                }
                retryHost = null
                showMessage(
                    "Terhubung ke ${connected.serial}. Asisten sekarang " +
                        "bisa memakai tool adb_* ke HP itu.",
                    error = false,
                    nearDevices = nearDevices,
                )
            } catch (e: Exception) {
                retryHost = targetHost
                manualOpen = true
                host = targetHost
                if (connectPort.isBlank()) connectPort = port.toString()
                showMessage(
                    "Sambung ke $targetHost:$port gagal: " +
                        "${e.message ?: "tidak diketahui"}. Periksa " +
                        "Port connect di Isi manual, lalu tap Coba " +
                        "sambung lagi — tidak perlu pairing ulang.",
                    error = true,
                    nearDevices = false,
                )
            } finally {
                busy = false
            }
        }
    }

    /** Satu tombol: pairing, lalu langsung menyambung. */
    fun pairAndConnect() {
        if (busy) return
        // Deteksi segar selalu menang atas field manual lama;
        // manual hanya bila discovery belum menemukan apa-apa.
        // Tidak ada fallback loopback 127.0.0.1 untuk host remote —
        // itu hanya masuk akal pairing HP sendiri dan menggandakan
        // error membingungkan (kejadian 2026-12-17).
        val target = chooseAdbPairingTarget(
            discovered = pairingDiscovery.discovered.value,
            manualHost = host,
            manualPort = pairingPort.toIntOrNull(),
        ) ?: return
        if (!target.fromDiscovery &&
            isStaleAdbPairingPort(target.port, stalePairingPort)
        ) {
            AdbLog.e(
                "ADB",
                "Pair dibatalkan: port pairing ${target.port} basi " +
                    "(deteksi hilang), menunggu deteksi segar",
            )
            showMessage(
                "Port pairing ${target.port} sudah basi — dialog " +
                    "pairing di HP satunya tertutup atau portnya " +
                    "berubah. Buka lagi dialog Pair device with " +
                    "pairing code di HP itu dan tunggu deteksi segar.",
                error = true,
                nearDevices = false,
            )
            return
        }
        val targetHost = target.host
        val targetPairingPort = target.port
        val code = pairingCode
        busy = true
        // Kode 6 digit tidak pernah dicatat, hanya tujuan + sumber
        // port (deteksi segar vs manual).
        AdbLog.i(
            "ADB",
            "Pair & Sambung ditekan: $targetHost:$targetPairingPort (" +
                (if (target.fromDiscovery) {
                    "deteksi otomatis"
                } else {
                    "isi manual"
                }) + ")",
        )
        showMessage(
            "Pairing ke $targetHost:$targetPairingPort...",
            error = false,
            nearDevices = false,
        )
        scope.launch {
            try {
                try {
                    withContext(Dispatchers.IO) {
                        AdbWirelessManager.pair(
                            targetHost, targetPairingPort, code
                        )
                    }
                } catch (e: Exception) {
                    showMessage(
                        "Langkah pairing gagal: " +
                            "${e.message ?: "tidak diketahui"}",
                        error = true,
                        nearDevices = false,
                    )
                    return@launch
                }
                // Pairing sukses: trust tersimpan, langkah berikutnya
                // hanya connect — jangan pernah pairing ulang.
                var port = knownConnectPort(targetHost)
                if (port == null) {
                    showMessage(
                        "Pairing berhasil. Mencari port connect " +
                            "otomatis...",
                        error = false,
                        nearDevices = false,
                    )
                    val found = connectDiscovery.awaitFor(targetHost, 8_000)
                    port = found?.port ?: knownConnectPort(targetHost)
                }
                if (port == null) {
                    AdbLog.e(
                        "ADB",
                        "Port connect $targetHost tidak ketemu " +
                            "otomatis sesudah pairing, menunggu isi " +
                            "manual lalu retry connect",
                    )
                    retryHost = targetHost
                    manualOpen = true
                    host = targetHost
                    showMessage(
                        "Pairing ke $targetHost berhasil, tapi port " +
                            "connect belum ketemu otomatis. Isi Port " +
                            "connect dari layar utama Wireless debugging " +
                            "HP satunya di bawah, lalu tap Coba sambung " +
                            "lagi. Tidak perlu pairing ulang.",
                        error = false,
                        nearDevices = false,
                    )
                    return@launch
                }
                AdbLog.i(
                    "ADB",
                    "Auto-connect sesudah pairing: $targetHost:$port",
                )
                showMessage(
                    "Pairing berhasil. Menyambungkan ke " +
                        "$targetHost:$port...",
                    error = false,
                    nearDevices = false,
                )
                try {
                    val connected = withContext(Dispatchers.IO) {
                        AdbWirelessManager.connect(targetHost, port)
                    }
                    retryHost = null
                    showMessage(
                        "Terhubung ke ${connected.serial}. Asisten " +
                            "sekarang bisa memakai tool adb_* ke HP itu.",
                        error = false,
                        nearDevices = false,
                    )
                } catch (e: Exception) {
                    retryHost = targetHost
                    manualOpen = true
                    host = targetHost
                    connectPort = port.toString()
                    showMessage(
                        "Pairing ke $targetHost berhasil, tapi sambung " +
                            "ke $targetHost:$port gagal: " +
                            "${e.message ?: "tidak diketahui"}. " +
                            "Perbaiki Port connect di bawah, lalu tap " +
                            "Coba sambung lagi — tidak perlu pairing " +
                            "ulang.",
                        error = true,
                        nearDevices = false,
                    )
                }
            } finally {
                pairingCode = ""
                busy = false
            }
        }
    }

    fun disconnectDevice(device: AdbDevice) {
        if (busy) return
        busy = true
        showMessage(
            "Memutuskan ${device.serial}...",
            error = false,
            nearDevices = true,
        )
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    AdbWirelessManager.disconnect(serial = device.serial)
                }
                showMessage(
                    "Koneksi ke ${device.serial} diputuskan.",
                    error = false,
                    nearDevices = true,
                )
            } catch (e: Exception) {
                showMessage(
                    e.message ?: "Memutuskan koneksi gagal.",
                    error = true,
                    nearDevices = true,
                )
            } finally {
                busy = false
            }
        }
    }

    val pairingTarget = chooseAdbPairingTarget(
        discovered = discoveredPairing,
        manualHost = host,
        manualPort = pairingPort.toIntOrNull(),
    )
    // Tombol nonaktif bila satu-satunya target adalah port manual
    // basi (layanan deteksi hilang) sampai deteksi segar datang
    // atau user mengganti field dengan port dialog baru.
    val pairTargetReady = pairingTarget != null &&
        (pairingTarget.fromDiscovery ||
            (manualOpen &&
                !isStaleAdbPairingPort(
                    pairingTarget.port, stalePairingPort
                )))
    val mainButtonText = when {
        busy -> "Memproses..."
        retryHost != null -> "Coba sambung lagi"
        else -> "Pair & Sambung"
    }
    val mainButtonEnabled = !busy &&
        (retryHost != null || (pairTargetReady && pairingCode.length == 6))

    CardBox {
        Column(
            modifier = Modifier.padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Sambungkan DevMCP ke HP lain Android 11+ lewat " +
                    "Wireless debugging, supaya asisten bisa bekerja " +
                    "di HP itu lewat tool adb_*.",
                color = TextMuted,
                fontSize = 12.sp,
            )
            if (devices.isNotEmpty()) {
                devices.forEach { device ->
                    AdbDeviceRow(
                        device = device,
                        busy = busy,
                        onConnect = { connectPaired(device.host, true) },
                        onDisconnect = { disconnectDevice(device) },
                    )
                }
                if (messageNearDevices) {
                    message?.let { text ->
                        Text(
                            text,
                            color = if (messageError) ErrorRed else Lime,
                            fontSize = 12.sp,
                        )
                    }
                }
                HorizontalDivider(color = DividerColor)
            }
            Text(
                "1. Di HP satunya nyalakan Developer options > " +
                    "Wireless debugging, lalu tap \"Pair device with " +
                    "pairing code\".",
                color = TextMain,
                fontSize = 12.sp,
            )
            Text(
                "2. Tunggu HP-nya ketemu di bawah, lalu ketik kode " +
                    "6 digit dari HP itu.",
                color = TextMain,
                fontSize = 12.sp,
            )
            Text(
                "3. Tap Pair & Sambung — sesudah pairing, DevMCP " +
                    "menyambung sendiri.",
                color = TextMain,
                fontSize = 12.sp,
            )
            AdbDiscoveryStatus(
                pairing = discoveredPairing,
                connect = discoveredConnect,
                manualOpen = manualOpen,
                stalePairingPort = stalePairingPort,
            )
            AdbTextField(
                label = "Kode 6 digit dari HP satunya",
                value = pairingCode,
                onValueChange = {
                    pairingCode = it.filter { c -> c.isDigit() }.take(6)
                },
                keyboardType = KeyboardType.NumberPassword,
                password = true,
            )
            if (!messageNearDevices) {
                message?.let { text ->
                    Text(
                        text,
                        color = if (messageError) ErrorRed else Lime,
                        fontSize = 12.sp,
                    )
                }
            }
            Button(
                onClick = {
                    val retry = retryHost
                    if (retry != null) {
                        connectPaired(retry, false, retry = true)
                    } else {
                        pairAndConnect()
                    }
                },
                enabled = mainButtonEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Lime,
                    contentColor = Color.Black,
                ),
            ) {
                Text(
                    mainButtonText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (retryHost != null) {
                TextButton(
                    onClick = {
                        retryHost = null
                        message = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Batal, pair HP lain",
                        color = TextMuted,
                        fontSize = 13.sp,
                    )
                }
            }
            TextButton(
                onClick = { manualOpen = !manualOpen },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (manualOpen) {
                        "Pakai deteksi otomatis"
                    } else {
                        "Isi manual (kalau HP tidak ketemu otomatis)"
                    },
                    color = Lime,
                    fontSize = 13.sp,
                )
            }
            if (manualOpen) {
                Text(
                    "Cadangan bila deteksi otomatis gagal. Port " +
                        "pairing tampil di dialog \"Pair device with " +
                        "pairing code\"; port connect tampil di layar " +
                        "utama Wireless debugging — dua port itu " +
                        "memang beda.",
                    color = TextMuted,
                    fontSize = 12.sp,
                )
                AdbTextField(
                    label = "Host HP satunya (IP/hostname)",
                    value = host,
                    onValueChange = { host = it.trim() },
                    keyboardType = KeyboardType.Uri,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AdbTextField(
                        label = "Port pairing",
                        value = pairingPort,
                        onValueChange = {
                            pairingPort =
                                it.filter { c -> c.isDigit() }.take(5)
                        },
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f),
                    )
                    AdbTextField(
                        label = "Port connect",
                        value = connectPort,
                        onValueChange = {
                            connectPort =
                                it.filter { c -> c.isDigit() }.take(5)
                        },
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** Kartu perangkat terdeteksi / status pencarian HP target lewat
 *  mDNS, dekat langkah dan tombol. Menampilkan IP + port pairing +
 *  port connect + waktu deteksi supaya user bisa mencocokkan dengan
 *  layar HP satunya dan melihat deteksinya segar atau basi. */
@Composable
private fun AdbDiscoveryStatus(
    pairing: DiscoveredAdbService?,
    connect: DiscoveredAdbService?,
    manualOpen: Boolean,
    stalePairingPort: Int?,
) {
    val timeFormat = remember {
        SimpleDateFormat("HH.mm.ss", Locale("id", "ID"))
    }
    val text: String
    val color: Color
    when {
        pairing != null -> {
            val connectPart = if (connect != null &&
                sameAdbHost(connect.host, pairing.host)
            ) {
                "Port connect: ${connect.port}"
            } else {
                "Port connect: belum ketemu, dicari terus"
            }
            val detectedPart = if (pairing.detectedAtMs > 0) {
                "\nTerdeteksi pukul " +
                    timeFormat.format(Date(pairing.detectedAtMs)) +
                    " — cocokkan alamat dan port ini dengan layar " +
                    "HP satunya."
            } else {
                ""
            }
            text = "HP terdeteksi: ${pairing.host}" +
                "\nPort pairing: ${pairing.port} • $connectPart" +
                detectedPart
            color = Lime
        }
        stalePairingPort != null -> {
            text = "Dialog pairing di HP satunya tertutup atau " +
                "portnya berubah — deteksi lama (port " +
                "$stalePairingPort) sudah basi dan tidak dipakai. " +
                "Buka lagi dialog \"Pair device with pairing code\" " +
                "di HP itu; tombol Pair & Sambung aktif lagi " +
                "sesudah deteksi segar ketemu."
            color = WarningYellow
        }
        connect != null -> {
            text = "HP ketemu di jaringan: ${connect.host} " +
                "(port connect ${connect.port}). Tinggal buka dialog " +
                "\"Pair device with pairing code\" di HP itu supaya " +
                "bisa pairing."
            color = Lime
        }
        manualOpen -> {
            text = "Deteksi otomatis belum menemukan HP satunya. " +
                "Isi manual di bawah, atau buka dialog pairing di HP " +
                "itu dan tunggu sebentar."
            color = WarningYellow
        }
        else -> {
            text = "Mencari HP satunya di WiFi ini... Buka dialog " +
                "\"Pair device with pairing code\" di HP itu. Kalau " +
                "tidak ketemu juga, pakai Isi manual di bawah."
            color = TextMuted
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(SurfaceVariant, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(text, color = color, fontSize = 12.sp)
    }
}

@Composable
private fun AdbDeviceRow(
    device: AdbDevice,
    busy: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                device.serial,
                color = TextMain,
                fontSize = 14.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                device.status,
                color = if (device.connected) Lime else TextMuted,
                fontSize = 12.sp,
            )
            if (!device.connected && !device.lastError.isNullOrBlank()) {
                Text(
                    device.lastError,
                    color = ErrorRed,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        if (device.connected) {
            TextButton(onClick = onDisconnect, enabled = !busy) {
                Text("Putus", color = ErrorRed, fontSize = 13.sp)
            }
        } else {
            // Selalu "Sambung", termasuk yang sudah pair tapi port
            // connect belum diketahui: klik-nya membuka jalan yang
            // jelas (connect langsung bila port ketemu, atau form
            // manual terisi host + arahan satu field).
            TextButton(onClick = onConnect, enabled = !busy) {
                Text(
                    "Sambung",
                    color = Lime,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun AdbTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    keyboardType: KeyboardType,
    modifier: Modifier = Modifier.fillMaxWidth(),
    password: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        singleLine = true,
        label = { Text(label, fontSize = 11.sp) },
        visualTransformation = if (password) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        textStyle = androidx.compose.ui.text.TextStyle(
            fontSize = 13.sp,
            color = TextMain,
            fontFamily = FontFamily.Monospace,
        ),
        colors = tokenFieldColors(),
    )
}

/**
 * Seksi pembaruan aplikasi: versi terpasang, status, tombol
 * kontekstual (cek / download & install / install), progress
 * download, dan toggle cek otomatis saat Start.
 */
@Composable
private fun UpdateCard(
    installGranted: Boolean,
    autoCheckUpdate: Boolean,
    onAutoCheckUpdateChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val updateState by UpdateManager.state.collectAsStateWithLifecycle()
    val (statusText, statusColor) = when (val state = updateState) {
        UpdateState.Idle -> "Belum dicek" to TextMuted
        UpdateState.Checking -> "Mengecek..." to TextMuted
        is UpdateState.UpToDate -> "Sudah versi terbaru" to Lime
        is UpdateState.Available -> "Ada pembaruan v${state.version}" to Lime
        is UpdateState.Downloading -> "Mengunduh v${state.version}" to TextMain
        is UpdateState.ReadyToInstall -> "Siap diinstall v${state.version}" to Lime
        is UpdateState.Error -> "Gagal" to ErrorRed
    }
    CardBox {
        StatusRow("Versi terpasang", "v${BuildConfig.VERSION_NAME}")
        StatusRow("Status", statusText, statusColor)
        Column(
            modifier = Modifier.padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (val state = updateState) {
                UpdateState.Idle, is UpdateState.UpToDate -> {
                    UpdateOutlinedButton("Cek pembaruan") {
                        UpdateManager.check(silent = false)
                    }
                }
                UpdateState.Checking -> {
                    UpdateOutlinedButton("Mengecek...", enabled = false) {}
                }
                is UpdateState.Available -> {
                    Button(
                        onClick = { UpdateManager.downloadAndInstall(context) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Lime,
                            contentColor = Color.Black,
                        ),
                    ) {
                        Text(
                            "Download & install v${state.version}",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Text(
                        "Ukuran ${formatMb(state.sizeBytes)} · APK lama " +
                            "dibersihkan otomatis, tidak numpuk di Download",
                        color = Color(0xFF888888),
                        fontSize = 12.sp,
                    )
                }
                is UpdateState.Downloading -> {
                    val fraction = if (state.totalBytes > 0) {
                        (state.downloadedBytes.toFloat() / state.totalBytes)
                            .coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp),
                        color = Lime,
                        trackColor = Border,
                    )
                    Text(
                        "Mengunduh ${formatMb(state.downloadedBytes)} / " +
                            "${formatMb(state.totalBytes)} · APK lama " +
                            "dibersihkan otomatis",
                        color = Color(0xFF888888),
                        fontSize = 12.sp,
                    )
                }
                is UpdateState.ReadyToInstall -> {
                    if (installGranted) {
                        Button(
                            onClick = { UpdateManager.install(context) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Lime,
                                contentColor = Color.Black,
                            ),
                        ) {
                            Text(
                                "Install v${state.version}",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    } else {
                        Text(
                            "Pembaruan v${state.version} sudah terunduh, " +
                                "tapi DevMCP belum diizinkan menginstall " +
                                "aplikasi. Beri izinnya sekali, sesudah itu " +
                                "update berikutnya tinggal tekan tombol.",
                            color = TextMuted,
                            fontSize = 12.sp,
                        )
                        UpdateOutlinedButton("Beri izin install aplikasi") {
                            openInstallSettings(context)
                        }
                    }
                }
                is UpdateState.Error -> {
                    Text(state.message, color = ErrorRed, fontSize = 12.sp)
                    UpdateOutlinedButton("Cek lagi") {
                        UpdateManager.check(silent = false)
                    }
                }
            }
        }
        HorizontalDivider(color = DividerColor)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Cek pembaruan otomatis saat Start",
                color = TextMain,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f),
            )
            DevMcpSwitch(autoCheckUpdate, onAutoCheckUpdateChange)
        }
    }
}

@Composable
private fun UpdateOutlinedButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Lime),
        border = androidx.compose.foundation.BorderStroke(1.dp, Lime),
    ) {
        Text(text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

/** Buka pengaturan sistem izin install aplikasi untuk DevMCP. */
private fun openInstallSettings(context: Context) {
    try {
        context.startActivity(
            Intent(
                AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            )
        )
    } catch (e: Exception) {
        ServerState.log("gagal membuka setting izin install: ${e.message}")
        Toast.makeText(
            context,
            "Tidak bisa membuka pengaturan izin install",
            Toast.LENGTH_LONG,
        ).show()
    }
}

/** Format MB gaya Indonesia: 38,9 MB. */
private fun formatMb(bytes: Long): String =
    "%.1f MB".format(bytes / 1_000_000.0).replace('.', ',')

@Composable
private fun DevMcpSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.Black,
            checkedTrackColor = Lime,
            uncheckedThumbColor = TextMuted,
            uncheckedTrackColor = SurfaceVariant,
        ),
    )
}

/** Baris toggle berlabel + keterangan kecil (seksi Keamanan). */
@Composable
private fun SwitchRow(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = TextMain, fontSize = 14.sp)
            Text(description, color = TextMuted, fontSize = 12.sp)
        }
        Spacer(Modifier.width(10.dp))
        DevMcpSwitch(checked, onCheckedChange)
    }
}

@Composable
private fun TokenField(label: String, value: String, onValueChange: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(label, fontSize = 11.sp) },
        visualTransformation = if (visible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        trailingIcon = {
            TextButton(onClick = { visible = !visible }) {
                Text(if (visible) "Sembunyi" else "Lihat", color = Lime, fontSize = 12.sp)
            }
        },
        textStyle = androidx.compose.ui.text.TextStyle(
            fontSize = 13.sp,
            color = TextMain,
            fontFamily = FontFamily.Monospace,
        ),
        colors = tokenFieldColors(),
    )
}

@Composable
private fun tokenFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Lime,
    unfocusedBorderColor = Border,
    focusedLabelColor = Lime,
    unfocusedLabelColor = TextMuted,
    cursorColor = Lime,
    focusedContainerColor = Surface,
    unfocusedContainerColor = Surface,
    disabledContainerColor = Surface,
    disabledBorderColor = Border,
    disabledTextColor = TextMuted,
)


/**
 * Kartu panel arahan melayang (v0.6.0): status izin tampil di atas
 * aplikasi lain, tombol meminta izin ke pengaturan sistem, dan
 * tombol tampil/sembunyi panel. Asisten mengirim arahan + code ke
 * panel lewat tool MCP overlay; balasan user (Udah/Bingung/Error
 * atau teks bebas) masuk antrean yang dibaca asisten.
 */
@Composable
private fun OverlayCard(overlayGranted: Boolean) {
    val context = LocalContext.current
    val panelVisible by OverlayStore.visible.collectAsStateWithLifecycle()
    val panelMinimized by OverlayStore.minimized.collectAsStateWithLifecycle()
    CardBox {
        Column(
            modifier = Modifier.padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Panel di atas aplikasi lain",
                    color = TextMain,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    when {
                        !overlayGranted -> "IZIN BELUM AKTIF"
                        panelVisible && panelMinimized -> "GELEMBUNG"
                        panelVisible -> "TAMPIL"
                        else -> "IZIN AKTIF"
                    },
                    color = if (overlayGranted) Lime else WarningYellow,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                "Panel melayang berisi arahan asisten yang bisa " +
                    "digeser, diubah ukurannya dari pojok kanan bawah, " +
                    "diatur transparansinya, dan diminimize jadi " +
                    "gelembung. Ada tombol Salin code dan balasan " +
                    "cepat Udah/Bingung/Error. Posisi, ukuran, dan " +
                    "transparansi diingat terpisah untuk portrait " +
                    "dan landscape.",
                color = TextMuted,
                fontSize = 12.sp,
            )
            if (!overlayGranted) {
                Text(
                    "Aktifkan izinnya: ketuk tombol di bawah, pilih " +
                        "DevMCP di daftar, lalu nyalakan " +
                        "\"Tampilkan di atas aplikasi lain\". " +
                        "Sesudah itu kembali ke sini.",
                    color = TextMuted,
                    fontSize = 12.sp,
                )
                Button(
                    onClick = { openOverlaySettings(context) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Lime,
                        contentColor = Color.Black,
                    ),
                ) {
                    Text("Beri izin tampil di atas aplikasi lain", fontSize = 13.sp)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { OverlayService.show(context, expand = true) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Lime,
                            contentColor = Color.Black,
                        ),
                    ) {
                        Text(
                            if (panelVisible) "Buka panel" else "Tampilkan panel",
                            fontSize = 13.sp,
                        )
                    }
                    if (panelVisible) {
                        OutlinedButton(onClick = { OverlayService.hide() }) {
                            Text("Sembunyikan", color = TextMain, fontSize = 13.sp)
                        }
                    }
                }
                TextButton(onClick = { openOverlaySettings(context) }) {
                    Text("Atur izin di pengaturan sistem", color = Lime, fontSize = 12.sp)
                }
            }
        }
    }
}

/** Buka pengaturan sistem izin tampil di atas aplikasi lain. */
private fun openOverlaySettings(context: Context) {
    try {
        context.startActivity(
            Intent(
                AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
        )
    } catch (e: Exception) {
        try {
            context.startActivity(
                Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION)
            )
        } catch (e2: Exception) {
            ServerState.log("gagal membuka setting izin panel: ${e2.message}")
            Toast.makeText(
                context,
                "Buka Pengaturan > Aplikasi > DevMCP > Tampilkan di atas aplikasi lain",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}

@Composable
private fun StoragePermissionCard(onGrantClick: () -> Unit) {
    CardBox {
        Column(
            modifier = Modifier.padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "Folder kerja /sdcard/DevMCP",
                color = TextMain,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Beri izin akses semua file supaya hasil kerja agen (file, " +
                    "screencap, rekaman, log) tersimpan di /sdcard/DevMCP dan " +
                    "bisa dibuka dari file manager. Tanpa izin ini folder " +
                    "kerja fallback ke penyimpanan privat app.",
                color = TextMuted,
                fontSize = 12.sp,
            )
            TextButton(onClick = onGrantClick) {
                Text("Beri izin akses semua file", color = Lime, fontSize = 12.sp)
            }
        }
    }
}

/** True bila izin akses semua file (folder kerja /sdcard/DevMCP) diberikan. */
private fun isStorageGranted(): Boolean =
    Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

/** Buka pengaturan sistem "Akses semua file" untuk DevMCP. */
private fun openStorageSettings(context: Context) {
    try {
        context.startActivity(
            Intent(
                AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
        )
    } catch (e: Exception) {
        try {
            context.startActivity(
                Intent(AndroidSettings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            )
        } catch (e2: Exception) {
            ServerState.log("gagal membuka setting izin file: ${e2.message}")
        }
    }
}

/** Buka folder kerja di file manager lewat DocumentsProvider eksternal. */
private fun openWorkFolder(context: Context, path: String) {
    if (!path.startsWith("/sdcard/")) {
        Toast.makeText(
            context,
            "Folder kerja fallback di penyimpanan privat app, " +
                "tidak bisa dibuka file manager. Beri izin akses semua file dulu.",
            Toast.LENGTH_LONG,
        ).show()
        return
    }
    val relative = path.removePrefix("/sdcard/")
    val uri = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents",
        "primary:$relative",
    )
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "vnd.android.document/directory")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(
            context,
            "Tidak bisa membuka $path (folder belum dibuat? tekan Start dulu)",
            Toast.LENGTH_LONG,
        ).show()
    }
}

private fun formatUptime(ms: Long): String {
    val totalSec = maxOf(0L, ms / 1000)
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    val seconds = totalSec % 60
    return if (hours > 0) {
        "%dj %02dm %02dd".format(hours, minutes, seconds)
    } else if (minutes > 0) {
        "%dm %02dd".format(minutes, seconds)
    } else {
        "%dd".format(seconds)
    }
}
