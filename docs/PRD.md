# PRD DevMCP

## Tujuan

Menggantikan DevBox MCP (Python di chroot DevBox + cloudflared + sshd +
script devmcp) dengan satu aplikasi Android standalone. HP user sudah
root, jadi server MCP bisa jalan native tanpa chroot: satu tap
Start/Stop, tidak tergantung aplikasi DevBox, lebih ringan.

## Keputusan final (user, 2026-12-12)

- Repo `Sahalarbani/devmcp` (public). Nama app DevMCP.
  Package `com.arbdevai.devmcp`. Versi awal v0.1.0 (versionCode 1).
- cloudflared dibundel di APK (binary arm64 resmi rilis
  cloudflare/cloudflared, `jniLibs/arm64-v8a/libcloudflared.so`,
  extractNativeLibs=true). Hanya arm64-v8a.
  Binary tidak di-commit ke repo: CI mengunduh versi terpin +
  verifikasi sha256, hasil akhirnya tetap terbundel di APK.
- PTY interaktif dibuang. sshd dibuang.
- UI dark OLED #000000 + volt lime #C6F135, compact dense teks kecil.
  Satu layar: status MCP + tunnel + umur proses + job, tombol
  Start/Stop besar, log live, setting token.
- Autostart boot: setting, default mati.
  Auto-stop timer: setting, default mati.
- Protokol + nama tool + skema argumen + format respons sama persis
  dengan `mcp_server.py` lama; klien `devbox-mcp.py` tanpa perubahan.
- Server hanya listen 127.0.0.1:24711 (default, bisa diganti di tab Pengaturan). `/mcp` wajib Bearer token.
  `/health` terbuka. Setiap respons `Connection: close`.
- `commands.log` format identik server lama.
- Token dimasukkan lewat UI, disimpan privat, tidak di-hardcode.
- minSdk 29. Foreground service tipe specialUse (Android 14).
  POST_NOTIFICATIONS + pengecualian battery optimization saat Start
  pertama. Cek root saat Start; su ditolak = error Indonesia jelas.
- Build hanya GitHub Actions. Keystore rilis konsisten sejak v0.1.0.
  Nama APK `DevMCP-vX.Y.Z.apk`.

## Pembagian kerja

- **Bagian 1**: repo + scaffold + CI; foreground service + server HTTP
  MCP inti (health, initialize, tools/list, tools/call, auth,
  Connection: close); root shell persisten end-marker; tool exec,
  exec_bg, job_status, job_kill, list_dir, tail_log, logcat;
  cloudflared terbundel + status tunnel; UI minimal rapi; CI hijau +
  APK terverifikasi.
- **Bagian 2**: tool file (read/write/chunk), screencap, input,
  ui_dump, app, screenrecord, install_apk, wake.
- **Bagian 3**: poles UI, in-app update bila perlu.

## Catatan kompatibilitas yang disadari

- `exec` sekarang jalan dengan `sh` Android (mksh) sebagai root, bukan
  `bash` Ubuntu sebagai user coder. Perintah khas Ubuntu (apt, path
  /home/coder) tidak berlaku lagi; path relatif tool file berbasis
  filesDir aplikasi.
- `serverInfo.name` / health `server` = `devmcp`, `version` = versi
  aplikasi. Struktur respons sama, nilai identitas mengikuti app baru.
- Health `tools` menghitung tool yang benar-benar terdaftar
  (Bagian 1 = 7).

## Panel arahan overlay (v0.6.0, disetujui user 2026-12-16)

Panel melayang bebas di atas aplikasi lain (target utama Roblox
Studio Lite) supaya asisten bisa memandu langkah demi langkah
tanpa user bolak-balik aplikasi: drag dari kepala panel, resize
tarik pojok kanan bawah (batas minimum), transparansi via slider
(default 80% pekat), minimize jadi gelembung kecil (tap membuka,
badge arahan baru), posisi/ukuran/transparansi diingat per
orientasi. Isi: teks arahan, tombol Salin code (sembunyi bila
tidak ada code), tombol cepat Udah/Bingung/Error, kolom balas
bebas + kirim. Asisten mengirim arahan+code dan membaca antrean
balasan lewat tool MCP `overlay` (show/hide/set_message/replies/
clear_replies/status, total 35 tool). Izin SYSTEM_ALERT_WINDOW
diaktifkan user manual di Pengaturan > Panel arahan.
