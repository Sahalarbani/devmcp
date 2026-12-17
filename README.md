# DevMCP

Server MCP standalone untuk Android (root), pengganti DevBox MCP yang
sebelumnya jalan sebagai Python di chroot DevBox. Protokol, nama tool,
skema argumen, dan format respons sama persis dengan server lama, jadi
klien `devbox-mcp.py` tetap jalan tanpa perubahan.

## Cara kerja

- Foreground service menjalankan server HTTP MCP di `127.0.0.1:24711 (default, bisa diganti di tab Pengaturan)`.
  Server tidak pernah listen di jaringan lokal.
- `cloudflared` terbundel di dalam APK (`jniLibs/arm64-v8a/libcloudflared.so`)
  dan mengekspos server lewat Cloudflare Tunnel.
- `POST /mcp` wajib `Authorization: Bearer <token MCP>`.
  `GET /health` terbuka (status, version, jumlah tool, info perangkat).
- Setiap respons memakai header `Connection: close` (fix desync 501
  cloudflared yang terbukti di server lama).
- Semua perintah tool jalan sebagai root lewat satu shell `su` persisten.
- `commands.log` ditulis di `files/devbox-mcp/logs/commands.log` dengan
  format identik server lama.

## Setting di aplikasi

- **Token MCP** (wajib): token yang sama dengan yang dipakai klien.
- **Token tunnel Cloudflare**: kosong berarti server hanya lokal.
- **Autostart setelah boot**: default mati.
- **Auto-stop**: default mati; bila aktif server mati sendiri setelah
  durasi yang ditentukan.

Token hanya disimpan privat di aplikasi dan tidak pernah masuk repo.

## Tool

Total 35 tool (v0.6.1): shell/job (`exec`, `exec_bg`, `job_status`,
`job_kill`, `logcat`), file (`list_dir`, `tail_log`, `read_file`,
`write_file`, `read_file_chunk`, `write_file_chunk`, `archive`),
layar/UI (`screencap`, `screenrecord`, `input`, `ui_dump`,
`ui_find`, `ui_tap`, `app`, `install_apk`, `wake`), perangkat
(`device`, `clipboard`, `network`, `process`), ADB wireless ke HP
lain (9 tool `adb_*`; form pairing di Pengaturan menemukan HP
target otomatis lewat mDNS — user hanya ketik kode 6 digit,
satu tombol Pair & Sambung), dan panel arahan melayang (`overlay`:
show/hide/set_message/replies/clear_replies/status — arahan +
code dari asisten tampil di atas aplikasi lain, balasan user
Udah/Bingung/Error/teks bebas masuk antrean untuk asisten).
Detail argumen ada di deskripsi tool (tools/list) dan
docs/STATE.md.

Shell PTY interaktif dan sshd dibuang permanen.

## Build

Build hanya lewat GitHub Actions (`.github/workflows/build.yml`).
CI mengunduh binary cloudflared arm64 resmi versi terpin dan
memverifikasi sha256-nya sebelum membundel ke APK, lalu menandatangani
APK dengan keystore rilis dari GitHub Secrets.

- Package: `com.arbdevai.devmcp`
- minSdk 29, hanya arm64-v8a
- Nama APK: `DevMCP-vX.Y.Z.apk`
