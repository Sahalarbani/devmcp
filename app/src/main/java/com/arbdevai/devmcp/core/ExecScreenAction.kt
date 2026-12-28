package com.arbdevai.devmcp.core

/**
 * Deteksi perintah layar di dalam exec/exec_bg mentah (v0.7.5).
 * Agen sering memakai exec berisi `input tap`, `am start`,
 * `screencap`, dll; tanpa deteksi ini indikator kendali layar
 * bocor di jalur exec dan user tetap bingung layar dipakai atau
 * tidak (keluhan user 2026-12-28).
 *
 * Fungsi murni atas string command supaya bisa di-unit-test.
 * Batas deteksi string (diakui, bukan disembunyikan): perintah
 * yang dibangun dinamis (variabel, eval, script file yang isinya
 * perintah layar, base64) tidak terdeteksi. Sebaliknya perintah
 * baca yang hanya MENYEBUT kata layar (echo, grep, cat) tidak
 * menyalakan indikator karena yang dicek adalah perintah pertama
 * tiap segmen shell, bukan substring di mana pun.
 */
data class ExecScreenAction(
    /** Label pill, mis. "Tap", "Buka aplikasi", "Screenshot". */
    val label: String,
    /** Koordinat ripple bila terparse (tap/swipe). */
    val rippleX: Int? = null,
    val rippleY: Int? = null,
    val rippleX2: Int? = null,
    val rippleY2: Int? = null,
    val swipeDurationMs: Int = 300,
    /** Command mengubah setting rotasi layar (wajib di-log). */
    val rotationChange: Boolean = false,
    /** Command mengambil screenshot (indikator disembunyikan). */
    val screencap: Boolean = false,
    /** Command merekam layar (pill sembunyi, notif status bar). */
    val screenrecord: Boolean = false,
    /** --time-limit rekaman dalam detik, bila terparse. */
    val recordDurationSec: Int? = null,
)

/**
 * Klasifikasi satu command shell. Null = kerja latar belakang.
 * Bila beberapa segmen layar ditemukan, label + ripple dari
 * segmen layar pertama, flag rotation/screencap dari segmen mana
 * pun.
 */
fun classifyExecCommand(command: String): ExecScreenAction? {
    var first: ExecScreenAction? = null
    var rotation = false
    var screencap = false
    var screenrecord = false
    var recordDurationSec: Int? = null
    for (segment in splitShellSegments(command)) {
        val action = classifySegment(segment) ?: continue
        if (first == null) first = action
        if (action.rotationChange) rotation = true
        if (action.screencap) screencap = true
        if (action.screenrecord) {
            screenrecord = true
            if (recordDurationSec == null) {
                recordDurationSec = action.recordDurationSec
            }
        }
    }
    val base = first ?: return null
    return base.copy(
        rotationChange = rotation,
        screencap = screencap,
        screenrecord = screenrecord,
        recordDurationSec = recordDurationSec,
    )
}

private fun classifySegment(segment: String): ExecScreenAction? {
    val tokens = shellTokens(segment)
    if (tokens.isEmpty()) return null
    var i = 0
    // Lewati penugasan env di depan: FOO=bar input tap ...
    while (i < tokens.size && ENV_ASSIGN.matches(tokens[i])) i++
    if (i >= tokens.size) return null
    val cmd = basename(tokens[i])
    val args = tokens.drop(i + 1)
    return when (cmd) {
        // sh -c 'input tap 1 2' / su -c '...' : rekursi ke isi.
        "sh", "bash", "su" -> {
            val cIndex = args.indexOf("-c")
            if (cIndex >= 0 && cIndex + 1 < args.size) {
                classifyExecCommand(args[cIndex + 1])
            } else {
                null
            }
        }
        "input" -> inputAction(args)
        "cmd" -> when (args.firstOrNull()) {
            "input" -> inputAction(args.drop(1))
            "activity" -> activityAction(args.drop(1))
            else -> null
        }
        "am" -> activityAction(args)
        "monkey" -> if (args.any {
                it.contains("android.intent.category.LAUNCHER") ||
                    it == "-p"
            }
        ) {
            ExecScreenAction("Buka aplikasi")
        } else {
            null
        }
        "screencap" -> ExecScreenAction("Screenshot", screencap = true)
        "screenrecord" -> ExecScreenAction(
            label = "Rekam layar",
            screenrecord = true,
            recordDurationSec = parseTimeLimit(args),
        )
        "uiautomator" -> if (args.firstOrNull() == "dump") {
            ExecScreenAction("Lihat layar")
        } else {
            null
        }
        "settings" -> if (args.size >= 4 &&
            args[0] == "put" && args[1] == "system" &&
            args[2] in ROTATION_KEYS
        ) {
            ExecScreenAction("Ubah rotasi", rotationChange = true)
        } else {
            null
        }
        "wm" -> if (args.size >= 2 && args[0] == "user-rotation") {
            ExecScreenAction("Ubah rotasi", rotationChange = true)
        } else {
            null
        }
        else -> null
    }
}

private fun inputAction(args: List<String>): ExecScreenAction? =
    when (args.firstOrNull()) {
        "tap" -> ExecScreenAction(
            label = "Tap",
            rippleX = args.getOrNull(1)?.toIntOrNull(),
            rippleY = args.getOrNull(2)?.toIntOrNull(),
        )
        "swipe", "draganddrop" -> ExecScreenAction(
            label = "Geser",
            rippleX = args.getOrNull(1)?.toIntOrNull(),
            rippleY = args.getOrNull(2)?.toIntOrNull(),
            rippleX2 = args.getOrNull(3)?.toIntOrNull(),
            rippleY2 = args.getOrNull(4)?.toIntOrNull(),
            swipeDurationMs = args.getOrNull(5)?.toIntOrNull() ?: 300,
        )
        "keyevent" -> ExecScreenAction("Tombol")
        "text" -> ExecScreenAction("Ketik")
        else -> null
    }

/** --time-limit N atau --time-limit=N dari argumen screenrecord. */
private fun parseTimeLimit(args: List<String>): Int? {
    for ((index, arg) in args.withIndex()) {
        if (arg == "--time-limit") {
            return args.getOrNull(index + 1)?.toIntOrNull()
        }
        if (arg.startsWith("--time-limit=")) {
            return arg.substringAfter('=').toIntOrNull()
        }
    }
    return null
}

private fun activityAction(args: List<String>): ExecScreenAction? =
    when (args.firstOrNull()) {
        "start", "start-activity" -> ExecScreenAction("Buka aplikasi")
        else -> null
    }

private val ROTATION_KEYS = setOf(
    "accelerometer_rotation", "user_rotation"
)

private val ENV_ASSIGN = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*", RegexOption.DOT_MATCHES_ALL)

private fun basename(token: String): String =
    token.substringAfterLast('/')

/**
 * Pecah command jadi segmen per pemisah shell (; & | newline,
 * termasuk && dan ||) di luar kutip. Kurung subshell dibuang.
 */
internal fun splitShellSegments(command: String): List<String> {
    val segments = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    var i = 0
    while (i < command.length) {
        val c = command[i]
        when {
            quote != null -> {
                current.append(c)
                if (c == quote) quote = null
                i++
            }
            c == '\'' || c == '"' -> {
                quote = c
                current.append(c)
                i++
            }
            c == '\\' && i + 1 < command.length -> {
                current.append(c).append(command[i + 1])
                i += 2
            }
            c == ';' || c == '\n' || c == '(' || c == ')' -> {
                segments.add(current.toString())
                current.clear()
                i++
            }
            c == '&' || c == '|' -> {
                segments.add(current.toString())
                current.clear()
                // && / || dihitung satu pemisah.
                i += if (i + 1 < command.length && command[i + 1] == c) 2 else 1
            }
            else -> {
                current.append(c)
                i++
            }
        }
    }
    segments.add(current.toString())
    return segments.map { it.trim() }.filter { it.isNotEmpty() }
}

/** Token shell sederhana: hormati kutip tunggal/ganda + escape. */
internal fun shellTokens(segment: String): List<String> {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    var hasToken = false
    var i = 0
    while (i < segment.length) {
        val c = segment[i]
        when {
            quote != null -> {
                if (c == quote) {
                    quote = null
                } else {
                    current.append(c)
                }
                i++
            }
            c == '\'' || c == '"' -> {
                quote = c
                hasToken = true
                i++
            }
            c == '\\' && i + 1 < segment.length -> {
                current.append(segment[i + 1])
                hasToken = true
                i += 2
            }
            c.isWhitespace() -> {
                if (hasToken || current.isNotEmpty()) {
                    tokens.add(current.toString())
                    current.clear()
                    hasToken = false
                }
                i++
            }
            else -> {
                current.append(c)
                hasToken = true
                i++
            }
        }
    }
    if (hasToken || current.isNotEmpty()) tokens.add(current.toString())
    return tokens
}

/** Snapshot setting rotasi layar di awal sesi kendali. */
data class RotationSnapshot(
    val accelerometerRotation: Int,
    val userRotation: Int,
) {
    fun describe(): String =
        "accelerometer_rotation=$accelerometerRotation, " +
            "user_rotation=$userRotation"
}

/**
 * Keputusan restore rotasi di akhir sesi layar (murni, diuji):
 * kembalikan hanya bila snapshot ada, nilai berubah selama sesi,
 * dan user tidak sedang mengambil alih (jeda pill).
 */
fun rotationRestoreNeeded(
    initial: RotationSnapshot?,
    current: RotationSnapshot?,
    userPaused: Boolean,
): Boolean =
    initial != null && current != null &&
        initial != current && !userPaused
