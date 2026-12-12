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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.Settings
import com.arbdevai.devmcp.core.TunnelState
import com.arbdevai.devmcp.core.randomHex
import kotlinx.coroutines.delay

private val Lime = Color(0xFFC6F135)
private val BgBlack = Color(0xFF000000)
private val Surface = Color(0xFF121212)
private val SurfaceVariant = Color(0xFF1E1E1E)
private val Border = Color(0xFF2A2A2A)
private val TextMain = Color(0xFFE8E8E8)
private val TextMuted = Color(0xFF9E9E9E)
private val ErrorRed = Color(0xFFFF6B6B)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
    val clipboard = LocalClipboardManager.current
    val settings = remember { Settings(context) }
    val status by ServerState.status.collectAsStateWithLifecycle()
    val logLines by ServerState.logLines.collectAsStateWithLifecycle()

    var mcpToken by remember { mutableStateOf(settings.mcpToken) }
    var tunnelToken by remember { mutableStateOf(settings.tunnelToken) }
    var autostart by remember { mutableStateOf(settings.autostart) }
    var autoStop by remember { mutableStateOf(settings.autoStopEnabled) }
    var autoStopMinutes by remember { mutableStateOf(settings.autoStopMinutes.toString()) }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* service tetap jalan walau izin ditolak */ }

    // Izin akses semua file untuk folder kerja /sdcard/DevMCP; dibaca
    // ulang tiap UI resume (user baru balik dari pengaturan sistem).
    var storageGranted by remember { mutableStateOf(isStorageGranted()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                storageGranted = isStorageGranted()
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
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "DevMCP",
                    color = TextMain,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "v${BuildConfig.VERSION_NAME}",
                    color = TextMuted,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    if (status.running) "JALAN" else "MATI",
                    color = if (status.running) Lime else TextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            StatusCard(status)

            if (status.running) {
                OutlinedButton(
                    onClick = { DevMcpService.stop(context) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
                    border = androidx.compose.foundation.BorderStroke(1.dp, ErrorRed),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Stop", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = { onStart() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Lime,
                        contentColor = Color.Black,
                    ),
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Start", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }

            status.lastError?.let { error ->
                Text(error, color = ErrorRed, fontSize = 12.sp)
            }

            if (!storageGranted) {
                StoragePermissionCard(onGrantClick = { openStorageSettings(context) })
            }

            SettingsCard(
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
                    autoStopMinutes.toIntOrNull()?.let { value ->
                        settings.autoStopMinutes = value
                    }
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Log", color = TextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(logLines.joinToString("\n")))
                        Toast.makeText(context, "Log disalin", Toast.LENGTH_SHORT).show()
                    },
                    enabled = logLines.isNotEmpty(),
                ) {
                    Text("Salin log", color = Lime, fontSize = 12.sp)
                }
            }
            LogView(logLines, Modifier.weight(1f))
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

@Composable
private fun StoragePermissionCard(onGrantClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Surface, RoundedCornerShape(10.dp))
            .border(1.dp, Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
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
    val tunnelText = when (status.tunnelState) {
        TunnelState.TERSAMBUNG -> "tersambung (${status.tunnelConnections} koneksi)"
        TunnelState.MENYAMBUNG -> "menyambung..."
        TunnelState.ERROR -> "error"
        TunnelState.MATI -> "mati"
    }
    val rootText = when (status.rootOk) {
        true -> "terdeteksi"
        false -> "ditolak"
        null -> "belum dicek"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Surface, RoundedCornerShape(10.dp))
            .border(1.dp, Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        StatusRow("Server MCP", if (status.running) "jalan di 127.0.0.1:${Settings.PORT}" else "mati")
        StatusRow("Umur proses", uptime)
        StatusRow("Tunnel", tunnelText)
        StatusRow("Root", rootText)
        StatusRow("Job background", status.jobsRunning.toString())
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Folder kerja", color = TextMuted, fontSize = 12.sp, modifier = Modifier.width(120.dp))
            Text(
                status.workDirPath.ifEmpty { DevMcpService.WORK_DIR_PATH },
                color = TextMain,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    openWorkFolder(
                        context,
                        status.workDirPath.ifEmpty { DevMcpService.WORK_DIR_PATH },
                    )
                },
            ) {
                Text("Buka folder", color = Lime, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(label, color = TextMuted, fontSize = 12.sp, modifier = Modifier.width(120.dp))
        Text(value, color = TextMain, fontSize = 12.sp)
    }
}

@Composable
private fun SettingsCard(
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
) {
    val clipboard = LocalClipboardManager.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Surface, RoundedCornerShape(10.dp))
            .border(1.dp, Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Autostart setelah boot", color = TextMain, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Switch(
                checked = autostart,
                onCheckedChange = onAutostartChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.Black,
                    checkedTrackColor = Lime,
                    uncheckedThumbColor = TextMuted,
                    uncheckedTrackColor = SurfaceVariant,
                ),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Auto-stop", color = TextMain, fontSize = 13.sp)
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(
                value = autoStopMinutes,
                onValueChange = onAutoStopMinutesChange,
                modifier = Modifier.width(76.dp),
                singleLine = true,
                enabled = autoStop,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                suffix = { Text("mnt", fontSize = 11.sp, color = TextMuted) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = TextMain),
                colors = tokenFieldColors(),
            )
            Spacer(Modifier.weight(1f))
            Switch(
                checked = autoStop,
                onCheckedChange = onAutoStopChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.Black,
                    checkedTrackColor = Lime,
                    uncheckedThumbColor = TextMuted,
                    uncheckedTrackColor = SurfaceVariant,
                ),
            )
        }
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

@Composable
private fun LogView(lines: List<String>, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (lastVisible >= lines.size - 3) {
                listState.scrollToItem(lines.size - 1)
            }
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(Surface, RoundedCornerShape(10.dp))
            .border(1.dp, Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        if (lines.isEmpty()) {
            Text("Belum ada log. Tekan Start.", color = TextMuted, fontSize = 11.sp)
        } else {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(lines) { line ->
                    Text(
                        line,
                        color = TextMain,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 14.sp,
                    )
                }
            }
        }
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
