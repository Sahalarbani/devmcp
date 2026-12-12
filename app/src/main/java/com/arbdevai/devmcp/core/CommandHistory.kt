package com.arbdevai.devmcp.core

import java.io.File
import java.io.RandomAccessFile

/** Hasil satu entri riwayat perintah. */
enum class CommandResult { SUKSES, GAGAL, DITOLAK }

/** Satu entri terstruktur hasil parse commands.log (v0.4.1). */
data class CommandHistoryEntry(
    val time: String,
    val tool: String,
    val summary: String,
    val result: CommandResult,
)

/**
 * Parser riwayat perintah dari commands.log (v0.4.1) untuk chip
 * filter "Perintah" di tab Log. Format file (lihat CommandLog):
 * blok exec "[HH:MM:SS] $ <perintah>" + output + "[exit N]" + "---",
 * dan baris catatan "[HH:MM:SS] <catatan tool>".
 *
 * Nama tool disimpulkan dari awalan catatan yang memang ditulis
 * Tools/JobManager; baris yang tidak dikenal dilewati (bukan crash),
 * termasuk header "# devbox-mcp command log" dan output perintah.
 * Hasil: exit non-nol / kata gagal = GAGAL, penolakan gerbang
 * keamanan ("tool X tidak dijalankan") = DITOLAK, sisanya SUKSES.
 */
object CommandHistory {

    private val lineRe = Regex("""^\[(\d{2}:\d{2}:\d{2})\] (.*)$""")
    private val exitRe = Regex("""^\[exit (-?\d+)\]$""")
    private val rejectedRe =
        Regex("""^peringatan: tool (\S+) tidak dijalankan""")
    private val noteExitRe = Regex("""exit (-?\d+)""")

    /** Awalan catatan logNote -> nama tool. Urutan: spesifik dulu. */
    private val notePrefixes: List<Pair<String, String>> = listOf(
        "adb pair" to "adb_pair",
        "adb connect" to "adb_connect",
        "adb disconnect" to "adb_disconnect",
        "adb push" to "adb_push",
        "adb pull" to "adb_pull",
        "adb install" to "adb_install",
        "adb screencap" to "adb_screencap",
        "install_apk" to "install_apk",
        "screenrecord" to "screenrecord",
        "screencap" to "screencap",
        "ui_dump" to "ui_dump",
        "ui_find" to "ui_find",
        "ui_tap" to "ui_tap",
        "clipboard" to "clipboard",
        "archive" to "archive",
        "network" to "network",
        "process" to "process",
        "device" to "device",
        "input" to "input",
        "wake" to "wake",
        "app" to "app",
    )

    /**
     * Baca maks [max] entri terakhir dari [logFile], terbaru di atas.
     * Hanya ekor file (512 KB) yang dibaca supaya tab Log tetap
     * ringan walau commands.log besar (rotasi di 2 MB).
     */
    fun load(logFile: File, max: Int = 200): List<CommandHistoryEntry> {
        if (!logFile.isFile) return emptyList()
        val text = try {
            val length = logFile.length()
            val readBytes = minOf(length, TAIL_BYTES)
            val buffer = ByteArray(readBytes.toInt())
            RandomAccessFile(logFile, "r").use { raf ->
                raf.seek(length - readBytes)
                raf.readFully(buffer)
            }
            String(buffer, Charsets.UTF_8)
        } catch (e: Exception) {
            return emptyList()
        }
        return parse(text).takeLast(max).reversed()
    }

    /** Parse isi commands.log menjadi entri urut waktu (lama -> baru). */
    fun parse(text: String): List<CommandHistoryEntry> {
        val entries = mutableListOf<CommandHistoryEntry>()
        val lines = text.split("\n")
        var i = 0
        while (i < lines.size) {
            val match = lineRe.matchEntire(lines[i].trimEnd('\r'))
            if (match == null) {
                i++
                continue
            }
            val time = match.groupValues[1]
            val rest = match.groupValues[2]
            when {
                rest.startsWith("$ (bg ") -> {
                    // exec_bg: "$ (bg <jobId>) <perintah>"
                    val command = rest.substringAfter(") ", "")
                    entries += CommandHistoryEntry(
                        time = time,
                        tool = "exec_bg",
                        summary = summarize(command.ifEmpty { rest }),
                        result = CommandResult.SUKSES,
                    )
                    i++
                }
                rest.startsWith("$ ") -> {
                    // Blok exec/adb_shell sampai "[exit N]" + "---".
                    val command = rest.substring(2)
                    var exitCode: Int? = null
                    var j = i + 1
                    while (j < lines.size) {
                        val exitMatch =
                            exitRe.matchEntire(lines[j].trimEnd('\r'))
                        if (exitMatch != null) {
                            exitCode = exitMatch.groupValues[1].toIntOrNull()
                            j++
                            break
                        }
                        if (lineRe.matches(lines[j].trimEnd('\r'))) break
                        j++
                    }
                    // Lewati pemisah "---" bila ada.
                    if (j < lines.size && lines[j].trim() == "---") j++
                    val isAdbShell = command.startsWith("adb shell ")
                    entries += CommandHistoryEntry(
                        time = time,
                        tool = if (isAdbShell) "adb_shell" else "exec",
                        summary = summarize(command),
                        result = if (exitCode == null || exitCode == 0) {
                            CommandResult.SUKSES
                        } else {
                            CommandResult.GAGAL
                        },
                    )
                    i = j
                }
                else -> {
                    parseNote(time, rest)?.let { entries += it }
                    i++
                }
            }
        }
        return entries
    }

    private fun parseNote(time: String, note: String): CommandHistoryEntry? {
        rejectedRe.find(note)?.let { match ->
            return CommandHistoryEntry(
                time = time,
                tool = match.groupValues[1],
                summary = summarize(note),
                result = CommandResult.DITOLAK,
            )
        }
        val tool = notePrefixes.firstOrNull { (prefix, _) ->
            note == prefix || note.startsWith("$prefix ") ||
                note.startsWith("$prefix:") || note.startsWith("$prefix\t")
        }?.second ?: return null
        val lower = note.lowercase()
        val exitCode = noteExitRe.find(lower)?.groupValues?.get(1)?.toIntOrNull()
        val failed = (exitCode != null && exitCode != 0) ||
            "gagal" in lower || "tidak terbukti" in lower ||
            "dibatasi" in lower || "akses dibatasi" in lower
        return CommandHistoryEntry(
            time = time,
            tool = tool,
            summary = summarize(note),
            result = if (failed) CommandResult.GAGAL else CommandResult.SUKSES,
        )
    }

    private fun summarize(text: String): String {
        val oneLine = text.replace("\n", " ").trim()
        return if (oneLine.length > 120) {
            oneLine.substring(0, 120) + "..."
        } else {
            oneLine
        }
    }

    private const val TAIL_BYTES = 512L * 1024
}
