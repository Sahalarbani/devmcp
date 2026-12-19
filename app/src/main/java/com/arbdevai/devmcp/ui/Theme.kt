package com.arbdevai.devmcp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Palet v0.7.0 dari referensi dashboard yang dipilih user
 * (2026-12-20): navy-ungu sangat gelap, kartu ungu tua, aksen
 * ungu terang + hijau online + biru + kuning.
 */
object Palette {
    val BgTop = Color(0xFF0D0B26)
    val BgBottom = Color(0xFF07061A)
    val CardTop = Color(0xFF171440)
    val CardBottom = Color(0xFF100E33)
    val CardBorder = Color(0xFF26215E)
    val Purple = Color(0xFF8B5CFF)
    val PurpleDeep = Color(0xFF6D28FF)
    val Green = Color(0xFF00E676)
    val Blue = Color(0xFF00B0FF)
    val Yellow = Color(0xFFFFB300)
    val Pink = Color(0xFFFF3B6B)
    val Red = Color(0xFFFF5A5A)
    val TextMain = Color(0xFFEEF0FF)
    val TextMuted = Color(0xFF9D98CF)
    val TextDim = Color(0xFF7F7AB0)
    val ChipBg = Color(0xFF1D1960)
    val Divider = Color(0xFF211D52)
    val LogBg = Color(0xFF0A0830)

    val bgBrush: Brush
        get() = Brush.verticalGradient(listOf(BgTop, BgBottom))

    /** Glow ungu radial samar di latar atas (referensi). */
    val glowBrush: Brush
        get() = Brush.radialGradient(
            colors = listOf(Color(0xFF3B1D8F).copy(alpha = 0.55f), Color.Transparent),
            radius = 900f,
        )
    val cardBrush: Brush
        get() = Brush.linearGradient(listOf(CardTop, CardBottom))

    /** Border kartu gradasi ungu halus (v0.7.2, tanpa garis aksen kasar). */
    val cardBorderBrush: Brush
        get() = Brush.linearGradient(
            listOf(
                Color(0xFF4A3FA3).copy(alpha = 0.85f),
                CardBorder,
                Color(0xFF1B1850),
            )
        )
}

/** Kartu ungu tua membulat gaya referensi. */
@Composable
fun DashCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = 14.dp,
                shape = RoundedCornerShape(20.dp),
                ambientColor = Color(0xFF6D28FF).copy(alpha = 0.35f),
                spotColor = Color(0xFF6D28FF).copy(alpha = 0.45f),
            )
            .clip(RoundedCornerShape(20.dp))
            .background(Palette.cardBrush)
            .border(1.dp, Palette.cardBorderBrush, RoundedCornerShape(20.dp))
            .padding(14.dp),
    ) {
        content()
    }
}

/** Chip ikon membulat berwarna. */
@Composable
fun IconChip(
    iconRes: Int,
    tint: Color,
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 34.dp,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Palette.ChipBg)
            .padding(7.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.material3.Icon(
            painter = androidx.compose.ui.res.painterResource(iconRes),
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .padding(0.dp)
                .then(Modifier),
        )
    }
}

fun formatBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> "%.1f GB".format(bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
    bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

fun formatSpeed(bps: Long): String = when {
    bps >= 1_048_576L -> "%.2f MB/s".format(bps / 1_048_576.0)
    bps >= 1024L -> "%.0f KB/s".format(bps / 1024.0)
    else -> "$bps B/s"
}

fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val d = totalSec / 86_400
    val h = (totalSec % 86_400) / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return when {
        d > 0 -> "${d}h ${h}j ${m}m"
        h > 0 -> "${h}j ${m}m"
        m > 0 -> "${m}m ${s}d"
        else -> "${s}d"
    }
}
