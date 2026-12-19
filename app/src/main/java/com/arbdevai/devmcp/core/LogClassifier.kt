package com.arbdevai.devmcp.core

/** Kategori warna satu baris log UI (lihat mockup redesain v0.3.0). */
enum class LogKind { ERROR, WARNING, SUCCESS, COMMAND, CLOUDFLARED, INFO }

/**
 * Klasifikasi baris log untuk pewarnaan tab Log. Berlaku untuk semua
 * baris di buffer, termasuk baris lama sebelum tab dibuka, karena
 * klasifikasi dihitung dari teks baris saat digambar.
 *
 * Urutan cek penting: perintah > error > warning > sukses > info
 * cloudflared > info biasa. Contoh: baris "cloudflared: INF Registered
 * tunnel connection" harus lime (sukses) walau memuat INF, dan baris
 * WRN harus kuning walau berasal dari cloudflared.
 */
object LogClassifier {

    private val exitRegex = Regex("""exit\s+(-?\d+)""", RegexOption.IGNORE_CASE)

    private val errorWords = listOf(
        "gagal", "error", "ditolak", "tidak valid", "fatal", "exception",
    )
    private val warningWords = listOf(
        "wrn", "warning", "restart", "percobaan", "peringatan",
    )
    private val successWords = listOf(
        "tersambung", "jalan di", "registered", "diterima", "siap",
        "berhasil", "pembaruan tersedia",
    )

    fun classify(line: String): LogKind {
        // Buang stempel waktu "[HH:mm:ss] " di awal bila ada.
        val message = if (line.length > 11 && line[0] == '[' && line[9] == ']') {
            line.substring(11)
        } else {
            line
        }
        val lower = message.lowercase()

        if (message.startsWith("$")) return LogKind.COMMAND

        // Level ERR cloudflared ("... ERR ...") dan exit non-nol.
        if (" err " in lower || lower.contains("cloudflared:") && " err" in lower) {
            return LogKind.ERROR
        }
        exitRegex.find(lower)?.let { match ->
            val code = match.groupValues[1].toIntOrNull()
            if (code != null && code != 0) return LogKind.ERROR
        }
        if (errorWords.any { it in lower }) return LogKind.ERROR

        if (warningWords.any { it in lower }) return LogKind.WARNING

        // "tidak tersambung" / "belum siap" bukan sukses.
        val negated = "tidak " in lower || "belum " in lower
        if (!negated && successWords.any { it in lower }) return LogKind.SUCCESS

        if ("cloudflared:" in lower) return LogKind.CLOUDFLARED

        return LogKind.INFO
    }

    /** Filter chip "Error": error + warning. */
    fun isErrorOrWarning(line: String): Boolean =
        classify(line).let { it == LogKind.ERROR || it == LogKind.WARNING }

    /** Filter chip "Transfer" (v0.7.0): baris transfer biner. */
    fun isTransfer(line: String): Boolean =
        "transfer" in line.lowercase()

    /** Filter chip "Tunnel": baris soal tunnel / cloudflared. */
    fun isTunnel(line: String): Boolean {
        val lower = line.lowercase()
        return "tunnel" in lower || "cloudflared" in lower
    }
}
