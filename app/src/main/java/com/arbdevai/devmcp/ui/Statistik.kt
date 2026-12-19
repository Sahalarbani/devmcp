package com.arbdevai.devmcp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.arbdevai.devmcp.R
import com.arbdevai.devmcp.core.ServerStatus
import com.arbdevai.devmcp.core.StatsStore
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Kelompok 35 tool + gerbangnya, untuk daftar di Statistik. */
private data class ToolGroup(val title: String, val tools: List<String>)

private val TOOL_GROUPS = listOf(
    ToolGroup(
        "File",
        listOf(
            "list_dir", "read_file", "write_file",
            "read_file_chunk", "write_file_chunk", "archive",
        ),
    ),
    ToolGroup(
        "Layar & Input",
        listOf(
            "screencap", "screenrecord", "input",
            "ui_dump", "ui_find", "ui_tap", "overlay",
        ),
    ),
    ToolGroup(
        "Sistem",
        listOf(
            "exec", "exec_bg", "job_status", "job_kill", "tail_log",
            "logcat", "app", "install_apk", "wake", "clipboard",
            "network", "process", "device",
        ),
    ),
    ToolGroup(
        "ADB Wireless",
        listOf(
            "adb_pair", "adb_connect", "adb_disconnect", "adb_devices",
            "adb_shell", "adb_push", "adb_pull", "adb_install",
            "adb_screencap",
        ),
    ),
)

/** Tool yang mengubah keadaan (ditolak mode read-only). */
private val MUTATING_TOOLS = setOf(
    "exec", "exec_bg", "job_kill", "write_file", "write_file_chunk",
    "input", "ui_tap", "install_apk", "archive",
    "adb_pair", "adb_connect", "adb_disconnect", "adb_shell",
    "adb_push", "adb_pull", "adb_install",
)

/**
 * Tab Statistik v0.7.0: perintah per jam, total/error hari ini,
 * tool teratas, transfer terakhir, daftar 35 tool + status gerbang.
 * Semua angka dari StatsStore (nyata, kosong bila belum ada data).
 */
@Composable
fun StatistikTab(
    status: ServerStatus,
    readOnly: Boolean,
    allowExec: Boolean,
    allowInput: Boolean,
    allowInstall: Boolean,
    allowAdb: Boolean,
) {
    val stats by StatsStore.snapshot.collectAsStateWithLifecycle()

    val nowHour = System.currentTimeMillis() / 3_600_000L
    val last24 = remember(stats) {
        (23 downTo 0).map { stats.hours[nowHour - it] }
    }
    val callsSeries = last24.map { (it?.calls ?: 0).toFloat() }
    val errorsToday = remember(stats) {
        val cal = Calendar.getInstance()
        val dayStartHour = (System.currentTimeMillis() -
            (cal.get(Calendar.HOUR_OF_DAY) * 3_600_000L)) / 3_600_000L
        stats.hours.values
            .filter { it.hourEpoch >= dayStartHour }
            .sumOf { it.errors }
    }
    val topTools = remember(stats) {
        stats.toolCountsToday.entries.sortedByDescending { it.value }.take(5)
    }

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        // Perintah per jam.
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
                    "Perintah Tool per Jam",
                    color = Palette.TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                StatNumber(status.toolCallsToday.toString(), "hari ini", Palette.Purple)
                StatNumber(
                    errorsToday.toString(), "error hari ini",
                    if (errorsToday > 0) Palette.Red else Palette.Green,
                )
                StatNumber(
                    formatDuration(stats.uptimeTodayMs), "jalan hari ini",
                    Palette.Blue,
                )
            }
            Spacer(Modifier.height(10.dp))
            if (callsSeries.all { it == 0f }) {
                Text(
                    "Belum ada perintah tercatat. Grafik terisi sesudah " +
                        "agen menjalankan tool.",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 14.dp),
                )
            } else {
                BarChartVico(
                    values = callsSeries,
                    color = Palette.Purple,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(84.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                ) {
                    Text("24 jam lalu", color = Palette.TextDim, fontSize = 10.5.sp)
                    Spacer(Modifier.weight(1f))
                    Text("sekarang", color = Palette.TextDim, fontSize = 10.5.sp)
                }
            }
            if (topTools.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = Palette.Divider)
                Text(
                    "Tool teratas hari ini",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 9.dp, bottom = 4.dp),
                )
                topTools.forEach { (name, count) ->
                    Row(
                        modifier = Modifier.padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            name,
                            color = Palette.Blue,
                            fontSize = 12.5.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "$count×",
                            color = Palette.TextMain,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }

        // Transfer terakhir.
        DashCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.ic_network),
                    contentDescription = null,
                    tint = Palette.Yellow,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Transfer Terakhir",
                    color = Palette.TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "↓${formatBytes(stats.totalDownToday)} " +
                        "↑${formatBytes(stats.totalUpToday)} hari ini",
                    color = Palette.TextMuted,
                    fontSize = 11.5.sp,
                )
            }
            Spacer(Modifier.height(6.dp))
            if (stats.transfers.isEmpty()) {
                Text(
                    "Belum ada transfer biner tercatat.",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                )
            } else {
                val timeFormat = SimpleDateFormat("HH:mm", Locale.US)
                stats.transfers.forEachIndexed { index, t ->
                    if (index > 0) HorizontalDivider(color = Palette.Divider)
                    Row(
                        modifier = Modifier.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.ChipBg),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (t.download) "↓" else "↑",
                                color = if (t.download) Palette.Blue else Palette.Purple,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Spacer(Modifier.width(11.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                t.name,
                                color = Palette.TextMain,
                                fontSize = 13.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${formatBytes(t.bytes)} · " +
                                    "${"%.1f".format(t.durationMs / 1000.0)} detik · " +
                                    timeFormat.format(Date(t.timeMs)),
                                color = Palette.TextMuted,
                                fontSize = 11.5.sp,
                            )
                        }
                        Text(
                            formatSpeed(t.speedBps),
                            color = if (t.download) Palette.Blue else Palette.Purple,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }

        // Daftar tool + gerbang.
        DashCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.ic_cube),
                    contentDescription = null,
                    tint = Palette.Purple,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Tool (35)",
                    color = Palette.TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                if (readOnly) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xFF3D2E06))
                            .border(1.dp, Palette.Yellow, RoundedCornerShape(999.dp))
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                    ) {
                        Text(
                            "READ-ONLY",
                            color = Palette.Yellow,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            TOOL_GROUPS.forEach { group ->
                Text(
                    group.title.uppercase(),
                    color = Palette.TextDim,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
                )
                group.tools.forEach { name ->
                    val gate = gateLabel(
                        name, readOnly, allowExec, allowInput, allowInstall, allowAdb
                    )
                    Row(
                        modifier = Modifier.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .background(gate.second, CircleShape),
                        )
                        Spacer(Modifier.width(9.dp))
                        Text(
                            name,
                            color = Palette.TextMain,
                            fontSize = 12.5.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f),
                        )
                        val count = stats.toolCountsToday[name] ?: 0
                        if (count > 0) {
                            Text(
                                "$count×  ",
                                color = Palette.TextDim,
                                fontSize = 11.5.sp,
                            )
                        }
                        Text(gate.first, color = gate.second, fontSize = 11.5.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun StatNumber(value: String, label: String, color: Color) {
    Column {
        Text(
            value,
            color = color,
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(label, color = Palette.TextMuted, fontSize = 11.sp)
    }
}

/** Label + warna gerbang satu tool dari setting terkini. */
private fun gateLabel(
    name: String,
    readOnly: Boolean,
    allowExec: Boolean,
    allowInput: Boolean,
    allowInstall: Boolean,
    allowAdb: Boolean,
): Pair<String, Color> {
    if (readOnly && name in MUTATING_TOOLS) {
        return "ditolak read-only" to Palette.Yellow
    }
    val toggleOff = when {
        name == "exec" || name == "exec_bg" -> !allowExec
        name == "input" || name == "ui_tap" -> !allowInput
        name == "install_apk" -> !allowInstall
        name.startsWith("adb_") && name != "adb_devices" &&
            name != "adb_screencap" -> !allowAdb
        else -> false
    }
    return if (toggleOff) "toggle mati" to Palette.Red
    else "terbuka" to Palette.Green
}
