package com.arbdevai.devmcp.ui

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.arbdevai.devmcp.BuildConfig
import com.arbdevai.devmcp.R
import com.arbdevai.devmcp.core.LogClassifier
import com.arbdevai.devmcp.core.LogKind
import com.arbdevai.devmcp.core.ServerState
import com.arbdevai.devmcp.core.ServerStatus
import com.arbdevai.devmcp.core.Settings
import com.arbdevai.devmcp.core.StatsStore
import com.arbdevai.devmcp.core.TunnelState
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Info perangkat nyata untuk ring gauge + meta hero. */
private data class DeviceInfo(
    val ramUsed: Long = 0,
    val ramTotal: Long = 0,
    val storageUsed: Long = 0,
    val storageTotal: Long = 0,
    val batteryLevel: Int? = null,
    val batteryCharging: Boolean = false,
    val batteryTempC: Float? = null,
)

private fun readDeviceInfo(context: Context): DeviceInfo {
    val am = context.getSystemService(ActivityManager::class.java)
    val mem = ActivityManager.MemoryInfo()
    am?.getMemoryInfo(mem)
    val stat = StatFs(Environment.getDataDirectory().path)
    val storageTotal = stat.blockCountLong * stat.blockSizeLong
    val storageFree = stat.availableBlocksLong * stat.blockSizeLong
    val battery = context.registerReceiver(
        null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    )
    val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
    return DeviceInfo(
        ramUsed = mem.totalMem - mem.availMem,
        ramTotal = mem.totalMem,
        storageUsed = storageTotal - storageFree,
        storageTotal = storageTotal,
        batteryLevel = if (level >= 0 && scale > 0) level * 100 / scale else null,
        batteryCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL,
        batteryTempC = if (temp > 0) temp / 10f else null,
    )
}

private enum class NetRange(val label: String, val hours: Int) {
    H1("1j", 1), H6("6j", 6), H12("12j", 12), H24("24j", 24)
}

/**
 * Dashboard v0.7.0 mengikuti referensi user: header, hero tunnel,
 * ring gauge 2x2, chart network, status layanan, log terakhir.
 * Refresh 1x/detik hanya selama tab ini tampil.
 */
@Composable
fun DashboardTab(
    status: ServerStatus,
    readOnly: Boolean,
    overlayGranted: Boolean,
    logErrorBadge: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenLog: () -> Unit,
) {
    val context = LocalContext.current
    val stats by StatsStore.snapshot.collectAsStateWithLifecycle()
    val logLines by ServerState.logLines.collectAsStateWithLifecycle()
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var device by remember { mutableStateOf(readDeviceInfo(context)) }
    var refreshTick by remember { mutableLongStateOf(0L) }
    var netRange by remember { mutableStateOf(NetRange.H1) }

    // Riwayat sparkline ring (di memori selama dashboard dibuka).
    var ramHistory by remember { mutableStateOf<List<Float>>(emptyList()) }
    var storageHistory by remember { mutableStateOf<List<Float>>(emptyList()) }
    var batteryHistory by remember { mutableStateOf<List<Float>>(emptyList()) }

    LaunchedEffect(refreshTick) {
        device = readDeviceInfo(context)
    }
    LaunchedEffect(Unit) {
        var tick = 0
        while (true) {
            nowMs = System.currentTimeMillis()
            if (tick % 5 == 0) {
                val d = readDeviceInfo(context)
                device = d
                if (d.ramTotal > 0) {
                    ramHistory = (ramHistory + d.ramUsed.toFloat() / d.ramTotal)
                        .takeLast(24)
                }
                if (d.storageTotal > 0) {
                    storageHistory =
                        (storageHistory + d.storageUsed.toFloat() / d.storageTotal)
                            .takeLast(24)
                }
                d.batteryLevel?.let { level ->
                    batteryHistory = (batteryHistory + level / 100f).takeLast(24)
                }
            }
            tick++
            delay(1000)
        }
    }

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        // Header: logo + judul + aksi refresh/lonceng.
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Logo hasil generate (server 3D ungu di atas awan).
            Image(
                painter = painterResource(R.drawable.logo_server),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .border(1.dp, Palette.CardBorder, RoundedCornerShape(15.dp)),
            )
            Spacer(Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "DevMCP",
                    color = Palette.TextMain,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Kontrol HP & Tunnel",
                    color = Color(0xFFB9B4E8),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Status server dan performa real-time",
                    color = Palette.TextDim,
                    fontSize = 11.5.sp,
                )
            }
            HeaderAction(R.drawable.ic_refresh, badge = false) {
                refreshTick = System.currentTimeMillis()
            }
            Spacer(Modifier.width(8.dp))
            HeaderAction(R.drawable.ic_bell, badge = logErrorBadge, onClick = onOpenLog)
        }

        if (readOnly) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF3D2E06))
                    .border(1.dp, Palette.Yellow, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    tint = Palette.Yellow,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        "READ-ONLY AKTIF",
                        color = Palette.Yellow,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Agen hanya bisa membaca. Matikan di Pengaturan > Keamanan.",
                        color = Palette.TextMain,
                        fontSize = 11.5.sp,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = true,
            enter = fadeIn() + slideInVertically { it / 4 },
        ) {
            HeroCard(status, stats.uptimeTodayMs, nowMs)
        }

        // Start/Stop pill gradasi menyatu bahasa visual v0.7.2
        // (keluhan user: outline merah datar tidak nyambung desain).
        val running = status.running
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
                .shadow(
                    elevation = 16.dp,
                    shape = RoundedCornerShape(999.dp),
                    ambientColor = (if (running) Palette.Pink else Palette.PurpleDeep)
                        .copy(alpha = 0.45f),
                    spotColor = (if (running) Palette.Pink else Palette.PurpleDeep)
                        .copy(alpha = 0.55f),
                )
                .clip(RoundedCornerShape(999.dp))
                .background(
                    Brush.linearGradient(
                        if (running) {
                            listOf(Color(0xFF8F1038), Color(0xFFD81B60), Color(0xFFFF5A7A))
                        } else {
                            listOf(Palette.PurpleDeep, Palette.Purple, Color(0xFF00C853))
                        }
                    )
                )
                .border(
                    1.dp,
                    Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = 0.35f),
                            Color.White.copy(alpha = 0.05f),
                        )
                    ),
                    RoundedCornerShape(999.dp),
                )
                .clickable { if (running) onStop() else onStart() },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.22f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (running) Icons.Filled.Close else Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(19.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                if (running) "Stop server" else "Start server",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.3.sp,
            )
        }
        status.lastError?.let { error ->
            Text(error, color = Palette.Red, fontSize = 12.sp)
        }

        // Empat ring gauge 2x2.
        val lastSample = stats.samples.lastOrNull()
        val netDown = lastSample?.downBps ?: 0
        val netUp = lastSample?.upBps ?: 0
        val netPeak = maxOf(stats.peakDownTodayBps, stats.peakUpTodayBps, 1)
        Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            GaugeCard(
                modifier = Modifier.weight(1f),
                fraction = if (device.ramTotal > 0) {
                    device.ramUsed.toFloat() / device.ramTotal
                } else 0f,
                color = Palette.Blue,
                track = Color(0xFF1D2A5E),
                iconRes = R.drawable.ic_ram,
                label = "RAM",
                value = "${formatBytes(device.ramUsed)} / ${formatBytes(device.ramTotal)}",
                history = ramHistory,
            )
            GaugeCard(
                modifier = Modifier.weight(1f),
                fraction = if (device.storageTotal > 0) {
                    device.storageUsed.toFloat() / device.storageTotal
                } else 0f,
                color = Palette.Purple,
                track = Color(0xFF2A1A5E),
                iconRes = R.drawable.ic_storage,
                label = "Storage",
                value = "${formatBytes(device.storageUsed)} / ${formatBytes(device.storageTotal)}",
                history = storageHistory,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            val battery = device.batteryLevel ?: status.batteryLevel
            GaugeCard(
                modifier = Modifier.weight(1f),
                fraction = (battery ?: 0) / 100f,
                color = if (status.batteryWarning) Palette.Yellow else Palette.Green,
                track = Color(0xFF0D3D2A),
                iconRes = R.drawable.ic_battery,
                label = "Baterai",
                value = buildString {
                    append(if (device.batteryCharging) "Dicas" else "Tidak dicas")
                    device.batteryTempC?.let { append(" · ${"%.0f".format(it)}°C") }
                    if (status.batteryWarning) append(" · rendah")
                },
                centerText = battery?.let { "$it%" } ?: "-",
                history = batteryHistory,
            )
            GaugeCard(
                modifier = Modifier.weight(1f),
                fraction = maxOf(netDown, netUp).toFloat() / netPeak,
                color = Palette.Yellow,
                track = Color(0xFF4D380D),
                iconRes = R.drawable.ic_network,
                label = "Network",
                value = "↓ ${formatSpeed(netDown)}\n↑ ${formatSpeed(netUp)}",
                centerText = formatSpeed(maxOf(netDown, netUp))
                    .replace(" MB/s", "M").replace(" KB/s", "K")
                    .replace(" B/s", "B"),
                history = stats.samples.takeLast(24).map { it.downBps.toFloat() },
            )
        }

        // Chart aktivitas network dengan tab rentang nyata.
        DashCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.ic_nav_stats),
                    contentDescription = null,
                    tint = Palette.Purple,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Aktivitas Network",
                    color = Palette.TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xFF12103A))
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    NetRange.entries.forEach { range ->
                        val active = range == netRange
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    if (active) Palette.PurpleDeep else Color.Transparent
                                )
                                .clickable { netRange = range }
                                .padding(horizontal = 11.dp, vertical = 5.dp),
                        ) {
                            Text(
                                range.label,
                                color = if (active) Color.White else Palette.TextMuted,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            val (downSeries, upSeries) = remember(netRange, stats) {
                if (netRange == NetRange.H1) {
                    stats.samples.map { it.downBps.toFloat() } to
                        stats.samples.map { it.upBps.toFloat() }
                } else {
                    val nowHour = System.currentTimeMillis() / 3_600_000L
                    val hours = (netRange.hours - 1 downTo 0).map { nowHour - it }
                    hours.map { (stats.hours[it]?.peakDownBps ?: 0).toFloat() } to
                        hours.map { (stats.hours[it]?.peakUpBps ?: 0).toFloat() }
                }
            }
            if (downSeries.size < 2 && upSeries.size < 2) {
                Text(
                    "Belum ada data throughput. Data terkumpul tiap 5 detik " +
                        "selama server jalan dan ada transfer.",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 18.dp),
                )
            } else {
                AreaChartVico(
                    down = downSeries,
                    up = upSeries,
                    downColor = Palette.Blue,
                    upColor = Palette.Purple,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(92.dp),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                LegendDot(Palette.Blue, "Download")
                Spacer(Modifier.width(18.dp))
                LegendDot(Palette.Purple, "Upload")
                Spacer(Modifier.width(18.dp))
                Text(
                    "Hari ini ↓${formatBytes(stats.totalDownToday)} " +
                        "↑${formatBytes(stats.totalUpToday)}",
                    color = Palette.TextMuted,
                    fontSize = 11.5.sp,
                )
            }
        }

        // Status layanan.
        val servicesOnline = listOf(
            status.running,
            status.tunnelState == TunnelState.TERSAMBUNG,
            overlayGranted,
        ).count { it }
        DashCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.ic_nav_settings),
                    contentDescription = null,
                    tint = Palette.Purple,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Status Layanan",
                    color = Palette.TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xFF063D24))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        "$servicesOnline / 3 Online",
                        color = Palette.Green,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            ServiceRow(
                R.drawable.ic_cube, "MCP Server",
                running = status.running,
                statusText = if (status.running) "Running" else "Mati",
                info = "35 tool",
            )
            HorizontalDivider(color = Palette.Divider)
            ServiceRow(
                R.drawable.ic_cloud, "Cloudflare Tunnel",
                running = status.tunnelState == TunnelState.TERSAMBUNG,
                statusText = when (status.tunnelState) {
                    TunnelState.TERSAMBUNG -> "Running"
                    TunnelState.MENYAMBUNG -> "Menyambung"
                    TunnelState.ERROR -> "Error"
                    TunnelState.MATI -> "Mati"
                },
                info = "${status.tunnelConnections} koneksi",
            )
            HorizontalDivider(color = Palette.Divider)
            ServiceRow(
                R.drawable.ic_overlay, "Panel Overlay",
                running = overlayGranted,
                statusText = if (overlayGranted) "Siap" else "Izin belum",
                info = if (overlayGranted) "izin aktif" else "atur di Pengaturan",
            )
            if (status.jobs.isNotEmpty()) {
                HorizontalDivider(color = Palette.Divider)
                Text(
                    "Job background: ${status.jobsRunning} jalan " +
                        "dari ${status.jobs.size} terakhir",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 9.dp),
                )
            }
        }

        // Log terakhir.
        DashCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.ic_nav_log),
                    contentDescription = null,
                    tint = Palette.Purple,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Log Terakhir",
                    color = Palette.TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "Lihat Semua →",
                    color = Palette.Purple,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable { onOpenLog() },
                )
            }
            Spacer(Modifier.height(6.dp))
            val recent = logLines.takeLast(4).reversed()
            if (recent.isEmpty()) {
                Text(
                    "Belum ada log. Tekan Start server.",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                )
            } else {
                recent.forEach { line -> RecentLogRow(line) }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun HeaderAction(iconRes: Int, badge: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(Color(0xFF1A1740))
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = Palette.TextMain,
            modifier = Modifier.size(19.dp),
        )
        if (badge) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(7.dp)
                    .size(8.dp)
                    .background(Palette.Pink, CircleShape),
            )
        }
    }
}

@Composable
private fun HeroCard(status: ServerStatus, uptimeTodayMs: Long, nowMs: Long) {
    val connected = status.tunnelState == TunnelState.TERSAMBUNG
    val protocol = Settings.tunnelProtocolLabel(status.tunnelProtocol)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(
                elevation = 16.dp,
                shape = RoundedCornerShape(20.dp),
                ambientColor = Color(0xFF6D28FF).copy(alpha = 0.35f),
                spotColor = Color(0xFF6D28FF).copy(alpha = 0.45f),
            )
            .clip(RoundedCornerShape(20.dp))
            .background(Palette.cardBrush)
            .border(1.dp, Palette.cardBorderBrush, RoundedCornerShape(20.dp)),
    ) {
        // v0.7.2: tanpa garis aksen hijau kasar (keluhan user);
        // status cukup pill + glow samar + border gradasi ungu.
        Column(modifier = Modifier.padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier
                            .shadow(
                                elevation = if (connected) 10.dp else 0.dp,
                                shape = RoundedCornerShape(999.dp),
                                ambientColor = Palette.Green.copy(alpha = 0.45f),
                                spotColor = Palette.Green.copy(alpha = 0.55f),
                            )
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (connected) Color(0xFF063D24) else Color(0xFF2A2752)
                            )
                            .padding(horizontal = 11.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(
                                    if (connected) Palette.Green else Palette.TextDim,
                                    CircleShape,
                                ),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            when (status.tunnelState) {
                                TunnelState.TERSAMBUNG -> "Tunnel Online"
                                TunnelState.MENYAMBUNG -> "Tunnel Menyambung"
                                TunnelState.ERROR -> "Tunnel Error"
                                TunnelState.MATI -> "Tunnel Mati"
                            },
                            color = if (connected) Palette.Green else Palette.TextMuted,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Text(
                        "${status.tunnelConnections} koneksi",
                        color = Palette.TextMain,
                        fontSize = 33.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    val tunnelUptime = if (status.tunnelConnectedSinceMs > 0) {
                        formatDuration(nowMs - status.tunnelConnectedSinceMs)
                    } else {
                        "-"
                    }
                    Text(
                        "$protocol · nyambung $tunnelUptime · " +
                            "hari ini jalan ${formatDuration(uptimeTodayMs)}",
                        color = Palette.TextMuted,
                        fontSize = 12.5.sp,
                    )
                    Text(
                        if (status.running) {
                            "Server 127.0.0.1:${status.port} · root " +
                                when (status.rootOk) {
                                    true -> "terdeteksi"
                                    false -> "ditolak"
                                    null -> "belum dicek"
                                }
                        } else {
                            "Server mati"
                        },
                        color = Palette.TextDim,
                        fontSize = 11.5.sp,
                    )
                }
                // Ilustrasi server 3D hasil generate + centang hijau.
                Box(contentAlignment = Alignment.BottomEnd) {
                    Image(
                        painter = painterResource(R.drawable.hero_server),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(112.dp)
                            .clip(RoundedCornerShape(18.dp)),
                    )
                    if (connected) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .border(3.dp, Color(0xFF100E33), CircleShape)
                                .background(Palette.Green, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "✓",
                                color = Color(0xFF04331A),
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = Palette.Divider)
            Row(modifier = Modifier.padding(top = 11.dp)) {
                MetaColumn(
                    Modifier.weight(1f),
                    "Android ${Build.VERSION.RELEASE}",
                    Build.MODEL ?: "-",
                )
                MetaColumn(
                    Modifier.weight(1f),
                    chipsetLabel(),
                    "arm64",
                    divider = true,
                )
                MetaColumn(
                    Modifier.weight(1f),
                    "v${BuildConfig.VERSION_NAME}",
                    "35 tool aktif",
                    divider = true,
                )
            }
        }
    }
}

/**
 * Nama chipset manusiawi. SOC_MODEL di LineageOS Redmi 9C terbaca
 * "unknown", jadi baca properti platform dan petakan; jangan
 * pernah menampilkan "unknown" bila platform mentah tersedia.
 */
private fun chipsetLabel(): String {
    fun prop(name: String): String = try {
        val cls = Class.forName("android.os.SystemProperties")
        (cls.getMethod("get", String::class.java, String::class.java)
            .invoke(null, name, "") as? String)?.trim().orEmpty()
    } catch (_: Exception) {
        ""
    }
    val candidates = listOf(
        if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else "",
        prop("ro.soc.model"),
        prop("ro.board.platform"),
        Build.HARDWARE.orEmpty(),
        Build.BOARD.orEmpty(),
    ).map { it.trim() }.filter {
        it.isNotEmpty() && !it.equals("unknown", ignoreCase = true)
    }
    val raw = candidates.firstOrNull() ?: return "arm64"
    val key = raw.lowercase().replace(" ", "").replace("-", "")
    return when {
        key.contains("mt6765") || key.contains("helio g35".replace(" ", "")) -> "Helio G35"
        key.contains("mt6762") -> "Helio P22"
        key.contains("mt6768") -> "Helio G85"
        key.contains("mt6785") -> "Helio G90T"
        key.contains("mt6833") -> "Dimensity 700"
        key.contains("mt6877") -> "Dimensity 900"
        key.contains("mt6893") -> "Dimensity 1200"
        key.contains("sm6225") -> "Snapdragon 680"
        key.contains("sm6125") -> "Snapdragon 665"
        key.contains("sm8150") -> "Snapdragon 855"
        key.contains("sm8250") -> "Snapdragon 865"
        key.contains("sm8350") -> "Snapdragon 888"
        key.contains("sm8450") -> "Snapdragon 8 Gen 1"
        key.contains("sm8550") -> "Snapdragon 8 Gen 2"
        key.contains("sm8650") -> "Snapdragon 8 Gen 3"
        else -> raw
    }
}

@Composable
private fun MetaColumn(
    modifier: Modifier,
    title: String,
    subtitle: String,
    divider: Boolean = false,
) {
    Row(modifier = modifier) {
        if (divider) {
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(34.dp)
                    .background(Palette.Divider),
            )
            Spacer(Modifier.width(12.dp))
        }
        Column {
            Text(
                title,
                color = Palette.TextMain,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(subtitle, color = Palette.TextMuted, fontSize = 11.5.sp, maxLines = 1)
        }
    }
}

@Composable
private fun GaugeCard(
    modifier: Modifier,
    fraction: Float,
    color: Color,
    track: Color,
    iconRes: Int,
    label: String,
    value: String,
    history: List<Float>,
    centerText: String = "${(fraction.coerceIn(0f, 1f) * 100).toInt()}%",
) {
    DashCard(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RingGauge(
                fraction = fraction,
                color = color,
                trackColor = track,
                iconRes = iconRes,
                centerText = centerText,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    label,
                    color = Palette.TextMain,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(value, color = Palette.TextMuted, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                SparklineVico(
                    values = history,
                    color = color,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp)
                        .padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(color, CircleShape),
        )
        Spacer(Modifier.width(5.dp))
        Text(label, color = Palette.TextMuted, fontSize = 11.5.sp)
    }
}

@Composable
private fun ServiceRow(
    iconRes: Int,
    name: String,
    running: Boolean,
    statusText: String,
    info: String,
) {
    Row(
        modifier = Modifier.padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Palette.ChipBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = Palette.Purple,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(11.dp))
        Text(
            name,
            color = Palette.TextMain,
            fontSize = 14.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            "● $statusText",
            color = if (running) Palette.Green else Palette.TextDim,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.width(10.dp))
        Text(info, color = Palette.TextDim, fontSize = 12.sp)
        Text("  ›", color = Palette.TextDim, fontSize = 14.sp)
    }
}

@Composable
private fun RecentLogRow(line: String) {
    val kind = LogClassifier.classify(line)
    val dot = when (kind) {
        LogKind.ERROR -> Palette.Red
        LogKind.WARNING -> Palette.Yellow
        LogKind.SUCCESS -> Palette.Green
        LogKind.COMMAND -> Palette.Blue
        else -> Palette.TextDim
    }
    val time = if (line.length > 10 && line[0] == '[') line.substring(1, 9) else ""
    val message = if (line.length > 11 && line[0] == '[') line.substring(11) else line
    Row(
        modifier = Modifier.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(dot, CircleShape),
        )
        Spacer(Modifier.width(9.dp))
        Text(time, color = Palette.TextDim, fontSize = 11.5.sp)
        Spacer(Modifier.width(9.dp))
        Text(
            message,
            color = Color(0xFFCFCCF2),
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
