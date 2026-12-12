package com.arbdevai.devmcp.core

import org.json.JSONObject
import java.util.Base64

/**
 * Normalisasi + validasi token dari tempelan user.
 *
 * Latar: v0.2.2 di HP user berhenti dengan "Provided Tunnel token is
 * not valid" (exit 255, restart loop 5x). Jalur token di code bersih
 * (UI simpan tiap perubahan, trim di Settings dan TunnelManager,
 * writeText verbatim ke token-file) dan di v0.2.1 field terbukti
 * berisi token yang benar, jadi isi field berubah di antara tes —
 * kemungkinan user rotate token lalu tempelan token barunya tidak
 * utuh atau mengandung teks ekstra (mis. perintah install utuh dari
 * dashboard Cloudflare). App menyembuhkan dan mendiagnosis ini
 * sendiri:
 *  - normalisasi membuang semua whitespace dan mengekstrak substring
 *    token dari tempelan kotor;
 *  - validasi format lokal (base64 -> JSON {a,t,s}) sebelum
 *    cloudflared dijalankan, dengan pesan Indonesia yang jelas;
 *  - log diagnosis tersamar (panjang + 4 awal + 4 akhir) supaya
 *    tempelan terpotong terlihat tanpa membocorkan token.
 */
object TokenNormalizer {
    /**
     * Token tunnel Cloudflare adalah base64 JSON {"a":...,"t":...,
     * "s":...}, selalu diawali "eyJ" (base64 dari '{"a'). Kelas
     * karakter mencakup base64 standar (+/=) dan url-safe (-_)
     * supaya token utuh terekstrak dari tempelan perintah install
     * sekalipun. Panjang token asli sekitar 180-200 karakter;
     * ambang 100 sesudah eyJ menolak potongan pendek yang kebetulan
     * diawali eyJ.
     */
    private val tokenPattern = Regex("""eyJ[A-Za-z0-9+/=_-]{100,}""")

    /**
     * Bersihkan tempelan token tunnel: buang semua whitespace di mana
     * pun (token terpotong newline hasil copy dari terminal yang wrap
     * menyatu lagi), lalu ekstrak substring token bila teksnya
     * mengandung teks ekstra seperti perintah install utuh dari
     * dashboard. Tanpa substring token, hasil buang-whitespace
     * dikembalikan apa adanya — validasi yang menilai.
     */
    fun normalizeTunnelToken(raw: String): String {
        val compact = raw.filter { !it.isWhitespace() }
        val match = tokenPattern.findAll(compact).maxByOrNull { it.value.length }
        return match?.value ?: compact
    }

    /** Token MCP tidak pernah mengandung whitespace sah; buang semuanya. */
    fun normalizeMcpToken(raw: String): String =
        raw.filter { !it.isWhitespace() }

    /** Token tunnel valid bila base64-decode menjadi JSON dengan a/t/s terisi. */
    fun isValidTunnelToken(token: String): Boolean {
        val json = decodeBase64Json(token) ?: return false
        return listOf("a", "t", "s").all { key -> json.optString(key).isNotEmpty() }
    }

    private fun decodeBase64Json(token: String): JSONObject? {
        // Padding sering hilang saat copy; lengkapi sebelum decode.
        val padded = token + "=".repeat((4 - token.length % 4) % 4)
        // Coba alfabet standar lalu url-safe; token bisa memakai salah satu.
        for (decoder in listOf(Base64.getDecoder(), Base64.getUrlDecoder())) {
            try {
                val text = String(decoder.decode(padded), Charsets.UTF_8)
                return JSONObject(text)
            } catch (e: Exception) {
                // coba decoder berikutnya
            }
        }
        return null
    }

    /**
     * Ringkasan tersamar untuk log: panjang + 4 karakter pertama +
     * 4 terakhir. Cukup untuk membuktikan token utuh / terpotong,
     * tidak membocorkan token. Token pendek hanya panjangnya.
     */
    fun mask(token: String): String =
        if (token.length >= 12) {
            "${token.length} karakter, ${token.take(4)}...${token.takeLast(4)}"
        } else {
            "${token.length} karakter"
        }
}
