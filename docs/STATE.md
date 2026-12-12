# STATE DevMCP

## Status

- Bagian 1 dibangun 2026-12-12. Repo `Sahalarbani/devmcp`, v0.1.0.
- cloudflared terpin: 2026.12.0 arm64,
  sha256 `113022beb797eb4bb1fa4a32f451aac7ea013dbfad1a55ee22b59c424bf2d373`
  (37.846.263 byte, ELF aarch64 statis). CI mengunduh + verifikasi hash
  lalu membundel sebagai `libcloudflared.so`; binary tidak di-commit.
- Keystore rilis: `keystore/devmcp-release.keystore` (gitignored),
  kredensial di `~/.devmcp-release-signing.env` di VM Muse.
  Secret CI: KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD.
- Versi terbukti CI dari DrxTool: AGP 8.13.0, Kotlin 2.2.20,
  Compose BOM 2025.09.00, Gradle 8.13, compileSdk 36, targetSdk 34,
  minSdk 29.
- Minify/R8 mati di Bagian 1 (ukuran didominasi cloudflared).

## Belum terbukti (butuh tes HP user)

- Start service, prompt Magisk, server listen, tunnel tersambung.
- Tool exec/job/list_dir/tail_log/logcat dari klien devbox-mcp.py.
- Autostart boot, auto-stop, notifikasi Stop.

## Pola kegagalan CI

- Run 48986800165: `Process.pid()` unresolved — method itu tidak ada di
  android.jar (stub SDK), walau ada di JDK. PID proses anak harus dibaca
  dari shell itu sendiri (`echo $$` lewat marker/pidfile), bukan dari
  objek Process. Jangan pakai refleksi field `pid` (hidden API).
- Run 48987193810: packageRelease gagal signing "Given final block not
  properly padded" — keystore PKCS12 tidak mendukung password kunci
  berbeda dari password store; keytool diam-diam memakai password store.
  Secret KEY_PASSWORD harus sama dengan KEYSTORE_PASSWORD.
