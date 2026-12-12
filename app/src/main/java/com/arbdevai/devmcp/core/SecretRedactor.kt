package com.arbdevai.devmcp.core

/**
 * Redaksi secret dari semua baris log sebelum ditampilkan/disimpan.
 *
 * Kenapa perlu: help cloudflared mencetak nilai default flag --token
 * yang berasal dari environment TUNNEL_TOKEN, sehingga token tunnel
 * pernah bocor ke log app (v0.2.1, terlihat di log HP user
 * 2026-12-12). Token sekarang diteruskan lewat --token-file (lihat
 * TunnelManager), dan sebagai lapis kedua setiap baris log melewati
 * redaksi ini:
 *  - nilai token MCP / token tunnel yang sedang terkonfigurasi
 *    (didaftarkan service saat Start) diganti "***";
 *  - pola mirip JWT (eyJ... panjang) diganti "***" walau bukan token
 *    yang terdaftar.
 */
object SecretRedactor {
    @Volatile
    private var secrets: List<String> = emptyList()

    private val jwtPattern = Regex("""eyJ[A-Za-z0-9_-]{20,}(?:\.[A-Za-z0-9_-]+){0,2}""")

    /** Daftarkan nilai secret yang harus diredaksi. Aditif, aman dipanggil berulang. */
    fun register(vararg values: String) {
        secrets = (secrets + values.map { it.trim() })
            .filter { it.length >= MIN_SECRET_LENGTH }
            .distinct()
    }

    fun redact(text: String): String {
        var out = text
        for (secret in secrets) {
            if (out.contains(secret)) out = out.replace(secret, "***")
        }
        return jwtPattern.replace(out, "***")
    }

    private const val MIN_SECRET_LENGTH = 8
}
