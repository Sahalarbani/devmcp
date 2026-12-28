package com.arbdevai.devmcp.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Base64
import android.util.Xml
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.io.StringReader
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

/**
 * Registry tool MCP. Nama, skema argumen, dan format respons sama
 * persis dengan server Python lama (mcp_server.py) supaya klien
 * devbox-mcp.py tetap jalan tanpa perubahan. Shell PTY
 * (shell_start/send/read/kill) dibuang permanen. Tool Android
 * (screencap/input/ui_dump/ui_find/ui_tap/app/screenrecord/
 * install_apk/wake) jalan lewat root shell native, bukan chroot lagi.
 * v0.3.1: ui_find + ui_tap (total 20 tool), screencap kompres,
 * app list/info.
 * v0.3.3: clipboard, network, process, archive (total 24 tool).
 * v0.4.0: ADB wireless ke HP lain (adb_pair/connect/disconnect/
 * devices/shell + push/pull/install/screencap, total 33 tool).
 * v0.4.1: device (torch/volume/brightness/lock, total 34 tool).
 * v0.6.0: overlay (panel arahan melayang + antrean balasan user,
 * total 35 tool).
 * v0.7.5: indikator kendali layar (pill + ripple) otomatis hanya
 * untuk aksi yang memerlukan layar; overlay action session_end
 * menutup sesi layar. Total tetap 35 tool.
 */
class Tools(
    private val context: Context,
    private val baseDir: File,
    private val rootShell: RootShell,
    private val jobManager: JobManager,
    private val commandLog: CommandLog,
    private val settings: Settings,
) {
    class ToolDef(
        val name: String,
        val description: String,
        val inputSchema: JSONObject,
        val handler: (JSONObject) -> JSONObject,
    )

    val registry: List<ToolDef> = listOf(
        ToolDef(
            name = "exec",
            description = "Run a shell command on the phone as root (sh). Returns stdout, stderr and exit code.",
            inputSchema = schema(
                properties = mapOf(
                    "command" to prop("string", "Shell command, run with sh"),
                    "cwd" to prop("string", "Working directory, default app files dir"),
                    "timeout" to prop("integer", "Timeout in seconds, default 60, max 300"),
                ),
                required = listOf("command"),
            ),
            handler = ::toolExec,
        ),
        ToolDef(
            name = "exec_bg",
            description = "Run a shell command in the background (no timeout). Returns a job_id; poll with job_status, kill with job_kill. Output goes to the job log.",
            inputSchema = schema(
                properties = mapOf(
                    "command" to prop("string", "Shell command, run with sh"),
                    "cwd" to prop("string", "Working directory, default app files dir"),
                ),
                required = listOf("command"),
            ),
            handler = ::toolExecBg,
        ),
        ToolDef(
            name = "job_status",
            description = "Status of a background job: running, done, failed, killed, or unknown. Includes exit code and the last ~3000 chars of the job log.",
            inputSchema = schema(
                properties = mapOf("job_id" to prop("string", null)),
                required = listOf("job_id"),
            ),
            handler = { args -> jobManager.status(args.optString("job_id", "")) },
        ),
        ToolDef(
            name = "job_kill",
            description = "Kill a background job (whole process tree) and mark its log [killed].",
            inputSchema = schema(
                properties = mapOf("job_id" to prop("string", null)),
                required = listOf("job_id"),
            ),
            handler = { args -> jobManager.kill(args.optString("job_id", "")) },
        ),
        ToolDef(
            name = "list_dir",
            description = "List a directory with entry types and sizes.",
            inputSchema = schema(
                properties = mapOf("path" to prop("string", null)),
                required = listOf("path"),
            ),
            handler = ::toolListDir,
        ),
        ToolDef(
            name = "tail_log",
            description = "Read the tail of a log file: last N lines (default 50, max 500), or bytes from a byte offset (returns next_offset for following reads).",
            inputSchema = schema(
                properties = mapOf(
                    "path" to prop("string", null),
                    "lines" to prop("integer", "Lines from the end, default 50, max 500"),
                    "offset" to prop("integer", "Byte offset to read from instead of last-lines mode"),
                ),
                required = listOf("path"),
            ),
            handler = ::toolTailLog,
        ),
        ToolDef(
            name = "logcat",
            description = "Read Android logcat. Optional tag (-s), level (V/D/I/W/E/F), pid filter, and line count (default 50, max 500).",
            inputSchema = schema(
                properties = mapOf(
                    "lines" to prop("integer", "Line count, default 50, max 500"),
                    "tag" to prop("string", "Tag filter (-s), letters/digits/_/./- only"),
                    "level" to prop("string", "One of V/D/I/W/E/F"),
                    "pid" to prop("integer", "PID filter"),
                ),
                required = emptyList(),
            ),
            handler = ::toolLogcat,
        ),
        ToolDef(
            name = "read_file",
            description = "Read a text file from the phone.",
            inputSchema = schema(
                properties = mapOf("path" to prop("string", null)),
                required = listOf("path"),
            ),
            handler = ::toolReadFile,
        ),
        ToolDef(
            name = "write_file",
            description = "Write text to a file on the phone, creating parent directories.",
            inputSchema = schema(
                properties = mapOf(
                    "path" to prop("string", null),
                    "content" to prop("string", null),
                ),
                required = listOf("path", "content"),
            ),
            handler = ::toolWriteFile,
        ),
        ToolDef(
            name = "read_file_chunk",
            description = "Read a file (binary-safe) as base64, in chunks of up to 1 MB. Loop with increasing offset until eof is true.",
            inputSchema = schema(
                properties = mapOf(
                    "path" to prop("string", null),
                    "offset" to prop("integer", "Byte offset, default 0"),
                    "length" to prop("integer", "Bytes to read, default 32768, max 1048576"),
                ),
                required = listOf("path"),
            ),
            handler = ::toolReadFileChunk,
        ),
        ToolDef(
            name = "write_file_chunk",
            description = "Write base64 data to a file (binary-safe), up to 1 MB per call. mode overwrite truncates then writes at offset 0; mode append writes at the given offset, or at end of file if offset is omitted.",
            inputSchema = schema(
                properties = mapOf(
                    "path" to prop("string", null),
                    "offset" to prop("integer", "Byte offset; ignored for overwrite, optional for append"),
                    "data" to prop("string", "Base64-encoded bytes, max 1048576 bytes decoded"),
                    "mode" to prop("string", "\"overwrite\" or \"append\", default \"append\""),
                ),
                required = listOf("path", "data"),
            ),
            handler = ::toolWriteFileChunk,
        ),
        ToolDef(
            name = "screencap",
            description = "Capture the phone screen to a file. Default PNG seperti semula; format jpeg dan/atau max_width untuk versi kompres yang jauh lebih kecil. Returns path, size, format, width, height; inline=true menyertakan base64 gambar (tidak perlu unduh terpisah), selain itu download it with read_file_chunk.",
            inputSchema = schema(
                properties = mapOf(
                    "path" to prop("string", "Destination path; default screencaps/screencap-<timestamp>-<rand>.<ext>"),
                    "format" to prop("string", "\"png\" (default) atau \"jpeg\""),
                    "max_width" to prop("integer", "Lebar maksimum px, resize proporsional bila layar lebih lebar"),
                    "quality" to prop("integer", "Kualitas JPEG 1..100, default 70"),
                    "inline" to prop("boolean", "true = hasil menyertakan base64 gambar"),
                ),
                required = emptyList(),
            ),
            handler = ::toolScreencap,
        ),
        ToolDef(
            name = "input",
            description = "Simulate Android input (tap, swipe, keyevent, text) — for remote click-testing of apps. Coordinates are absolute screen pixels (0..10000). text: the Android input command sends spaces as %s, so a literal % in text may be altered.",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"tap\", \"swipe\", \"keyevent\" or \"text\""),
                    "x" to prop("integer", "tap: X coordinate, 0..10000"),
                    "y" to prop("integer", "tap: Y coordinate, 0..10000"),
                    "x1" to prop("integer", "swipe: start X, 0..10000"),
                    "y1" to prop("integer", "swipe: start Y, 0..10000"),
                    "x2" to prop("integer", "swipe: end X, 0..10000"),
                    "y2" to prop("integer", "swipe: end Y, 0..10000"),
                    "duration" to prop("integer", "swipe: duration in ms, default 300, max 60000"),
                    "key" to JSONObject()
                        .put("type", JSONArray(listOf("integer", "string")))
                        .put("description", "keyevent: keycode number 0..255 or name like KEYCODE_HOME / HOME"),
                    "text" to prop("string", "text: string to type, max 500 chars"),
                ),
                required = listOf("action"),
            ),
            handler = ::toolInput,
        ),
        ToolDef(
            name = "ui_dump",
            description = "Dump UI hierarchy layar saat ini (uiautomator dump, read-only). Kembalikan ringkasan node + elemen clickable (teks, resource-id, bounds, center untuk tap) + XML lengkap (dipotong bila besar; file penuh tersimpan dan bisa diunduh).",
            inputSchema = schema(
                properties = emptyMap(),
                required = emptyList(),
            ),
            handler = ::toolUiDump,
        ),
        ToolDef(
            name = "ui_find",
            description = "Cari elemen layar saat ini by teks (uiautomator dump, read-only). Cocokkan query ke text/content-desc/resource-id (mengandung, case-insensitive; exact=true berarti sama persis). Kembalikan kandidat ringkas (text, resource-id, content-desc, class, clickable, bounds, center) tanpa XML mentah. Tidak ketemu = daftar kosong, bukan error.",
            inputSchema = schema(
                properties = mapOf(
                    "query" to prop("string", "Teks yang dicari di text/content-desc/resource-id"),
                    "exact" to prop("boolean", "true = sama persis (case-sensitive), default false"),
                ),
                required = listOf("query"),
            ),
            handler = ::toolUiFind,
        ),
        ToolDef(
            name = "ui_tap",
            description = "Tap elemen layar by teks/resource-id/content-desc (salah satu argumen). Cari node seperti ui_find lalu tap center-nya. Kandidat banyak tanpa index = error berisi daftar kandidat; pakai index (0-based) untuk memilih. Tidak ketemu = error jelas.",
            inputSchema = schema(
                properties = mapOf(
                    "text" to prop("string", "Cari di atribut text"),
                    "resource_id" to prop("string", "Cari di atribut resource-id"),
                    "content_desc" to prop("string", "Cari di atribut content-desc"),
                    "exact" to prop("boolean", "true = sama persis (case-sensitive), default false"),
                    "index" to prop("integer", "Pilih kandidat ke-index (0-based) bila hasil lebih dari satu"),
                ),
                required = emptyList(),
            ),
            handler = ::toolUiTap,
        ),
        ToolDef(
            name = "app",
            description = "App Android. action 'current' (read-only): app/package + activity yang sedang tampil. action 'list': daftar app terpasang (package, label, versionName, ukuran APK, launcher_activity), opsional filter + limit + launcher_only. action 'info': detail satu package (versi, ukuran, apk_paths base+split, launcher_activity, install/update, target/min SDK). action 'icon': render ikon aplikasi persis seperti launcher (adaptive dikomposisi background+foreground) ke PNG di icons/<package>.png; size default 192 maks 512, inline=true menyertakan base64. action 'launch': buka app by package. Launch HANYA dengan izin eksplisit user; jangan launch diam-diam saat user sedang memakai HP.",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"current\", \"list\", \"info\", \"icon\" atau \"launch\""),
                    "package" to prop("string", "launch/info/icon: nama package Android, mis. com.whatsapp"),
                    "filter" to prop("string", "list: saring package/label yang mengandung teks ini (case-insensitive)"),
                    "limit" to prop("integer", "list: maks hasil, default 100, maks 500"),
                    "launcher_only" to prop("boolean", "list: true = hanya app yang punya launcher activity"),
                    "size" to prop("integer", "icon: ukuran PNG persegi px, default 192, 16..512"),
                    "inline" to prop("boolean", "icon: true = hasil menyertakan base64 PNG"),
                ),
                required = listOf("action"),
            ),
            handler = ::toolApp,
        ),
        ToolDef(
            name = "screenrecord",
            description = "Rekam layar ke file MP4 (via screenrecord). Selama rekaman pill indikator sembunyi (tidak ikut terekam) dan diganti notifikasi ongoing di status bar yang hilang sendiri sesudah rekaman selesai; bila izin notifikasi DevMCP ditolak, pill tetap tampil selama rekaman sebagai fallback. Kembalikan path + ukuran + durasi + apakah layar sedang nyala (bila layar mati, rekaman hitam). Unduh via read_file_chunk.",
            inputSchema = schema(
                properties = mapOf(
                    "duration" to prop("integer", "Durasi detik, 1..180, default 10"),
                    "path" to prop("string", "Destination path; default recordings/rec-<timestamp>-<rand>.mp4"),
                ),
                required = emptyList(),
            ),
            handler = ::toolScreenrecord,
        ),
        ToolDef(
            name = "install_apk",
            description = "Install APK dari file di HP (upload dulu via write_file_chunk). Validasi: file ada, berekstensi .apk, magic ZIP. Kembalikan success + output pm install. Install HANYA dengan izin eksplisit user per APK — jangan pernah install diam-diam.",
            inputSchema = schema(
                properties = mapOf(
                    "path" to prop("string", "Path APK di HP"),
                ),
                required = listOf("path"),
            ),
            handler = ::toolInstallApk,
        ),
        ToolDef(
            name = "wake",
            description = "Jaga layar tetap nyala selama tes. action 'on'/'off'/'status'. Pakai settings put global stay_on_while_plugged_in (7/0). Hanya berlaku saat HP di-charge; kembalikan ke 'off' setelah tes.",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"on\", \"off\" atau \"status\""),
                ),
                required = listOf("action"),
            ),
            handler = ::toolWake,
        ),
        ToolDef(
            name = "device",
            description = "Kontrol umum perangkat. action 'torch' {on: bool}: senter kamera nyala/mati. action 'volume' {level? 0-100}: volume stream musik persen; tanpa level = baca saja. action 'brightness' {level? 0-100}: kecerahan layar persen (mode manual); tanpa level = baca saja. action 'lock': kunci layar sekarang. Respons menyertakan nilai sesudah diubah. Baca volume/brightness boleh saat read-only; sisanya ditolak read-only.",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"torch\", \"volume\", \"brightness\" atau \"lock\""),
                    "on" to prop("boolean", "torch: true = senter nyala, false = mati"),
                    "level" to prop("integer", "volume/brightness: level 0-100 persen; kosongkan untuk membaca nilai sekarang"),
                ),
                required = listOf("action"),
            ),
            handler = ::toolDevice,
        ),
        ToolDef(
            name = "clipboard",
            description = "Clipboard HP. action 'get': teks clipboard saat ini (text null + empty true + note bila kosong; kosong dari background bisa berarti Android membatasi akses). action 'set': isi clipboard dengan text, diverifikasi baca balik; bila tidak terbukti berubah (dibatasi background) = error jelas, bukan sukses palsu. Berfungsi penuh saat app DevMCP di foreground. Isi clipboard tidak pernah masuk log.",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"get\" atau \"set\""),
                    "text" to prop("string", "set: teks yang dimasukkan ke clipboard, maks 100000 karakter"),
                ),
                required = listOf("action"),
            ),
            handler = ::toolClipboard,
        ),
        ToolDef(
            name = "network",
            description = "Info jaringan ringkas (read-only). action 'info': tipe koneksi aktif (wifi/seluler/ethernet/vpn/tidak ada), SSID WiFi, IP lokal, gateway, DNS, kekuatan sinyal WiFi (dBm), kecepatan link (Mbps). Field yang tidak tersedia = null.",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"info\""),
                ),
                required = listOf("action"),
            ),
            handler = ::toolNetwork,
        ),
        ToolDef(
            name = "process",
            description = "Proses terberat di HP (read-only, via /proc root). action 'top': urut RAM (RSS) terbesar, limit default 15 maks 100. Tiap baris: pid, name (package/proses), rss_mb, cpu_percent (100% = satu core penuh, diukur dua snapshot selang 1 detik).",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"top\""),
                    "limit" to prop("integer", "Maks baris, default 15, maks 100"),
                ),
                required = listOf("action"),
            ),
            handler = ::toolProcess,
        ),
        ToolDef(
            name = "archive",
            description = "Arsip file di folder kerja. action 'zip': kompres file/folder (path relatif folder kerja, dest opsional default <nama>.zip di sampingnya). action 'unzip': ekstrak zip (dest opsional default folder bernama sama); entri yang keluar dari folder tujuan ditolak (zip slip). action 'hash': SHA-256 file (read-only).",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"zip\", \"unzip\" atau \"hash\""),
                    "path" to prop("string", "Path file/folder (relatif folder kerja atau absolut)"),
                    "dest" to prop("string", "zip/unzip: path tujuan opsional"),
                ),
                required = listOf("action", "path"),
            ),
            handler = ::toolArchive,
        ),
        ToolDef(
            name = "adb_pair",
            description = "Pair DevMCP ke HP lain lewat Wireless debugging (Android 11+). Di HP satunya: Developer options > Wireless debugging > Pair device with pairing code, lalu kirim host, port pairing, dan kode 6 digit yang tampil. Kode tidak disimpan/di-log. Sesudah pair, sambungkan dengan adb_connect memakai port connect (beda dari port pairing).",
            inputSchema = schema(
                properties = mapOf(
                    "host" to prop("string", "IP/hostname HP satunya, mis. 192.168.1.20"),
                    "port" to prop("integer", "Port pairing dari dialog pairing"),
                    "code" to prop("string", "Kode pairing 6 digit"),
                ),
                required = listOf("host", "port", "code"),
            ),
            handler = ::toolAdbPair,
        ),
        ToolDef(
            name = "adb_connect",
            description = "Connect ke HP lain yang sudah di-pair, memakai host + port connect dari layar utama Wireless debugging HP satunya (port ini bisa berubah tiap Wireless debugging dinyalakan ulang).",
            inputSchema = schema(
                properties = mapOf(
                    "host" to prop("string", "IP/hostname HP satunya"),
                    "port" to prop("integer", "Port connect Wireless debugging"),
                ),
                required = listOf("host", "port"),
            ),
            handler = ::toolAdbConnect,
        ),
        ToolDef(
            name = "adb_disconnect",
            description = "Putuskan koneksi ADB wireless. Isi serial atau host (port opsional) untuk satu perangkat; kosongkan semua untuk memutuskan semua perangkat.",
            inputSchema = schema(
                properties = mapOf(
                    "serial" to prop("string", "Serial perangkat, mis. 192.168.1.20:37123"),
                    "host" to prop("string", "IP/hostname HP satunya"),
                    "port" to prop("integer", "Port connect/pairing untuk mempersempit pilihan"),
                ),
                required = emptyList(),
            ),
            handler = ::toolAdbDisconnect,
        ),
        ToolDef(
            name = "adb_devices",
            description = "Daftar perangkat ADB dikenal/terhubung (read-only): serial, host, port connect/pairing, status paired/connected.",
            inputSchema = schema(
                properties = emptyMap(),
                required = emptyList(),
            ),
            handler = ::toolAdbDevices,
        ),
        ToolDef(
            name = "adb_shell",
            description = "Jalankan shell di HP lain yang terhubung ADB wireless (shell v2: stdout, stderr, exit_code terpisah). Sebutkan serial/host bila lebih dari satu perangkat terhubung. timeout detik default 60 maks 300.",
            inputSchema = schema(
                properties = mapOf(
                    "command" to prop("string", "Perintah shell di HP satunya"),
                    "serial" to prop("string", "Serial perangkat tujuan, mis. 192.168.1.20:37123"),
                    "host" to prop("string", "IP/hostname perangkat tujuan"),
                    "port" to prop("integer", "Port connect perangkat tujuan"),
                    "timeout" to prop("integer", "Timeout detik, default 60, maks 300"),
                ),
                required = listOf("command"),
            ),
            handler = ::toolAdbShell,
        ),
        ToolDef(
            name = "adb_push",
            description = "Push satu file dari folder kerja DevMCP ke HP lain yang terhubung ADB wireless (protokol sync). local_path relatif folder kerja, remote_path absolut di HP satunya (berakhiran / = folder tujuan).",
            inputSchema = schema(
                properties = mapOf(
                    "local_path" to prop("string", "Path file lokal relatif folder kerja"),
                    "remote_path" to prop("string", "Path absolut tujuan di HP satunya, mis. /sdcard/Download/file.txt"),
                    "serial" to prop("string", "Serial perangkat tujuan"),
                    "host" to prop("string", "IP/hostname perangkat tujuan"),
                    "port" to prop("integer", "Port connect perangkat tujuan"),
                    "timeout" to prop("integer", "Timeout detik, default 300, maks 1800"),
                ),
                required = listOf("local_path", "remote_path"),
            ),
            handler = ::toolAdbPush,
        ),
        ToolDef(
            name = "adb_pull",
            description = "Pull satu file dari HP lain yang terhubung ADB wireless ke folder kerja DevMCP (protokol sync). remote_path absolut di HP satunya; local_path opsional relatif folder kerja (default nama file remote di folder kerja).",
            inputSchema = schema(
                properties = mapOf(
                    "remote_path" to prop("string", "Path absolut file di HP satunya"),
                    "local_path" to prop("string", "Path tujuan lokal relatif folder kerja"),
                    "serial" to prop("string", "Serial perangkat sumber"),
                    "host" to prop("string", "IP/hostname perangkat sumber"),
                    "port" to prop("integer", "Port connect perangkat sumber"),
                    "timeout" to prop("integer", "Timeout detik, default 300, maks 1800"),
                ),
                required = listOf("remote_path"),
            ),
            handler = ::toolAdbPull,
        ),
        ToolDef(
            name = "adb_install",
            description = "Streaming install APK dari folder kerja DevMCP ke HP lain yang terhubung ADB wireless (cmd package install -S, tanpa file sementara di HP tujuan). Install HANYA dengan izin eksplisit user per APK.",
            inputSchema = schema(
                properties = mapOf(
                    "local_path" to prop("string", "Path APK lokal relatif folder kerja"),
                    "serial" to prop("string", "Serial perangkat tujuan"),
                    "host" to prop("string", "IP/hostname perangkat tujuan"),
                    "port" to prop("integer", "Port connect perangkat tujuan"),
                    "timeout" to prop("integer", "Timeout detik, default 300, maks 1800"),
                ),
                required = listOf("local_path"),
            ),
            handler = ::toolAdbInstall,
        ),
        ToolDef(
            name = "adb_screencap",
            description = "Screencap layar HP lain yang terhubung ADB wireless ke folder kerja (screencaps/). format png/jpeg, max_width, quality sama seperti screencap lokal. Read-only: boleh saat mode read-only.",
            inputSchema = schema(
                properties = mapOf(
                    "serial" to prop("string", "Serial perangkat tujuan"),
                    "host" to prop("string", "IP/hostname perangkat tujuan"),
                    "port" to prop("integer", "Port connect perangkat tujuan"),
                    "path" to prop("string", "Path tujuan lokal; default screencaps/adb-screencap-<timestamp>-<rand>.<ext>"),
                    "format" to prop("string", "\"png\" (default) atau \"jpeg\""),
                    "max_width" to prop("integer", "Lebar maksimum px, resize proporsional"),
                    "quality" to prop("integer", "Kualitas JPEG 1..100, default 70"),
                    "timeout" to prop("integer", "Timeout detik, default 60, maks 300"),
                ),
                required = emptyList(),
            ),
            handler = ::toolAdbScreencap,
        ),
        ToolDef(
            name = "overlay",
            description = "Panel arahan melayang di atas aplikasi lain (mis. saat user di Roblox Studio Lite). action 'show' {message?, code?}: tampilkan panel (membuka dari gelembung) dan opsional sekalian set arahan/code. action 'set_message' {message, code?}: kirim arahan baru; panel ditampilkan bila belum tampil, bila sedang minimized tetap jadi gelembung dengan badge arahan baru. code kosong (\"\") membersihkan code, code tidak diisi = code lama dipertahankan; tombol Salin code di panel menyalin code saat user mengetuknya. action 'hide': sembunyikan panel + gelembung (arahan/code tetap tersimpan). action 'replies' {drain? default true}: baca antrean balasan user dari panel (tombol cepat Udah/Bingung/Error dan teks bebas); drain=true mengosongkan antrean sesudah dibaca. action 'clear_replies': kosongkan antrean tanpa membaca. action 'status': izin overlay, panel tampil/minimized, ada arahan/code, badge unread, jumlah balasan menunggu, keadaan indikator kendali layar. action 'session_end': tutup sesi kendali layar sekarang (pill indikator berubah Selesai/HP bebas lalu hilang); WAJIB dipanggil sesudah selesai kerja yang memakai layar HP user. Indikator pill+ripple tampil otomatis hanya saat tool memerlukan layar (input, ui_tap, app launch, screencap, screenrecord, ui_dump/ui_find, device lock, wake on); selama screenrecord pill sembunyi dan diganti notifikasi status bar yang hilang sendiri sesudah rekaman (izin notifikasi ditolak = pill tetap tampil); kerja latar belakang tidak memunculkan indikator. User bisa menjeda kendali layar dengan tap pill: selama jeda tool layar ditolak dengan pesan jelas, tool latar belakang tetap jalan. Izin tampil di atas aplikasi lain harus diaktifkan user dulu di DevMCP tab Pengaturan > Panel arahan; show tanpa izin = error jelas. Isi arahan/code/balasan tidak masuk log, hanya panjangnya.",
            inputSchema = schema(
                properties = mapOf(
                    "action" to prop("string", "\"show\", \"hide\", \"set_message\", \"replies\", \"clear_replies\", \"status\" atau \"session_end\""),
                    "message" to prop("string", "show/set_message: teks arahan untuk user, maks 20000 karakter"),
                    "code" to prop("string", "show/set_message: code yang bisa disalin user lewat tombol Salin code, maks 100000 karakter; string kosong membersihkan code"),
                    "drain" to prop("boolean", "replies: true (default) = antrean dikosongkan sesudah dibaca; false = hanya mengintip"),
                ),
                required = listOf("action"),
            ),
            handler = ::toolOverlay,
        ),
    )

    private val byName: Map<String, ToolDef> = registry.associateBy { it.name }

    init {
        // Manager ADB proses-wide: daftar perangkat dikenal dimuat
        // sekali, koneksi yang sudah dibuka UI tetap bisa dipakai tool.
        AdbWirelessManager.init(context)
        OverlayStore.init(context)
        // Guard rotasi mencatat ke commands.log lewat callback ini.
        com.arbdevai.devmcp.ScreenIndicator.commandLogger = { line ->
            commandLog.logNote(line)
        }
    }

    fun listJson(): JSONArray {
        val arr = JSONArray()
        for (tool in registry) {
            arr.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("inputSchema", tool.inputSchema)
            )
        }
        return arr
    }

    fun has(name: String): Boolean = byName.containsKey(name)

    /** Resolusi path sama seperti tool file, untuk endpoint biner files. */
    fun resolveFile(path: String): File = resolve(path)

    /** Mode read-only terkini, untuk gerbang upload biner. */
    val isReadOnly: Boolean get() = settings.readOnly

    /** Catatan satu baris ke commands.log + log UI (transfer biner). */
    fun logNote(line: String) = commandLog.logNote(line)

    fun call(name: String, args: JSONObject): JSONObject {
        val tool = byName[name] ?: throw ToolException("tool tidak dikenal: $name")
        // Statistik perintah hari ini (v0.3.4), termasuk yang ditolak
        // gerbang keamanan: tetap perintah yang masuk.
        val count = settings.recordToolCall()
        ServerState.update { it.copy(toolCallsToday = count) }
        // Indikator kendali layar (v0.7.5): hanya tool yang
        // memerlukan layar HP user (klasifikasi murni
        // screenActionLabel). Kerja latar belakang label-nya
        // null dan tidak menyentuh indikator sama sekali.
        // Jalur exec mentah juga diklasifikasi: agen sering
        // memakai exec berisi input tap/am start/screencap dll,
        // indikator tidak boleh bocor di jalur itu.
        val execAction = if (name == "exec" || name == "exec_bg") {
            classifyExecCommand(args.optString("command", ""))
        } else {
            null
        }
        val screenLabel = screenActionLabel(
            name, args.optString("action", "")
        ) ?: execAction?.label
        return try {
            checkAllowed(name, args)
            if (screenLabel != null &&
                com.arbdevai.devmcp.ScreenIndicator.isPaused()
            ) {
                commandLog.logNote(
                    "peringatan: tool $name tidak dijalankan, kendali " +
                        "layar sedang dijeda user lewat pill indikator"
                )
                throw ToolException(
                    "tool '$name' ditolak: kendali layar sedang " +
                        "dijeda oleh user (user mengetuk pill " +
                        "indikator di layar HP). Ini keputusan user, " +
                        "bukan error. Berhenti memakai layar, " +
                        "kerjakan yang latar belakang saja, dan " +
                        "tunggu user melanjutkan kendali layar " +
                        "(tap pill lagi) atau menyuruhmu lanjut."
                )
            }
            if (screenLabel != null) {
                com.arbdevai.devmcp.ScreenIndicator
                    .toolStarted(context, screenLabel)
            }
            if (execAction?.rotationChange == true) {
                commandLog.logNote(
                    "peringatan: exec mengubah setting rotasi layar " +
                        "(terdeteksi dari command); rotasi akan " +
                        "dikembalikan ke nilai awal sesi saat sesi " +
                        "layar berakhir"
                )
            }
            // Ripple koordinat dari exec input tap/swipe.
            val execRippleX = execAction?.rippleX
            val execRippleY = execAction?.rippleY
            val execRippleX2 = execAction?.rippleX2
            val execRippleY2 = execAction?.rippleY2
            if (execRippleX != null && execRippleY != null) {
                if (execRippleX2 != null && execRippleY2 != null) {
                    com.arbdevai.devmcp.ScreenIndicator.swipeTrail(
                        context,
                        execRippleX, execRippleY,
                        execRippleX2, execRippleY2,
                        (execAction?.swipeDurationMs ?: 300),
                    )
                } else {
                    com.arbdevai.devmcp.ScreenIndicator.ripple(
                        context, execRippleX, execRippleY,
                    )
                }
            }
            // Screencap lewat exec sinkron: indikator sembunyi
            // sesaat seperti tool screencap. exec_bg asinkron,
            // tidak disembunyikan (job jalan di latar belakang).
            val hideForExecCapture =
                name == "exec" && execAction?.screencap == true
            if (hideForExecCapture) {
                com.arbdevai.devmcp.ScreenIndicator
                    .hideForCapture(context)
            }
            // Rekam layar (v0.7.6): tool screenrecord dan exec/
            // exec_bg terdeteksi screenrecord. Pill sembunyi +
            // notifikasi status bar selama rekaman (fallback pill
            // bila izin notifikasi ditolak). exec_bg asinkron:
            // penutupnya callback selesai job, bukan finally
            // handler yang selesai jauh sebelum rekamannya.
            val isRecording = name == "screenrecord" ||
                execAction?.screenrecord == true
            val recordDurationSec = when {
                name == "screenrecord" ->
                    if (args.has("duration") &&
                        !args.isNull("duration")
                    ) {
                        args.optInt("duration", 10)
                    } else {
                        10
                    }
                else -> execAction?.recordDurationSec
            }
            var recordingHidPill = false
            var recordingClosedByJob = false
            if (isRecording) {
                recordingHidPill = com.arbdevai.devmcp.ScreenIndicator
                    .recordingStarted(context, recordDurationSec)
            }
            try {
                val result = tool.handler(args)
                if (isRecording && name == "exec_bg") {
                    val jobId = result.optString("job_id", "")
                    if (jobId.isNotEmpty()) {
                        recordingClosedByJob = true
                        val hidPill = recordingHidPill
                        jobManager.registerOnFinished(jobId) {
                            com.arbdevai.devmcp.ScreenIndicator
                                .recordingFinished(context, hidPill)
                        }
                    }
                }
                StatsStore.recordTool(name, error = false)
                result
            } finally {
                if (isRecording && !recordingClosedByJob) {
                    com.arbdevai.devmcp.ScreenIndicator
                        .recordingFinished(context, recordingHidPill)
                }
                if (hideForExecCapture) {
                    com.arbdevai.devmcp.ScreenIndicator
                        .restoreAfterCapture(context)
                }
                if (screenLabel != null) {
                    com.arbdevai.devmcp.ScreenIndicator
                        .toolFinished(context)
                }
            }
        } catch (e: Exception) {
            StatsStore.recordTool(name, error = true)
            throw e
        }
    }

    /**
     * Gerbang keamanan v0.3.2, dicek pada tiap panggilan dari setting
     * terkini (berlaku langsung tanpa restart server):
     * 1. Mode read-only menang atas segalanya: tool yang mengubah
     *    keadaan HP ditolak; tool baca tetap jalan. app hanya launch
     *    yang ditolak (current/list/info boleh), wake hanya on/off
     *    (status boleh).
     * 2. Toggle tool berbahaya: exec/exec_bg, input/ui_tap,
     *    install_apk bisa dimatikan user satu-satu.
     * Penolakan dicatat ke commands.log + log UI sebagai peringatan
     * (kuning): teks log sengaja tanpa kata error/ditolak/gagal supaya
     * LogClassifier mengklasifikasikannya WARNING, bukan ERROR.
     */
    private fun checkAllowed(name: String, args: JSONObject) {
        if (settings.readOnly && isMutating(name, args)) {
            commandLog.logNote(
                "peringatan: tool $name tidak dijalankan, mode read-only aktif"
            )
            throw ToolException(
                "tool '$name' ditolak: mode read-only aktif di DevMCP, " +
                    "tool yang mengubah keadaan HP tidak diizinkan. " +
                    "Matikan mode read-only di tab Pengaturan > Keamanan " +
                    "untuk mengizinkannya."
            )
        }
        if (!settings.allowAdb && name.startsWith("adb_") &&
            name != "adb_devices"
        ) {
            commandLog.logNote(
                "peringatan: tool $name tidak dijalankan, ADB dimatikan user di Pengaturan"
            )
            throw ToolException(
                "tool '$name' ditolak: ADB wireless dimatikan user " +
                    "di DevMCP (toggle \"Izinkan ADB\" mati di tab " +
                    "Pengaturan > Keamanan)."
            )
        }
        val toggleOff = when (name) {
            "exec", "exec_bg" -> if (!settings.allowExec) "Izinkan exec" else null
            "input", "ui_tap" -> if (!settings.allowInput) "Izinkan input & ui_tap" else null
            "install_apk" -> if (!settings.allowInstall) "Izinkan install_apk" else null
            else -> null
        }
        if (toggleOff != null) {
            commandLog.logNote(
                "peringatan: tool $name tidak dijalankan, dimatikan user di Pengaturan"
            )
            throw ToolException(
                "tool '$name' ditolak: dimatikan user di DevMCP " +
                    "(toggle \"$toggleOff\" mati di tab Pengaturan > Keamanan)."
            )
        }
    }

    /** Tool/panggilan ini mengubah keadaan HP (bukan sekadar membaca)? */
    private fun isMutating(name: String, args: JSONObject): Boolean = when (name) {
        "exec", "exec_bg", "job_kill", "write_file", "write_file_chunk",
        "input", "ui_tap", "install_apk" -> true
        "app" -> args.optString("action", "") == "launch"
        "wake" -> args.optString("action", "") in setOf("on", "off")
        // v0.4.1: device torch/lock selalu mengubah keadaan;
        // volume/brightness hanya bila level diisi (tanpa level = baca).
        "device" -> when (args.optString("action", "")) {
            "torch", "lock" -> true
            "volume", "brightness" ->
                args.has("level") && !args.isNull("level")
            else -> true
        }
        // v0.3.3: clipboard set + archive zip/unzip mengubah keadaan;
        // clipboard get, network, process, archive hash = baca.
        "clipboard" -> args.optString("action", "") == "set"
        "archive" -> args.optString("action", "") in setOf("zip", "unzip")
        // v0.4.0: ADB pengubah keadaan ditolak read-only;
        // adb_devices + adb_screencap = baca.
        "adb_pair", "adb_connect", "adb_disconnect", "adb_shell",
        "adb_push", "adb_pull", "adb_install" -> true
        // v0.6.0: overlay show/hide/set_message/clear_replies
        // mengubah keadaan; status dan replies tanpa drain = baca.
        // replies drain=true mengosongkan antrean = pengubah.
        "overlay" -> when (args.optString("action", "")) {
            "status", "session_end" -> false
            "replies" -> !(args.has("drain") && !args.isNull("drain") &&
                !args.optBoolean("drain", true))
            else -> true
        }
        else -> false
    }

    // ------------------------------------------------------------------
    // Implementasi tool
    // ------------------------------------------------------------------

    private fun toolExec(args: JSONObject): JSONObject {
        val command = args.optString("command", "")
        if (command.isEmpty()) throw ToolException("command kosong")
        checkDangerous(command)
        val cwd = resolveCwd(args.optString("cwd", ""))
        var timeout = args.optInt("timeout", 60)
        if (timeout <= 0) timeout = 60
        if (timeout > 300) timeout = 300
        val result = runBlocking { rootShell.exec(command, cwd, timeout) }
        commandLog.logCommand(command, result.stdout, result.stderr, result.exitCode)
        return JSONObject()
            .put("stdout", truncate(result.stdout))
            .put("stderr", truncate(result.stderr))
            .put("exit_code", result.exitCode)
    }

    private fun toolExecBg(args: JSONObject): JSONObject {
        val command = args.optString("command", "")
        if (command.isEmpty()) throw ToolException("command kosong")
        checkDangerous(command)
        val cwd = resolveCwd(args.optString("cwd", ""))
        return jobManager.start(command, cwd)
    }

    private fun toolListDir(args: JSONObject): JSONObject {
        val pathArg = args.optString("path", "")
        val dir = resolve(if (pathArg.isEmpty()) baseDir.absolutePath else pathArg)
        if (!dir.exists()) {
            throw ToolException("[Errno 2] No such file or directory: '${dir.absolutePath}'")
        }
        if (!dir.isDirectory) {
            throw ToolException("[Errno 20] Not a directory: '${dir.absolutePath}'")
        }
        val children = dir.listFiles()
            ?: throw ToolException("[Errno 13] Permission denied: '${dir.absolutePath}'")
        val entries = JSONArray()
        for (entry in children.sortedBy { it.name }) {
            val isDir = entry.isDirectory
            val size = if (!isDir && entry.isFile) {
                try {
                    entry.length()
                } catch (e: Exception) {
                    0L
                }
            } else {
                0L
            }
            entries.put(
                JSONObject()
                    .put("name", entry.name)
                    .put("type", if (isDir) "dir" else "file")
                    .put("size", size)
            )
        }
        return JSONObject().put("path", dir.absolutePath).put("entries", entries)
    }

    private fun toolTailLog(args: JSONObject): JSONObject {
        val file = resolve(args.optString("path", ""))
        if (args.has("offset") && !args.isNull("offset")) {
            val offset = args.optLong("offset", 0L)
            if (offset < 0) throw ToolException("offset tidak boleh negatif")
            if (!file.isFile) {
                throw ToolException("[Errno 2] No such file or directory: '${file.absolutePath}'")
            }
            RandomAccessFile(file, "r").use { raf ->
                val total = raf.length()
                raf.seek(offset)
                val toRead = minOf(MAX_OUTPUT.toLong(), maxOf(0L, total - offset)).toInt()
                val data = ByteArray(toRead)
                if (toRead > 0) raf.readFully(data)
                val content = String(data, Charsets.UTF_8)
                return JSONObject()
                    .put("path", file.absolutePath)
                    .put("content", content)
                    .put("offset", offset)
                    .put("next_offset", offset + data.size)
                    .put("total", total)
                    .put("eof", offset + data.size >= total)
            }
        }
        var lines = args.optInt("lines", 50)
        if (lines == 0) lines = 50
        if (lines < 1 || lines > 500) throw ToolException("lines harus 1..500")
        if (!file.isFile) {
            throw ToolException("[Errno 2] No such file or directory: '${file.absolutePath}'")
        }
        val text = String(file.readBytes(), Charsets.UTF_8)
        val allLines = splitLines(text)
        val tail = allLines.takeLast(lines)
        return JSONObject()
            .put("path", file.absolutePath)
            .put("content", tail.joinToString("\n"))
            .put("total_lines", allLines.size)
            .put("lines_returned", minOf(lines, allLines.size))
    }

    private fun toolLogcat(args: JSONObject): JSONObject {
        var lines = args.optInt("lines", 50)
        if (lines == 0) lines = 50
        if (lines < 1 || lines > 500) throw ToolException("lines harus 1..500")
        val cmd = StringBuilder("logcat -d -t $lines")
        val tag = args.optString("tag", "")
        if (tag.isNotEmpty()) {
            if (!tag.all { it.isLetterOrDigit() || it in "_.-" }) {
                throw ToolException("tag hanya boleh huruf/angka/_/./-")
            }
            cmd.append(" -s ").append(tag)
        }
        val level = args.optString("level", "")
        if (level.isNotEmpty()) {
            if (level !in listOf("V", "D", "I", "W", "E", "F")) {
                throw ToolException("level harus salah satu V/D/I/W/E/F")
            }
            cmd.append(" *:").append(level)
        }
        if (args.has("pid") && !args.isNull("pid")) {
            val pid = args.opt("pid")?.toString() ?: ""
            if (pid.isEmpty() || !pid.all { it.isDigit() }) {
                throw ToolException("pid harus angka")
            }
            cmd.append(" --pid ").append(pid)
        }
        val result = RootExec.run(cmd.toString(), timeoutSec = 30)
        val out = truncate(result.stdout)
        return JSONObject()
            .put("output", out)
            .put("lines_returned", countLines(out))
            .put("exit_code", result.exitCode)
    }

    // ------------------------------------------------------------------
    // Tool file (Bagian 2)
    // ------------------------------------------------------------------

    private fun toolReadFile(args: JSONObject): JSONObject {
        val file = resolve(args.optString("path", ""))
        if (!file.isFile) {
            throw ToolException("[Errno 2] No such file or directory: '${file.absolutePath}'")
        }
        var text = String(file.readBytes(), Charsets.UTF_8)
        if (text.length > MAX_FILE) {
            text = text.substring(0, MAX_FILE) + "\n...[dipotong, total ${text.length} karakter]"
        }
        return JSONObject().put("path", file.absolutePath).put("content", text)
    }

    private fun toolWriteFile(args: JSONObject): JSONObject {
        val file = resolve(args.optString("path", ""))
        val content = args.optString("content", "")
        file.parentFile?.mkdirs()
        file.writeText(content)
        return JSONObject().put("path", file.absolutePath).put("bytes", content.length)
    }

    private fun toolReadFileChunk(args: JSONObject): JSONObject {
        val file = resolve(args.optString("path", ""))
        val offset = args.optLong("offset", 0L)
        var length = args.optInt("length", 0)
        if (length == 0) length = CHUNK_DEFAULT
        if (length < 1 || length > CHUNK_MAX) {
            throw ToolException("length harus 1..$CHUNK_MAX")
        }
        if (offset < 0) throw ToolException("offset tidak boleh negatif")
        if (!file.isFile) {
            throw ToolException("[Errno 2] No such file or directory: '${file.absolutePath}'")
        }
        val total = file.length()
        val data = ByteArray(length)
        var read = 0
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            while (read < length) {
                val n = raf.read(data, read, length - read)
                if (n < 0) break
                read += n
            }
        }
        val chunk = if (read == length) data else data.copyOf(read)
        return JSONObject()
            .put("path", file.absolutePath)
            .put("data", Base64.encodeToString(chunk, Base64.NO_WRAP))
            .put("offset", offset)
            .put("length", read)
            .put("total", total)
            .put("eof", offset + read >= total)
    }

    private fun toolWriteFileChunk(args: JSONObject): JSONObject {
        val file = resolve(args.optString("path", ""))
        val mode = args.optString("mode", "").ifEmpty { "append" }
        if (mode !in listOf("overwrite", "append")) {
            throw ToolException("mode harus 'overwrite' atau 'append'")
        }
        val data = try {
            Base64.decode(args.optString("data", ""), Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            throw ToolException("data bukan base64 valid: ${e.message}")
        }
        if (data.size > CHUNK_MAX) {
            throw ToolException(
                "data ${data.size} byte melebihi batas $CHUNK_MAX byte per panggilan"
            )
        }
        file.parentFile?.mkdirs()
        if (mode == "overwrite") {
            file.writeBytes(data)
        } else {
            RandomAccessFile(file, "rw").use { raf ->
                if (args.has("offset") && !args.isNull("offset")) {
                    raf.seek(args.optLong("offset", 0L))
                } else {
                    raf.seek(raf.length())
                }
                raf.write(data)
            }
        }
        return JSONObject()
            .put("path", file.absolutePath)
            .put("bytes_written", data.size)
            .put("total", file.length())
    }

    // ------------------------------------------------------------------
    // Tool Android (Bagian 2): screencap, input, ui_dump, app,
    // screenrecord, install_apk, wake. Semua lewat root shell native;
    // file sementara di /data/local/tmp lalu disalin root ke tujuan
    // (app tidak bisa membaca /data/local/tmp karena SELinux).
    // ------------------------------------------------------------------

    private fun toolScreencap(args: JSONObject): JSONObject {
        val formatRaw = args.optString("format", "png").lowercase()
        val format = when (formatRaw) {
            "png" -> "png"
            "jpeg", "jpg" -> "jpeg"
            else -> throw ToolException("format harus 'png' atau 'jpeg'")
        }
        val maxWidth = if (args.has("max_width") && !args.isNull("max_width")) {
            intArgStrict(args, "max_width")
        } else {
            null
        }
        if (maxWidth != null && (maxWidth < 100 || maxWidth > 10000)) {
            throw ToolException("max_width harus 100..10000")
        }
        val quality = if (args.has("quality") && !args.isNull("quality")) {
            intArgStrict(args, "quality")
        } else {
            70
        }
        if (quality < 1 || quality > 100) {
            throw ToolException("quality harus 1..100")
        }
        val ext = if (format == "jpeg") "jpg" else "png"
        val dest = resolve(
            args.optString("path", "").ifEmpty {
                "screencaps/screencap-${stamp()}-${randomHex(3)}.$ext"
            }
        )
        dest.parentFile?.mkdirs()
        // Tanpa kompres/resize: perilaku persis seperti semula (PNG
        // hasil screencap langsung jadi file tujuan).
        val needConvert = format == "jpeg" || maxWidth != null
        val captureDest = if (needConvert) {
            File(dest.parentFile, ".mcp-cap-${randomHex(4)}.png")
        } else {
            dest
        }
        val tmp = "/data/local/tmp/mcp-screencap-${randomHex(4)}.png"
        val cmd = "/system/bin/screencap -p ${shellQuote(tmp)}; ec=\$?; " +
            "if [ \$ec -eq 0 ]; then cp ${shellQuote(tmp)} ${shellQuote(captureDest.absolutePath)} " +
            "&& chmod 666 ${shellQuote(captureDest.absolutePath)}; ec=\$?; fi; " +
            "rm -f ${shellQuote(tmp)}; exit \$ec"
        // Indikator disembunyikan sesaat supaya screenshot
        // verifikasi bersih; restore di finally walau capture
        // gagal, lease sesi diperpanjang.
        com.arbdevai.devmcp.ScreenIndicator.hideForCapture(context)
        val result = try {
            RootExec.run(cmd, timeoutSec = 30)
        } finally {
            com.arbdevai.devmcp.ScreenIndicator
                .restoreAfterCapture(context)
        }
        if (result.exitCode != 0) {
            throw ToolException(
                "screencap gagal (exit ${result.exitCode}): ${result.stderr.trim()}"
            )
        }
        if (!captureDest.isFile) throw ToolException("screencap tidak menghasilkan file")
        val magic = captureDest.inputStream().use { it.readNBytesCompat(8) }
        if (!magic.contentEquals(PNG_MAGIC)) {
            captureDest.delete()
            throw ToolException("screencap menghasilkan file bukan PNG")
        }
        var width = 0
        var height = 0
        if (needConvert) {
            try {
                val original = BitmapFactory.decodeFile(captureDest.absolutePath)
                    ?: throw ToolException("screencap PNG tidak bisa didekode untuk kompres")
                val scaled = if (maxWidth != null && original.width > maxWidth) {
                    val targetHeight =
                        (original.height.toLong() * maxWidth / original.width)
                            .toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(original, maxWidth, targetHeight, true)
                } else {
                    original
                }
                width = scaled.width
                height = scaled.height
                FileOutputStream(dest).use { out ->
                    val ok = if (format == "jpeg") {
                        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    } else {
                        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    if (!ok) throw ToolException("kompres screencap ke $format gagal")
                }
                if (scaled !== original) scaled.recycle()
                original.recycle()
            } finally {
                captureDest.delete()
            }
        } else {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(dest.absolutePath, opts)
            width = opts.outWidth
            height = opts.outHeight
        }
        if (!dest.isFile) throw ToolException("screencap tidak menghasilkan file")
        val size = dest.length()
        commandLog.logNote(
            "screencap -> ${dest.absolutePath} ($size byte, $format ${width}x$height)"
        )
        val response = JSONObject()
            .put("path", dest.absolutePath)
            .put("size", size)
            .put("format", format)
            .put("width", width)
            .put("height", height)
        if (args.optBoolean("inline", false)) {
            response.put(
                "base64",
                Base64.encodeToString(dest.readBytes(), Base64.NO_WRAP),
            )
        }
        return response
    }

    private fun toolInput(args: JSONObject): JSONObject {
        val action = args.optString("action", "")
        if (action !in listOf("tap", "swipe", "keyevent", "text")) {
            throw ToolException("action harus salah satu: tap, swipe, keyevent, text")
        }
        val argv = mutableListOf("/system/bin/input")
        var textForLog: String? = null
        // Koordinat untuk ripple indikator di titik sentuh persis.
        var ripple: (() -> Unit)? = null
        when (action) {
            "tap" -> {
                val x = inputCoord(args, "x")
                val y = inputCoord(args, "y")
                argv += listOf("tap", x.toString(), y.toString())
                ripple = {
                    com.arbdevai.devmcp.ScreenIndicator
                        .ripple(context, x, y)
                }
            }
            "swipe" -> {
                val duration = if (args.has("duration") && !args.isNull("duration")) {
                    intArgStrict(args, "duration")
                } else {
                    300
                }
                if (duration < 0 || duration > 60000) {
                    throw ToolException("duration harus 0..60000 ms")
                }
                val x1 = inputCoord(args, "x1")
                val y1 = inputCoord(args, "y1")
                val x2 = inputCoord(args, "x2")
                val y2 = inputCoord(args, "y2")
                argv += listOf(
                    "swipe",
                    x1.toString(), y1.toString(),
                    x2.toString(), y2.toString(),
                    duration.toString(),
                )
                ripple = {
                    com.arbdevai.devmcp.ScreenIndicator
                        .swipeTrail(context, x1, y1, x2, y2, duration)
                }
            }
            "keyevent" -> {
                if (!args.has("key") || args.isNull("key")) {
                    throw ToolException("keyevent butuh key")
                }
                argv += listOf("keyevent", inputKeyArg(args.opt("key")))
            }
            else -> { // text
                val text = args.opt("text") as? String
                if (text.isNullOrEmpty()) {
                    throw ToolException("text harus string tidak kosong")
                }
                if (text.length > 500) {
                    throw ToolException("text maksimal 500 karakter")
                }
                textForLog = text
                argv += listOf("text", text)
            }
        }
        // Ripple ditampilkan sebelum sentuhan dieksekusi supaya
        // user melihat titiknya, bukan sesudahnya.
        ripple?.invoke()
        // Tiap argumen di-quote: teks apa pun tidak bisa jadi injeksi shell.
        val result = RootExec.run(argv.joinToString(" ") { shellQuote(it) }, timeoutSec = 15)
        if (action == "text") {
            commandLog.logNote("input text (${textForLog?.length ?: 0} karakter, exit ${result.exitCode})")
        } else {
            commandLog.logNote("input ${argv.drop(1).joinToString(" ")} (exit ${result.exitCode})")
        }
        return JSONObject()
            .put("action", action)
            .put("exit_code", result.exitCode)
            .put("stdout", truncate(result.stdout))
            .put("stderr", truncate(result.stderr))
    }

    /** Satu node hierarchy UI hasil parse uiautomator dump. */
    private class UiNode(
        val text: String,
        val resourceId: String,
        val contentDesc: String,
        val className: String,
        val clickable: Boolean,
        val parentClickable: Boolean,
        val bounds: String,
        val center: IntArray?,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("text", text)
            .put("resource-id", resourceId)
            .put("content-desc", contentDesc)
            .put("class", className)
            .put("clickable", clickable)
            .put("parent_clickable", parentClickable)
            .put("bounds", bounds)
            .put(
                "center",
                if (center != null) JSONArray(listOf(center[0], center[1]))
                else JSONObject.NULL,
            )
    }

    /**
     * Jalankan uiautomator dump lewat root shell dan kembalikan XML
     * hierarchy bersih. Jalur ini yang terbukti di HP user (fix
     * v0.2.4); dipakai ui_dump, ui_find, dan ui_tap.
     */
    private fun dumpHierarchyXml(): String {
        val tmp = "/data/local/tmp/mcp-uidump-${randomHex(4)}.xml"
        val errTmp = "$tmp.err"
        // Environment Android lengkap dipanen dari /proc/1/environ seperti
        // server lama: tanpa BOOTCLASSPATH dkk app_process (uiautomator)
        // gagal diam-diam. Nilai env tidak mengandung spasi.
        // stdout export dan uiautomator dibuang ke /dev/null: keduanya
        // bisa mencetak teks non-XML (export tanpa argumen mencetak
        // seluruh environment; uiautomator mencetak "UI hierarchy
        // dumped to: ...") yang mengotori stdout sebelum isi file XML
        // di-cat — itu akar bug parse di HP user (v0.2.3: parser
        // tersandung teks ANDROID_ART_ROOT di baris 26). stderr
        // uiautomator disimpan ke file dan diteruskan bila dump gagal,
        // supaya stdout sukses isinya murni file hasil dump.
        val cmd = "export \$(tr '\\0' '\\n' < /proc/1/environ | " +
            "grep -E '^(BOOTCLASSPATH|DEX2OATBOOTCLASSPATH|ANDROID_DATA|ANDROID_ROOT|" +
            "ANDROID_STORAGE|EXTERNAL_STORAGE|ANDROID_ART_ROOT|ANDROID_I18N_ROOT|" +
            "ANDROID_TZDATA_ROOT)=' | tr '\\n' ' ') >/dev/null 2>&1; " +
            "/system/bin/uiautomator dump ${shellQuote(tmp)} " +
            ">/dev/null 2>${shellQuote(errTmp)}; ec=\$?; " +
            "if [ \$ec -eq 0 ]; then cat ${shellQuote(tmp)}; ec=\$?; " +
            "else cat ${shellQuote(errTmp)} >&2; fi; " +
            "rm -f ${shellQuote(tmp)} ${shellQuote(errTmp)}; exit \$ec"
        val result = RootExec.run(cmd, timeoutSec = 60)
        if (result.exitCode != 0) {
            throw ToolException(
                "uiautomator dump gagal (exit ${result.exitCode}): " +
                    (result.stderr + result.stdout).trim()
            )
        }
        val rawText = result.stdout
        if (rawText.isBlank()) {
            throw ToolException(
                "uiautomator dump tidak menghasilkan file " +
                    "(cek logcat; kemungkinan environment Android tidak lengkap)"
            )
        }
        // Jaring pengaman kedua: walau stdout sudah dibersihkan di atas,
        // teks dump bisa saja masih mengandung preamble non-XML (output
        // uiautomator di ROM tertentu / isi file dump). Ekstrak substring
        // XML-nya saja sebelum diparse, disimpan, dan dikembalikan.
        return extractHierarchyXml(rawText) ?: throw ToolException(
            "XML hierarchy tidak ditemukan di output uiautomator dump " +
                "(${rawText.length} byte). Awal output: ${dumpSnippet(rawText)}"
        )
    }

    /** Parse semua node hierarchy; parent_clickable dari tumpukan kedalaman. */
    private fun parseUiNodes(xmlText: String): List<UiNode> {
        val nodes = mutableListOf<UiNode>()
        // Tumpukan clickable per kedalaman node yang sedang terbuka.
        val stack = mutableListOf<Boolean>()
        try {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xmlText))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "node") {
                    val clickable =
                        parser.getAttributeValue(null, "clickable") == "true"
                    val bounds = parser.getAttributeValue(null, "bounds") ?: ""
                    val parsed = parseBounds(bounds)
                    nodes += UiNode(
                        text = parser.getAttributeValue(null, "text") ?: "",
                        resourceId = parser.getAttributeValue(null, "resource-id") ?: "",
                        contentDesc = parser.getAttributeValue(null, "content-desc") ?: "",
                        className = parser.getAttributeValue(null, "class") ?: "",
                        clickable = clickable,
                        parentClickable = stack.any { it },
                        bounds = bounds,
                        center = if (parsed != null) {
                            intArrayOf((parsed[0] + parsed[2]) / 2, (parsed[1] + parsed[3]) / 2)
                        } else {
                            null
                        },
                    )
                    stack += clickable
                } else if (event == XmlPullParser.END_TAG && parser.name == "node") {
                    if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                }
                event = parser.next()
            }
        } catch (e: Exception) {
            throw ToolException(
                "XML hierarchy tidak bisa diparse: ${e.message}. " +
                    "Awal XML: ${dumpSnippet(xmlText)}"
            )
        }
        return nodes
    }

    private fun toolUiDump(args: JSONObject): JSONObject {
        val xmlText = dumpHierarchyXml()
        val nodes = parseUiNodes(xmlText)
        val clickable = JSONArray()
        for (node in nodes) {
            if (node.clickable && clickable.length() < 100) {
                clickable.put(
                    JSONObject()
                        .put("text", node.text)
                        .put("resource-id", node.resourceId)
                        .put("class", node.className)
                        .put("content-desc", node.contentDesc)
                        .put("bounds", node.bounds)
                        .put(
                            "center",
                            if (node.center != null) {
                                JSONArray(listOf(node.center[0], node.center[1]))
                            } else {
                                JSONObject.NULL
                            },
                        )
                )
            }
        }
        val dest = resolve("ui_dumps/ui-${stamp()}-${randomHex(3)}.xml")
        dest.parentFile?.mkdirs()
        dest.writeText(xmlText)
        commandLog.logNote(
            "ui_dump -> ${dest.absolutePath} (${xmlText.length} byte, " +
                "${nodes.size} node, ${clickable.length()} clickable)"
        )
        return JSONObject()
            .put("path", dest.absolutePath)
            .put("size", xmlText.length)
            .put("nodes", nodes.size)
            .put("clickable", clickable)
            .put("xml", truncate(xmlText))
    }

    private fun boolArg(args: JSONObject, name: String, default: Boolean): Boolean {
        if (!args.has(name) || args.isNull(name)) return default
        return args.opt(name) as? Boolean
            ?: throw ToolException("$name harus boolean")
    }

    private fun uiMatches(value: String, query: String, exact: Boolean): Boolean =
        if (exact) value == query else value.contains(query, ignoreCase = true)

    private fun toolUiFind(args: JSONObject): JSONObject {
        val query = (args.opt("query") as? String)?.takeIf { it.isNotEmpty() }
            ?: throw ToolException("query harus string tidak kosong")
        val exact = boolArg(args, "exact", false)
        val nodes = parseUiNodes(dumpHierarchyXml())
        val found = nodes.filter { node ->
            uiMatches(node.text, query, exact) ||
                uiMatches(node.contentDesc, query, exact) ||
                uiMatches(node.resourceId, query, exact)
        }
        val candidates = JSONArray()
        for (node in found.take(50)) candidates.put(node.toJson())
        commandLog.logNote(
            "ui_find \"$query\"${if (exact) " (exact)" else ""} -> ${found.size} kandidat"
        )
        return JSONObject()
            .put("query", query)
            .put("exact", exact)
            .put("count", found.size)
            .put("candidates", candidates)
            .put(
                "message",
                when {
                    found.isEmpty() -> "tidak ada elemen yang cocok dengan \"$query\""
                    found.size > 50 -> "menampilkan 50 dari ${found.size} kandidat"
                    else -> "${found.size} elemen cocok"
                },
            )
    }

    private fun toolUiTap(args: JSONObject): JSONObject {
        val fields = listOf(
            "text" to "text",
            "resource_id" to "resource-id",
            "content_desc" to "content-desc",
        ).filter { (arg, _) ->
            val v = args.opt(arg)
            v is String && v.isNotEmpty()
        }
        if (fields.size != 1) {
            throw ToolException(
                "isi tepat satu dari: text, resource_id, content_desc"
            )
        }
        val (argName, fieldName) = fields.first()
        val query = args.optString(argName)
        val exact = boolArg(args, "exact", false)
        val index = if (args.has("index") && !args.isNull("index")) {
            intArgStrict(args, "index")
        } else {
            null
        }
        val nodes = parseUiNodes(dumpHierarchyXml())
        val found = nodes.filter { node ->
            val value = when (argName) {
                "text" -> node.text
                "resource_id" -> node.resourceId
                else -> node.contentDesc
            }
            uiMatches(value, query, exact)
        }
        if (found.isEmpty()) {
            throw ToolException(
                "tidak ada elemen dengan $fieldName " +
                    (if (exact) "sama persis" else "mengandung") + " \"$query\""
            )
        }
        if (found.size > 1 && index == null) {
            val list = found.take(20).mapIndexed { i, node ->
                "[$i] text=\"${node.text}\" resource-id=\"${node.resourceId}\" " +
                    "content-desc=\"${node.contentDesc}\" bounds=${node.bounds}"
            }.joinToString("; ")
            throw ToolException(
                "${found.size} kandidat cocok dengan $fieldName \"$query\"; " +
                    "ulangi dengan index untuk memilih. Kandidat: $list"
            )
        }
        val chosenIndex = index ?: 0
        if (chosenIndex < 0 || chosenIndex >= found.size) {
            throw ToolException(
                "index $chosenIndex di luar jangkauan (kandidat ${found.size}, 0..${found.size - 1})"
            )
        }
        val node = found[chosenIndex]
        val center = node.center
            ?: throw ToolException(
                "elemen terpilih tidak punya bounds valid: ${node.bounds}"
            )
        com.arbdevai.devmcp.ScreenIndicator
            .ripple(context, center[0], center[1])
        val result = androidCmd(
            listOf("input", "tap", center[0].toString(), center[1].toString()), 15
        )
        val note = when {
            node.clickable -> "elemen clickable"
            node.parentClickable ->
                "elemen tidak clickable, parent-nya clickable; tap koordinat center elemen"
            else -> "elemen dan parent tidak clickable; tap koordinat center elemen"
        }
        commandLog.logNote(
            "ui_tap $fieldName=\"$query\" index=$chosenIndex -> " +
                "tap (${center[0]},${center[1]}) exit ${result.exitCode}"
        )
        if (result.exitCode != 0) {
            throw ToolException(
                "input tap gagal (exit ${result.exitCode}): ${result.stderr.trim()}"
            )
        }
        return JSONObject()
            .put("tapped", node.toJson())
            .put("index", chosenIndex)
            .put("candidates", found.size)
            .put("x", center[0])
            .put("y", center[1])
            .put("note", note)
            .put("exit_code", result.exitCode)
    }

    /**
     * Ekstrak substring XML hierarchy dari teks dump yang mungkin
     * mengandung preamble non-XML: mulai dari `<?xml` atau `<hierarchy`
     * (yang ditemukan lebih dulu) sampai `</hierarchy>` terakhir.
     * Null bila tidak ada substring XML yang utuh.
     */
    private fun extractHierarchyXml(raw: String): String? {
        val declIdx = raw.indexOf("<?xml")
        val hierIdx = raw.indexOf("<hierarchy")
        val start = when {
            declIdx >= 0 && hierIdx >= 0 -> minOf(declIdx, hierIdx)
            declIdx >= 0 -> declIdx
            else -> hierIdx
        }
        if (start < 0) return null
        val endTag = "</hierarchy>"
        val end = raw.lastIndexOf(endTag)
        if (end <= start) return null
        return raw.substring(start, end + endTag.length)
    }

    /** 200 karakter pertama teks dump, teredaksi, untuk pesan error. */
    private fun dumpSnippet(text: String): String =
        SecretRedactor.redact(text.take(200)).replace(Regex("\\s+"), " ").trim()

    private fun toolApp(args: JSONObject): JSONObject {
        val action = args.optString("action", "")
        if (action == "current") {
            val activities = androidCmd(listOf("dumpsys", "activity", "activities"), 30)
            for (line in activities.stdout.lineSequence()) {
                if ("topResumedActivity=" in line || "ResumedActivity:" in line) {
                    val parsed = parseActivityRecord(line)
                    if (parsed != null) {
                        return JSONObject()
                            .put("package", parsed.first)
                            .put("activity", parsed.second)
                            .put("source", "dumpsys activity")
                    }
                }
            }
            val windows = androidCmd(listOf("dumpsys", "window", "windows"), 30)
            for (line in windows.stdout.lineSequence()) {
                if ("mCurrentFocus" in line || "mFocusedApp" in line) {
                    val parsed = parseActivityRecord(line)
                    if (parsed != null) {
                        return JSONObject()
                            .put("package", parsed.first)
                            .put("activity", parsed.second)
                            .put("source", "dumpsys window")
                    }
                }
            }
            throw ToolException("tidak bisa menentukan app yang sedang tampil (dumpsys kosong?)")
        }
        if (action == "list") {
            val filter = args.optString("filter", "")
            val limit = if (args.has("limit") && !args.isNull("limit")) {
                intArgStrict(args, "limit")
            } else {
                100
            }
            if (limit < 1 || limit > 500) {
                throw ToolException("limit harus 1..500")
            }
            val launcherOnly = args.optBoolean("launcher_only", false)
            val pm = context.packageManager
            val launchers = launcherActivities(pm)
            val all = pm.getInstalledPackages(0)
            val rows = all.map { info ->
                val label = info.applicationInfo?.let {
                    pm.getApplicationLabel(it).toString()
                } ?: info.packageName
                Triple(info, label, apkSize(info))
            }.filter { (info, label, _) ->
                (filter.isEmpty() ||
                    info.packageName.contains(filter, ignoreCase = true) ||
                    label.contains(filter, ignoreCase = true)) &&
                    (!launcherOnly || launchers.containsKey(info.packageName))
            }.sortedBy { it.second.lowercase() }
            val apps = JSONArray()
            for ((info, label, size) in rows.take(limit)) {
                apps.put(
                    JSONObject()
                        .put("package", info.packageName)
                        .put("label", label)
                        .put("version_name", info.versionName ?: JSONObject.NULL)
                        .put("apk_size", size)
                        .put(
                            "launcher_activity",
                            launchers[info.packageName] ?: JSONObject.NULL,
                        )
                )
            }
            val filterNote = if (filter.isEmpty()) "" else " filter=$filter"
            commandLog.logNote(
                "app list$filterNote -> ${apps.length()} dari ${rows.size} app"
            )
            return JSONObject()
                .put("count", apps.length())
                .put("total", rows.size)
                .put("apps", apps)
        }
        if (action == "info") {
            val pkg = validatePackage(args.opt("package"))
            val pm = context.packageManager
            val info = try {
                pm.getPackageInfo(pkg, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                throw ToolException("package $pkg tidak terpasang")
            }
            val appInfo = info.applicationInfo
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
            commandLog.logNote("app info $pkg")
            return JSONObject()
                .put("package", info.packageName)
                .put(
                    "label",
                    appInfo?.let { pm.getApplicationLabel(it).toString() }
                        ?: info.packageName,
                )
                .put("version_name", info.versionName ?: JSONObject.NULL)
                .put("version_code", info.longVersionCode)
                .put("apk_size", apkSize(info))
                .put("apk_paths", JSONArray(apkPaths(info)))
                .put(
                    "launcher_activity",
                    launcherActivities(pm)[info.packageName] ?: JSONObject.NULL,
                )
                .put("first_install_time", info.firstInstallTime)
                .put(
                    "first_install_iso",
                    synchronized(iso) { iso.format(Date(info.firstInstallTime)) },
                )
                .put("last_update_time", info.lastUpdateTime)
                .put(
                    "last_update_iso",
                    synchronized(iso) { iso.format(Date(info.lastUpdateTime)) },
                )
                .put("target_sdk", appInfo?.targetSdkVersion ?: JSONObject.NULL)
                .put("min_sdk", appInfo?.minSdkVersion ?: JSONObject.NULL)
                .put("system_app", ((appInfo?.flags ?: 0) and
                    android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0)
        }
        if (action == "icon") {
            val pkg = validatePackage(args.opt("package"))
            val size = if (args.has("size") && !args.isNull("size")) {
                intArgStrict(args, "size")
            } else {
                192
            }
            if (size < 16 || size > 512) {
                throw ToolException("size harus 16..512")
            }
            val inline = args.optBoolean("inline", false)
            val pm = context.packageManager
            val appInfo = try {
                pm.getApplicationInfo(pkg, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                throw ToolException("package $pkg tidak terpasang")
            }
            val drawable = pm.getApplicationIcon(appInfo)
            val adaptive = drawable is AdaptiveIconDrawable
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            if (drawable is AdaptiveIconDrawable) {
                // Komposisi persis lapisan adaptive icon: background lalu
                // foreground, full-bleed seperti sebelum mask launcher.
                drawable.background?.let {
                    it.setBounds(0, 0, size, size)
                    it.draw(canvas)
                }
                drawable.foreground?.let {
                    it.setBounds(0, 0, size, size)
                    it.draw(canvas)
                }
            } else {
                // Ikon legacy: muat di dalam persegi, jaga rasio, di tengah.
                val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: size
                val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: size
                val scale = minOf(size.toFloat() / iw, size.toFloat() / ih)
                val w = (iw * scale).toInt().coerceAtLeast(1)
                val h = (ih * scale).toInt().coerceAtLeast(1)
                val left = (size - w) / 2
                val top = (size - h) / 2
                drawable.setBounds(left, top, left + w, top + h)
                drawable.draw(canvas)
            }
            val dest = File(baseDir, "icons/$pkg.png")
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw ToolException("menulis PNG ikon $pkg gagal")
                }
            }
            bitmap.recycle()
            val bytes = dest.length()
            commandLog.logNote(
                "app icon $pkg -> ${dest.absolutePath} ($bytes byte, " +
                    "${size}x$size, adaptive=$adaptive)"
            )
            val result = JSONObject()
                .put("package", pkg)
                .put("path", dest.absolutePath)
                .put("width", size)
                .put("height", size)
                .put("bytes", bytes)
                .put("adaptive", adaptive)
            if (inline) {
                result.put(
                    "base64",
                    Base64.encodeToString(dest.readBytes(), Base64.NO_WRAP),
                )
            }
            return result
        }
        if (action == "launch") {
            val pkg = validatePackage(args.opt("package"))
            val resolveResult = androidCmd(
                listOf(
                    "cmd", "package", "resolve-activity", "--brief",
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER", pkg,
                ),
                30,
            )
            val out = resolveResult.stdout + resolveResult.stderr
            if ("No activity found" in out) {
                throw ToolException("package $pkg tidak punya launcher activity")
            }
            val lines = out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val component = lines.lastOrNull() ?: ""
            if ("/" !in component) {
                throw ToolException(
                    "resolve-activity tidak mengembalikan komponen untuk $pkg: ${out.trim().take(300)}"
                )
            }
            val startResult = androidCmd(listOf("am", "start", "-n", component), 30)
            val out2 = (startResult.stdout + startResult.stderr).trim()
            if (startResult.exitCode != 0 || "Error" in out2) {
                throw ToolException("am start gagal (exit ${startResult.exitCode}): ${out2.take(500)}")
            }
            commandLog.logNote("app launch $component (exit ${startResult.exitCode})")
            return JSONObject()
                .put("package", pkg)
                .put("activity", component)
                .put("exit_code", startResult.exitCode)
                .put("output", truncate(out2))
        }
        throw ToolException("action harus 'current', 'list', 'info', 'icon', atau 'launch'")
    }

    /** Ukuran APK base + split, byte. */
    private fun apkSize(info: android.content.pm.PackageInfo): Long {
        val appInfo = info.applicationInfo ?: return 0
        var total = File(appInfo.sourceDir).length()
        appInfo.splitSourceDirs?.forEach { total += File(it).length() }
        return total
    }

    /** Path APK base + semua split, seperti `pm path`. */
    private fun apkPaths(info: android.content.pm.PackageInfo): List<String> {
        val appInfo = info.applicationInfo ?: return emptyList()
        val paths = mutableListOf(appInfo.sourceDir)
        appInfo.splitSourceDirs?.let { paths.addAll(it) }
        return paths
    }

    /**
     * Peta package -> komponen launcher activity ("pkg/activity")
     * dari satu query MAIN/LAUNCHER, bukan resolve per aplikasi.
     */
    private fun launcherActivities(pm: PackageManager): Map<String, String> {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val result = mutableMapOf<String, String>()
        for (resolve in pm.queryIntentActivities(intent, 0)) {
            val activity = resolve.activityInfo ?: continue
            val component = ComponentName(activity.packageName, activity.name)
            result.putIfAbsent(activity.packageName, component.flattenToString())
        }
        return result
    }

    private fun toolScreenrecord(args: JSONObject): JSONObject {
        val duration = if (args.has("duration") && !args.isNull("duration")) {
            intArgStrict(args, "duration")
        } else {
            10
        }
        if (duration < 1 || duration > 180) {
            throw ToolException("duration harus 1..180 detik")
        }
        val power = androidCmd(listOf("dumpsys", "power"), 15)
        val awake = "mWakefulness=Awake" in power.stdout
        val dest = resolve(
            args.optString("path", "").ifEmpty {
                "recordings/rec-${stamp()}-${randomHex(3)}.mp4"
            }
        )
        dest.parentFile?.mkdirs()
        val tmp = "/data/local/tmp/mcp-rec-${randomHex(4)}.mp4"
        val cmd = "/system/bin/screenrecord --time-limit $duration ${shellQuote(tmp)}; ec=\$?; " +
            "if [ \$ec -eq 0 ]; then cp ${shellQuote(tmp)} ${shellQuote(dest.absolutePath)} " +
            "&& chmod 666 ${shellQuote(dest.absolutePath)}; ec=\$?; fi; " +
            "rm -f ${shellQuote(tmp)}; exit \$ec"
        val result = RootExec.run(cmd, timeoutSec = (duration + 30).toLong())
        if (result.exitCode != 0) {
            throw ToolException(
                "screenrecord gagal (exit ${result.exitCode}): ${result.stderr.trim()}"
            )
        }
        if (!dest.isFile) throw ToolException("screenrecord tidak menghasilkan file")
        val size = dest.length()
        if (size < 1000) {
            throw ToolException("screenrecord menghasilkan file terlalu kecil ($size byte)")
        }
        val header = dest.inputStream().use { it.readNBytesCompat(12) }
        if (header.size < 12 || String(header.copyOfRange(4, 8), Charsets.US_ASCII) != "ftyp") {
            dest.delete()
            throw ToolException("screenrecord menghasilkan file bukan MP4")
        }
        commandLog.logNote(
            "screenrecord -> ${dest.absolutePath} ($size byte, $duration dtk, layar " +
                (if (awake) "nyala" else "MATI — rekaman hitam") + ")"
        )
        return JSONObject()
            .put("path", dest.absolutePath)
            .put("size", size)
            .put("duration", duration)
            .put("screen_on", awake)
    }

    private fun toolInstallApk(args: JSONObject): JSONObject {
        val file = resolve(args.optString("path", ""))
        if (!file.isFile) throw ToolException("file APK tidak ada: ${file.absolutePath}")
        if (!file.name.lowercase().endsWith(".apk")) {
            throw ToolException("file harus berekstensi .apk")
        }
        val size = file.length()
        if (size < 1000 || size > 500_000_000) {
            throw ToolException("ukuran APK tidak wajar: $size byte")
        }
        val magic = file.inputStream().use { it.readNBytesCompat(4) }
        if (!magic.contentEquals(ZIP_MAGIC)) {
            throw ToolException("file bukan APK valid (magic ZIP tidak cocok)")
        }
        val tmp = "/data/local/tmp/mcp-install-${randomHex(4)}.apk"
        val cmd = "cp ${shellQuote(file.absolutePath)} ${shellQuote(tmp)} && " +
            "chmod 644 ${shellQuote(tmp)} && " +
            "/system/bin/pm install ${shellQuote(tmp)}; ec=\$?; " +
            "rm -f ${shellQuote(tmp)}; exit \$ec"
        val result = RootExec.run(cmd, timeoutSec = 180)
        val out = (result.stdout + result.stderr).trim()
        val success = result.exitCode == 0 && "Success" in out
        commandLog.logNote(
            "install_apk ${file.name} ($size byte) -> " +
                (if (success) "Success" else "GAGAL") + ": ${out.take(200)}"
        )
        return JSONObject()
            .put("path", file.absolutePath)
            .put("size", size)
            .put("success", success)
            .put("exit_code", result.exitCode)
            .put("output", truncate(out))
    }

    private fun toolWake(args: JSONObject): JSONObject {
        val action = args.optString("action", "")
        if (action == "status") {
            val value = wakeGet()
            return JSONObject()
                .put("stay_on", (value ?: 0) != 0)
                .put("value", value ?: JSONObject.NULL)
        }
        val (target, want) = when (action) {
            "on" -> "7" to 7
            "off" -> "0" to 0
            else -> throw ToolException("action harus 'on', 'off', atau 'status'")
        }
        val result = androidCmd(
            listOf("settings", "put", "global", "stay_on_while_plugged_in", target), 15
        )
        if (result.exitCode != 0) {
            throw ToolException(
                "settings put gagal (exit ${result.exitCode}): ${result.stderr.trim()}"
            )
        }
        val got = wakeGet()
        if (got != want) {
            throw ToolException("stay_on tidak berubah seperti diminta (mau $want, terbaca $got)")
        }
        commandLog.logNote("wake $action (stay_on_while_plugged_in=$got)")
        return JSONObject().put("stay_on", (got ?: 0) != 0).put("value", got ?: JSONObject.NULL)
    }

    private fun wakeGet(): Int? {
        val result = androidCmd(
            listOf("settings", "get", "global", "stay_on_while_plugged_in"), 15
        )
        return result.stdout.trim().toIntOrNull()
    }

    // ------------------------------------------------------------------
    // Tool v0.4.1: device (torch/volume/brightness/lock).
    // Torch lewat CameraManager.setTorchMode; bila izin CAMERA belum
    // ada, beri ke diri sendiri via root (pm grant) lalu ulangi —
    // pola yang sama dengan appop clipboard. Brightness lewat
    // Settings.System; WRITE_SETTINGS diberi via root appops bila
    // canWrite masih false. Lock lewat root keyevent SLEEP (223),
    // bukan POWER (26) yang toggle dan bisa menyalakan layar.
    // ------------------------------------------------------------------

    private fun toolDevice(args: JSONObject): JSONObject {
        return when (val action = args.optString("action", "")) {
            "torch" -> deviceTorch(args)
            "volume" -> deviceVolume(args)
            "brightness" -> deviceBrightness(args)
            "lock" -> deviceLock()
            else -> throw ToolException(
                "action harus 'torch', 'volume', 'brightness', atau 'lock' " +
                    "(diterima: '$action')"
            )
        }
    }

    private fun deviceTorch(args: JSONObject): JSONObject {
        val on = args.opt("on") as? Boolean
            ?: throw ToolException("on harus boolean (true = senter nyala)")
        val cameraManager =
            context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = try {
            cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (e: Exception) {
            null
        } ?: throw ToolException("perangkat tidak punya senter kamera")
        registerTorchCallback(cameraManager)
        try {
            cameraManager.setTorchMode(cameraId, on)
        } catch (e: SecurityException) {
            // Izin CAMERA belum diberikan: beri ke diri sendiri via
            // root lalu ulangi sekali (app sideload root, bukan Play).
            RootExec.run(
                "pm grant ${context.packageName} android.permission.CAMERA",
                timeoutSec = 15,
            )
            try {
                cameraManager.setTorchMode(cameraId, on)
            } catch (e2: Exception) {
                throw ToolException(
                    "senter gagal diubah: ${e2.message}. Izin CAMERA " +
                        "sudah dicoba diberi via root; cek izin kamera " +
                        "DevMCP di pengaturan sistem."
                )
            }
        } catch (e: Exception) {
            throw ToolException("senter gagal diubah: ${e.message}")
        }
        torchOn = on
        commandLog.logNote("device torch -> ${if (on) "nyala" else "mati"}")
        return JSONObject()
            .put("action", "torch")
            .put("on", torchOn)
            .put("camera_id", cameraId)
    }

    /** Sinkronkan state senter bila diubah dari luar app. */
    private fun registerTorchCallback(cameraManager: CameraManager) {
        if (torchCallbackRegistered) return
        torchCallbackRegistered = true
        try {
            cameraManager.registerTorchCallback(
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        torchOn = enabled
                    }

                    override fun onTorchModeUnavailable(cameraId: String) {
                        torchOn = false
                    }
                },
                null,
            )
        } catch (e: Exception) {
            // Callback hanya sinkronisasi state; kegagalan tidak fatal.
        }
    }

    private fun deviceVolume(args: JSONObject): JSONObject {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val max = audio.getStreamMaxVolume(stream)
        if (args.has("level") && !args.isNull("level")) {
            val level = intArgStrict(args, "level")
            if (level < 0 || level > 100) {
                throw ToolException("level harus 0-100 persen")
            }
            val index = Math.round(level * max / 100.0f)
                .coerceIn(0, max)
            try {
                audio.setStreamVolume(stream, index, 0)
            } catch (e: SecurityException) {
                throw ToolException(
                    "volume gagal diubah: ${e.message}. Mode Jangan " +
                        "Ganggu (DND) mungkin mengunci perubahan volume."
                )
            }
            commandLog.logNote("device volume -> $level%")
        }
        val current = audio.getStreamVolume(stream)
        val percent = if (max > 0) Math.round(current * 100.0f / max) else 0
        return JSONObject()
            .put("action", "volume")
            .put("level", percent)
            .put("index", current)
            .put("max_index", max)
            .put("stream", "music")
    }

    private fun deviceBrightness(args: JSONObject): JSONObject {
        val resolver = context.contentResolver
        if (args.has("level") && !args.isNull("level")) {
            val level = intArgStrict(args, "level")
            if (level < 0 || level > 100) {
                throw ToolException("level harus 0-100 persen")
            }
            if (!android.provider.Settings.System.canWrite(context)) {
                // Beri WRITE_SETTINGS ke diri sendiri via root appops.
                RootExec.run(
                    "appops set ${context.packageName} WRITE_SETTINGS allow",
                    timeoutSec = 15,
                )
            }
            if (!android.provider.Settings.System.canWrite(context)) {
                throw ToolException(
                    "kecerahan gagal diubah: izin WRITE_SETTINGS belum " +
                        "ada walau sudah dicoba diberi via root. Beri " +
                        "izin \"Ubah pengaturan sistem\" untuk DevMCP " +
                        "di pengaturan sistem."
                )
            }
            // Mode manual supaya nilai tidak ditimpa kecerahan adaptif.
            android.provider.Settings.System.putInt(
                resolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
            )
            val value = Math.round(level * 255 / 100.0f).coerceIn(1, 255)
            val ok = android.provider.Settings.System.putInt(
                resolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
                value,
            )
            if (!ok) throw ToolException("kecerahan gagal ditulis ke Settings.System")
            commandLog.logNote("device brightness -> $level%")
        }
        val value = try {
            android.provider.Settings.System.getInt(
                resolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
            )
        } catch (e: Exception) {
            throw ToolException("kecerahan tidak terbaca: ${e.message}")
        }
        val mode = try {
            android.provider.Settings.System.getInt(
                resolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
            )
        } catch (e: Exception) {
            android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        }
        return JSONObject()
            .put("action", "brightness")
            .put("level", Math.round(value * 100.0f / 255))
            .put("value", value)
            .put(
                "mode",
                if (mode == android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
                    "otomatis"
                } else {
                    "manual"
                },
            )
    }

    private fun deviceLock(): JSONObject {
        val before = androidCmd(listOf("dumpsys", "power"), 15)
        val awakeBefore = "mWakefulness=Awake" in before.stdout
        if (!awakeBefore) {
            commandLog.logNote("device lock -> layar sudah mati/terkunci")
            return JSONObject()
                .put("action", "lock")
                .put("locked", true)
                .put("already_locked", true)
        }
        // KEYCODE_SLEEP (223): tidur/kunci, tidak toggle seperti POWER.
        val result = androidCmd(listOf("input", "keyevent", "223"), 15)
        if (result.exitCode != 0) {
            throw ToolException(
                "kunci layar gagal (exit ${result.exitCode}): " +
                    result.stderr.trim()
            )
        }
        Thread.sleep(400)
        val after = androidCmd(listOf("dumpsys", "power"), 15)
        val awakeAfter = "mWakefulness=Awake" in after.stdout
        commandLog.logNote(
            "device lock -> " +
                if (awakeAfter) "layar masih nyala sesudah keyevent" else "terkunci"
        )
        if (awakeAfter) {
            throw ToolException(
                "keyevent SLEEP terkirim tapi layar masih nyala; " +
                    "perangkat mungkin menolak kunci dari input root."
            )
        }
        return JSONObject()
            .put("action", "lock")
            .put("locked", true)
            .put("already_locked", false)
    }

    // ------------------------------------------------------------------
    // Tool v0.3.3 Bagian 1: clipboard, network.
    // Clipboard: Android 10+ hanya mengizinkan baca/tulis clipboard
    // untuk app yang sedang fokus / IME default, kecuali appop
    // READ_CLIPBOARD/WRITE_CLIPBOARD di-allow (bisa diset root lewat
    // appops). Jalur: ClipboardManager langsung -> bila kosong/gagal,
    // set appop allow via root -> ulangi sekali -> bila tetap tidak
    // dapat, bedakan clipboard kosong vs akses dibatasi lewat mode
    // appop + dumpsys clipboard, dan laporkan apa adanya. Tanpa
    // activity transparan (mengganggu user). Isi clipboard TIDAK
    // pernah masuk log; hanya action + panjang teks.
    // ------------------------------------------------------------------

    private fun clipboardManager(): ClipboardManager =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    /** Teks clipboard saat ini, atau null bila tidak ada/tidak terbaca. */
    private fun readClipboardText(): String? {
        val clip = try {
            clipboardManager().primaryClip
        } catch (e: Exception) {
            null
        } ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(context)?.toString()
    }

    /** Set appop clipboard allow untuk package ini lewat root. */
    private fun grantClipboardAppOps() {
        RootExec.run(
            "appops set ${context.packageName} READ_CLIPBOARD allow; " +
                "appops set ${context.packageName} WRITE_CLIPBOARD allow",
            timeoutSec = 15,
        )
    }

    /** Mode appop READ_CLIPBOARD ("allow"/"ignore"/...), null bila tak terbaca. */
    private fun clipboardReadAppOpMode(): String? {
        val result = RootExec.run(
            "appops get ${context.packageName} READ_CLIPBOARD", timeoutSec = 15
        )
        // Contoh output: "READ_CLIPBOARD: allow; time=+1m2s ago" atau
        // "No operations." bila belum pernah diset.
        val match = Regex("READ_CLIPBOARD:\\s*(\\w+)").find(result.stdout)
        return match?.groupValues?.get(1)
    }

    /**
     * True bila dumpsys clipboard (root) menunjukkan ada primary clip.
     * Dipakai membedakan clipboard kosong vs akses API dibatasi
     * sistem, supaya hasil kosong tidak menipu. Isi clip tidak
     * diparse/dikembalikan dari jalur ini, hanya keberadaannya.
     */
    private fun dumpsysHasPrimaryClip(): Boolean {
        val result = androidCmd(listOf("dumpsys", "clipboard"), 15)
        val out = result.stdout
        // Format AOSP: baris "Primary clip:" diikuti detail, atau
        // "mPrimaryClip=ClipData {...}" / "=null" pada versi lama.
        if ("mPrimaryClip=null" in out) return false
        if ("mPrimaryClip=" in out) return true
        val idx = out.indexOf("Primary clip:")
        if (idx < 0) return false
        val tail = out.substring(idx).lineSequence().drop(1)
            .map { it.trim() }.filter { it.isNotEmpty() }.firstOrNull()
        return tail != null && !tail.startsWith("null") &&
            !tail.startsWith("Primary clip owner")
    }

    private fun toolClipboard(args: JSONObject): JSONObject {
        val action = args.optString("action", "")
        if (action == "get") {
            var text = readClipboardText()
            if (text == null) {
                grantClipboardAppOps()
                text = readClipboardText()
            }
            if (text == null) {
                val mode = clipboardReadAppOpMode()
                if (mode != "allow" || dumpsysHasPrimaryClip()) {
                    commandLog.logNote("clipboard get -> akses dibatasi sistem")
                    throw ToolException(
                        "akses clipboard dibatasi sistem (Android 10+ hanya " +
                            "mengizinkan app yang sedang fokus/IME default; " +
                            "izin appop READ_CLIPBOARD sudah dicoba via root " +
                            "tapi clipboard tetap tidak terbaca dari background). " +
                            "Buka app DevMCP ke depan lalu ulangi, atau salin " +
                            "teksnya manual."
                    )
                }
                commandLog.logNote("clipboard get -> kosong (mungkin dibatasi background)")
                return JSONObject()
                    .put("text", JSONObject.NULL)
                    .put("length", 0)
                    .put("empty", true)
                    .put(
                        "note",
                        "clipboard terbaca kosong; dari background Android " +
                            "bisa membatasi baca clipboard (terbukti di " +
                            "LineageOS 21 walau appop allow), jadi kosong " +
                            "belum tentu benar-benar kosong. Buka app " +
                            "DevMCP ke depan layar untuk memastikan."
                    )
            }
            commandLog.logNote("clipboard get -> ${text.length} karakter")
            return JSONObject()
                .put("text", text)
                .put("length", text.length)
                .put("empty", text.isEmpty())
        }
        if (action == "set") {
            val text = args.opt("text") as? String
                ?: throw ToolException("text harus string")
            if (text.length > 100_000) {
                throw ToolException("text maksimal 100000 karakter")
            }
            grantClipboardAppOps()
            try {
                clipboardManager().setPrimaryClip(
                    ClipData.newPlainText("DevMCP", text)
                )
            } catch (e: Exception) {
                throw ToolException("set clipboard gagal: ${e.message}")
            }
            // Verifikasi baca balik WAJIB cocok. Tes live v0.3.3 di
            // LineageOS 21 user: set dari background ditolak diam-diam
            // ClipboardService walau appop WRITE_CLIPBOARD allow
            // (verified:false, get tetap kosong). Jadi baca balik yang
            // tidak cocok — termasuk null — adalah error jelas, bukan
            // sukses tidak terverifikasi. Teks kosong dikecualikan:
            // baca balik null/kosong memang hasil yang diharapkan.
            val back = readClipboardText()
            val verified = back == text || (text.isEmpty() && back.isNullOrEmpty())
            if (!verified) {
                commandLog.logNote("clipboard set -> tidak terbukti berubah (dibatasi background)")
                throw ToolException(
                    "set clipboard tidak terbukti berubah: Android " +
                        "membatasi tulis clipboard dari background " +
                        "(izin appop WRITE_CLIPBOARD via root sudah " +
                        "dicoba dan terbukti tidak tembus di ROM ini). " +
                        "Buka app DevMCP ke depan layar lalu ulangi; " +
                        "selama app di foreground set clipboard berfungsi."
                )
            }
            commandLog.logNote(
                "clipboard set -> ${text.length} karakter (terverifikasi)"
            )
            return JSONObject()
                .put("length", text.length)
                .put("verified", verified)
        }
        throw ToolException("action harus 'get' atau 'set'")
    }

    @Suppress("DEPRECATION") // WifiInfo: SSID/sinyal/link speed fallback
    private fun toolNetwork(args: JSONObject): JSONObject {
        val action = args.optString("action", "")
        if (action != "info") throw ToolException("action harus 'info'")
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        val network = cm.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        val type = when {
            caps == null -> "tidak ada"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "seluler"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "lainnya"
        }
        val linkProps = network?.let { cm.getLinkProperties(it) }
        val addresses = linkProps?.linkAddresses?.map { it.address } ?: emptyList()
        val ip = (addresses.firstOrNull { it is java.net.Inet4Address }
            ?: addresses.firstOrNull())?.hostAddress
        val gateway = linkProps?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway != null }
            ?.gateway?.hostAddress
        val dns = JSONArray()
        linkProps?.dnsServers?.forEach { dns.put(it.hostAddress) }

        // SSID/sinyal/link speed: dari API, SSID butuh izin lokasi di
        // Android 10+ (hasilnya "<unknown ssid>"), jadi jalur utama
        // root `dumpsys wifi` baris mWifiInfo; API jadi fallback
        // sinyal/link speed.
        var ssid: String? = null
        var signalDbm: Int? = null
        var linkSpeedMbps: Int? = null
        if (type == "wifi") {
            val dump = RootExec.run(
                "dumpsys wifi | grep -m1 'mWifiInfo'", timeoutSec = 20
            )
            val line = dump.stdout
            ssid = Regex("SSID:\\s*\"?([^,\"]+)\"?\\s*,\\s*BSSID:")
                .find(line)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
            signalDbm = Regex("RSSI:\\s*(-?\\d+)")
                .find(line)?.groupValues?.get(1)?.toIntOrNull()
            linkSpeedMbps = Regex("Link speed:\\s*(\\d+)\\s*Mbps")
                .find(line)?.groupValues?.get(1)?.toIntOrNull()
            if (signalDbm == null || linkSpeedMbps == null || ssid == null) {
                val info = (context.applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .connectionInfo
                if (info != null) {
                    if (signalDbm == null && info.rssi != -127) signalDbm = info.rssi
                    if (linkSpeedMbps == null && info.linkSpeed > 0) {
                        linkSpeedMbps = info.linkSpeed
                    }
                    if (ssid == null) {
                        ssid = info.ssid?.trim('"')
                            ?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
                    }
                }
            }
        }
        commandLog.logNote(
            "network info -> $type" +
                (ssid?.let { " ssid=$it" } ?: "") +
                (signalDbm?.let { " ${it}dBm" } ?: "")
        )
        return JSONObject()
            .put("type", type)
            .put("ssid", ssid ?: JSONObject.NULL)
            .put("ip", ip ?: JSONObject.NULL)
            .put("gateway", gateway ?: JSONObject.NULL)
            .put("dns", dns)
            .put("signal_dbm", signalDbm ?: JSONObject.NULL)
            .put("link_speed_mbps", linkSpeedMbps ?: JSONObject.NULL)
            .put("interface", linkProps?.interfaceName ?: JSONObject.NULL)
    }

    // ------------------------------------------------------------------
    // Tool v0.3.3 Bagian 2: process, archive.
    // ------------------------------------------------------------------

    private class ProcSample(
        val pid: Int,
        var name: String,
        val rssPages: Long,
        val cpuJiffies: Long,
    )

    /**
     * Dua snapshot /proc selang 1 detik, diparse di Kotlin (comm di
     * stat bisa mengandung spasi/kurung, jadi field dibaca sesudah
     * ')' terakhir). CPU% gaya top: 100% = satu core penuh (delta
     * proses / delta total semua core * jumlah core).
     *
     * v0.3.4 perbaikan kecepatan: versi lama menjalankan loop shell
     * per proses (cat + tr + echo = 3 fork x ~600 proses x 2
     * snapshot) dan TIMEOUT 30 detik di Helio G35 HP user. Sekarang
     * satu cat glob stat /proc per snapshot (glob diekspansi
     * shell, satu proses cat membaca semua file), jadi total hanya
     * segelintir fork; nama cmdline hanya dibaca untuk kandidat
     * teratas yang benar-benar ditampilkan (maks limit proses).
     */
    private fun toolProcess(args: JSONObject): JSONObject {
        val action = args.optString("action", "")
        if (action != "top") throw ToolException("action harus 'top'")
        val limit = if (args.has("limit") && !args.isNull("limit")) {
            intArgStrict(args, "limit")
        } else {
            15
        }
        if (limit < 1 || limit > 100) throw ToolException("limit harus 1..100")
        val snap = "cat /proc/[0-9]*/stat 2>/dev/null"
        val cmd = "echo PAGESIZE \$(getconf PAGESIZE 2>/dev/null || echo 4096); " +
            "echo CORES \$(nproc 2>/dev/null || echo 1); " +
            "echo SNAP1; grep '^cpu ' /proc/stat; $snap; " +
            "sleep 1; echo SNAP2; grep '^cpu ' /proc/stat; $snap"
        val result = RootExec.run(cmd, timeoutSec = 15)
        if (result.exitCode != 0 && result.stdout.isBlank()) {
            throw ToolException(
                "baca /proc gagal (exit ${result.exitCode}): ${result.stderr.trim()}"
            )
        }
        var pageSize = 4096L
        var cores = 1
        var section = 0
        var total1 = 0L
        var total2 = 0L
        val first = HashMap<Int, ProcSample>()
        val second = HashMap<Int, ProcSample>()
        for (rawLine in result.stdout.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("PAGESIZE ") ->
                    pageSize = line.removePrefix("PAGESIZE ").toLongOrNull() ?: 4096L
                line.startsWith("CORES ") ->
                    cores = line.removePrefix("CORES ").toIntOrNull() ?: 1
                line == "SNAP1" -> section = 1
                line == "SNAP2" -> section = 2
                line.startsWith("cpu ") -> {
                    val total = line.split(Regex("\\s+")).drop(1)
                        .sumOf { it.toLongOrNull() ?: 0L }
                    if (section == 1) total1 = total else total2 = total
                }
                section > 0 && line.isNotEmpty() && line[0].isDigit() -> {
                    // Baris stat: pid adalah field pertama.
                    val pid = line.substringBefore(' ').toIntOrNull() ?: continue
                    val sample = parseProcStat(pid, line, "") ?: continue
                    if (section == 1) first[pid] = sample else second[pid] = sample
                }
            }
        }
        if (second.isEmpty()) {
            throw ToolException("baca /proc tidak menghasilkan data proses")
        }
        val deltaTotal = (total2 - total1).coerceAtLeast(1)
        val rows = second.values.sortedByDescending { it.rssPages }.take(limit)
        // Nama cmdline hanya untuk baris yang ditampilkan (maks
        // limit proses), bukan semua proses di sistem.
        if (rows.isNotEmpty()) {
            val pids = rows.joinToString(" ") { it.pid.toString() }
            val names = RootExec.run(
                "for p in $pids; do echo \"PID \$p\"; " +
                    "tr '\\0' ' ' < /proc/\$p/cmdline 2>/dev/null; echo; done",
                timeoutSec = 10,
            )
            var currentPid: Int? = null
            for (rawLine in names.stdout.lineSequence()) {
                val line = rawLine.trim()
                if (line.startsWith("PID ")) {
                    currentPid = line.removePrefix("PID ").toIntOrNull()
                } else if (currentPid != null && line.isNotEmpty()) {
                    val cmdName = line.split(Regex("\\s+")).firstOrNull()
                        ?.takeIf { it.isNotEmpty() }
                    if (cmdName != null) {
                        rows.firstOrNull { it.pid == currentPid }?.name = cmdName
                    }
                    currentPid = null
                }
            }
        }
        val processes = JSONArray()
        for (proc in rows) {
            val before = first[proc.pid]
            val cpuPercent = if (before != null) {
                val delta = (proc.cpuJiffies - before.cpuJiffies).coerceAtLeast(0)
                Math.round(delta * 100.0 * cores / deltaTotal * 10) / 10.0
            } else {
                0.0
            }
            processes.put(
                JSONObject()
                    .put("pid", proc.pid)
                    .put("name", proc.name)
                    .put(
                        "rss_mb",
                        Math.round(proc.rssPages * pageSize / 1048576.0 * 10) / 10.0,
                    )
                    .put("cpu_percent", cpuPercent)
            )
        }
        commandLog.logNote(
            "process top -> ${processes.length()} dari ${second.size} proses"
        )
        return JSONObject()
            .put("count", processes.length())
            .put("total_processes", second.size)
            .put("cores", cores)
            .put("processes", processes)
    }

    /** Parse satu baris /proc/<pid>/stat + cmdline jadi ProcSample. */
    private fun parseProcStat(pid: Int, stat: String, cmdline: String): ProcSample? {
        val close = stat.lastIndexOf(')')
        val open = stat.indexOf('(')
        if (close < 0 || open < 0 || close <= open) return null
        val comm = stat.substring(open + 1, close)
        // Field sesudah comm: rest[0]=state(3), utime(14)=rest[11],
        // stime(15)=rest[12], rss(24)=rest[21] dalam satuan halaman.
        val rest = stat.substring(close + 1).trim().split(Regex("\\s+"))
        if (rest.size < 22) return null
        val utime = rest[11].toLongOrNull() ?: return null
        val stime = rest[12].toLongOrNull() ?: return null
        val rssPages = (rest[21].toLongOrNull() ?: 0L).coerceAtLeast(0)
        val cmdName = cmdline.trim().split(Regex("\\s+")).firstOrNull()
            ?.takeIf { it.isNotEmpty() }
        return ProcSample(
            pid = pid,
            name = cmdName ?: comm,
            rssPages = rssPages,
            cpuJiffies = utime + stime,
        )
    }

    private fun toolArchive(args: JSONObject): JSONObject {
        val action = args.optString("action", "")
        val pathArg = args.optString("path", "")
        if (pathArg.isEmpty()) throw ToolException("path kosong")
        val source = resolve(pathArg)
        return when (action) {
            "zip" -> archiveZip(source, args.optString("dest", ""))
            "unzip" -> archiveUnzip(source, args.optString("dest", ""))
            "hash" -> archiveHash(source)
            else -> throw ToolException("action harus 'zip', 'unzip', atau 'hash'")
        }
    }

    private fun archiveZip(source: File, destArg: String): JSONObject {
        if (!source.exists()) {
            throw ToolException("path tidak ada: ${source.absolutePath}")
        }
        val dest = if (destArg.isNotEmpty()) {
            resolve(destArg)
        } else {
            File(source.parentFile ?: baseDir, source.name + ".zip")
        }
        // Kumpulkan file dulu supaya batas dicek sebelum menulis apa pun.
        val files = mutableListOf<Pair<File, String>>()
        var totalBytes = 0L
        if (source.isFile) {
            files += source to source.name
            totalBytes = source.length()
        } else if (source.isDirectory) {
            val rootName = source.name
            source.walkTopDown().forEach { file ->
                if (file.isFile && file.absolutePath != dest.absolutePath) {
                    val rel = file.relativeTo(source).path
                    files += file to "$rootName/$rel"
                    totalBytes += file.length()
                }
            }
        } else {
            throw ToolException("path bukan file/folder: ${source.absolutePath}")
        }
        if (files.isEmpty()) {
            throw ToolException("tidak ada file untuk di-zip di ${source.absolutePath}")
        }
        if (files.size > ARCHIVE_MAX_ENTRIES) {
            throw ToolException(
                "terlalu banyak file (${files.size}, maks $ARCHIVE_MAX_ENTRIES)"
            )
        }
        if (totalBytes > ARCHIVE_MAX_BYTES) {
            throw ToolException(
                "total ukuran terlalu besar ($totalBytes byte, maks $ARCHIVE_MAX_BYTES)"
            )
        }
        dest.parentFile?.mkdirs()
        val buffer = ByteArray(64 * 1024)
        ZipOutputStream(FileOutputStream(dest).buffered()).use { zip ->
            for ((file, entryName) in files) {
                zip.putNextEntry(ZipEntry(entryName))
                FileInputStream(file).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        zip.write(buffer, 0, n)
                    }
                }
                zip.closeEntry()
            }
        }
        val size = dest.length()
        commandLog.logNote(
            "archive zip ${source.absolutePath} -> ${dest.absolutePath} " +
                "(${files.size} entri, $size byte)"
        )
        return JSONObject()
            .put("path", dest.absolutePath)
            .put("size", size)
            .put("entries", files.size)
            .put("source_bytes", totalBytes)
    }

    private fun archiveUnzip(source: File, destArg: String): JSONObject {
        if (!source.isFile) {
            throw ToolException("file zip tidak ada: ${source.absolutePath}")
        }
        val magic = source.inputStream().use { it.readNBytesCompat(4) }
        if (!magic.contentEquals(ZIP_MAGIC)) {
            throw ToolException("file bukan zip valid (magic ZIP tidak cocok)")
        }
        val dest = if (destArg.isNotEmpty()) {
            resolve(destArg)
        } else {
            val base = source.name.removeSuffix(".zip").removeSuffix(".ZIP")
                .ifEmpty { "hasil-unzip" }
            File(source.parentFile ?: baseDir, base)
        }
        dest.mkdirs()
        val destCanonical = dest.canonicalPath
        var entries = 0
        var totalBytes = 0L
        val buffer = ByteArray(64 * 1024)
        try {
            ZipInputStream(FileInputStream(source).buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries++
                    if (entries > ARCHIVE_MAX_ENTRIES) {
                        throw ToolException(
                            "terlalu banyak entri zip (maks $ARCHIVE_MAX_ENTRIES)"
                        )
                    }
                    // Zip slip: entri tidak boleh keluar folder tujuan.
                    val outFile = File(dest, entry.name)
                    if (!outFile.canonicalPath.startsWith(destCanonical + File.separator) &&
                        outFile.canonicalPath != destCanonical
                    ) {
                        throw ToolException(
                            "entri zip ditolak (keluar dari folder tujuan): ${entry.name}"
                        )
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val n = zip.read(buffer)
                                if (n < 0) break
                                totalBytes += n
                                if (totalBytes > ARCHIVE_MAX_BYTES) {
                                    throw ToolException(
                                        "hasil ekstrak terlalu besar " +
                                            "(maks $ARCHIVE_MAX_BYTES byte)"
                                    )
                                }
                                out.write(buffer, 0, n)
                            }
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (e: java.util.zip.ZipException) {
            throw ToolException("zip rusak/format salah: ${e.message}")
        }
        if (entries == 0) {
            throw ToolException("zip tidak berisi entri apa pun")
        }
        commandLog.logNote(
            "archive unzip ${source.absolutePath} -> ${dest.absolutePath} " +
                "($entries entri, $totalBytes byte)"
        )
        return JSONObject()
            .put("path", dest.absolutePath)
            .put("entries", entries)
            .put("size", totalBytes)
    }

    private fun archiveHash(source: File): JSONObject {
        if (!source.isFile) {
            throw ToolException("file tidak ada: ${source.absolutePath}")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(source).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        commandLog.logNote("archive hash ${source.absolutePath} -> sha256")
        return JSONObject()
            .put("path", source.absolutePath)
            .put("size", source.length())
            .put("sha256", hex)
    }

    // ------------------------------------------------------------------
    // ADB wireless ke HP lain (v0.4.0 Bagian 1): pair/connect/
    // disconnect/devices/shell lewat AdbWirelessManager (libadb).
    // Kode pairing tidak pernah masuk log.
    // ------------------------------------------------------------------

    private fun adbDeviceJson(device: AdbDevice): JSONObject = JSONObject()
        .put("serial", device.serial)
        .put("host", device.host)
        .put(
            "port",
            if (device.connectPort > 0) device.connectPort
            else device.pairingPort
        )
        .put("connect_port", device.connectPort)
        .put("pairing_port", device.pairingPort)
        .put("paired", device.paired)
        .put("connected", device.connected)
        .put("status", device.status)
        .put("last_seen_ms", device.lastSeenMs)
        .put("last_error", device.lastError ?: JSONObject.NULL)

    private fun adbArgPort(args: JSONObject, required: Boolean): Int? {
        if (!args.has("port") || args.isNull("port")) {
            if (required) throw ToolException("port wajib diisi")
            return null
        }
        return intArgStrict(args, "port")
    }

    private fun toolAdbPair(args: JSONObject): JSONObject {
        val host = args.optString("host", "")
        val port = adbArgPort(args, required = true)!!
        val code = args.optString("code", "")
        val device = try {
            AdbWirelessManager.pair(host, port, code)
        } catch (e: AdbWirelessException) {
            commandLog.logNote("adb pair ${host.trim()}:$port gagal")
            throw ToolException(e.message ?: "pairing ADB gagal")
        }
        commandLog.logNote(
            "adb pair ${device.host}:$port berhasil (sudah pair, " +
                "lanjut adb_connect ke port connect)"
        )
        return JSONObject()
            .put("paired", true)
            .put("device", adbDeviceJson(device))
            .put(
                "message",
                "Pairing berhasil. Sambungkan dengan adb_connect " +
                    "memakai port connect dari layar utama Wireless " +
                    "debugging HP satunya."
            )
    }

    private fun toolAdbConnect(args: JSONObject): JSONObject {
        val host = args.optString("host", "")
        val port = adbArgPort(args, required = true)!!
        val device = try {
            AdbWirelessManager.connect(host, port)
        } catch (e: AdbWirelessException) {
            commandLog.logNote("adb connect ${host.trim()}:$port gagal")
            throw ToolException(e.message ?: "connect ADB gagal")
        }
        commandLog.logNote("adb connect ${device.serial} tersambung")
        return JSONObject()
            .put("connected", true)
            .put("device", adbDeviceJson(device))
    }

    private fun toolAdbDisconnect(args: JSONObject): JSONObject {
        val serial = args.optString("serial", "").ifEmpty { null }
        val host = args.optString("host", "").ifEmpty { null }
        val port = adbArgPort(args, required = false)
        val disconnected = try {
            AdbWirelessManager.disconnect(serial, host, port)
        } catch (e: AdbWirelessException) {
            throw ToolException(e.message ?: "disconnect ADB gagal")
        }
        commandLog.logNote(
            if (disconnected.isEmpty()) {
                "adb disconnect: tidak ada perangkat terhubung"
            } else {
                "adb disconnect ${disconnected.joinToString(", ")}"
            }
        )
        return JSONObject()
            .put("disconnected", JSONArray(disconnected))
            .put("count", disconnected.size)
    }

    private fun toolAdbDevices(args: JSONObject): JSONObject {
        val devices = AdbWirelessManager.devices()
        val arr = JSONArray()
        for (device in devices) arr.put(adbDeviceJson(device))
        return JSONObject()
            .put("count", devices.size)
            .put(
                "connected_count",
                devices.count { it.connected }
            )
            .put("devices", arr)
    }

    private fun toolAdbShell(args: JSONObject): JSONObject {
        val command = args.optString("command", "")
        if (command.isEmpty()) throw ToolException("command kosong")
        checkDangerous(command)
        var timeout = if (args.has("timeout") && !args.isNull("timeout")) {
            intArgStrict(args, "timeout")
        } else {
            60
        }
        if (timeout <= 0) timeout = 60
        if (timeout > 300) timeout = 300
        val result = try {
            AdbWirelessManager.shell(
                command = command,
                serial = args.optString("serial", "").ifEmpty { null },
                host = args.optString("host", "").ifEmpty { null },
                port = adbArgPort(args, required = false),
                timeoutSec = timeout,
            )
        } catch (e: AdbWirelessException) {
            throw ToolException(e.message ?: "shell ADB gagal")
        }
        commandLog.logCommand(
            "adb shell ${result.serial}: $command",
            result.stdout,
            result.stderr,
            result.exitCode,
        )
        return JSONObject()
            .put("serial", result.serial)
            .put("stdout", truncate(result.stdout))
            .put("stderr", truncate(result.stderr))
            .put("exit_code", result.exitCode)
            .put("stdout_truncated", result.stdoutTruncated)
            .put("stderr_truncated", result.stderrTruncated)
    }

    private fun adbTimeout(args: JSONObject, defaultSec: Int, maxSec: Int): Int {
        var timeout = if (args.has("timeout") && !args.isNull("timeout")) {
            intArgStrict(args, "timeout")
        } else {
            defaultSec
        }
        if (timeout <= 0) timeout = defaultSec
        if (timeout > maxSec) timeout = maxSec
        return timeout
    }

    private fun toolAdbPush(args: JSONObject): JSONObject {
        val localArg = args.optString("local_path", "")
        if (localArg.isEmpty()) throw ToolException("local_path kosong")
        val remotePath = args.optString("remote_path", "")
        if (remotePath.isEmpty()) throw ToolException("remote_path kosong")
        val localFile = resolve(localArg)
        val result = try {
            AdbWirelessManager.push(
                localFile = localFile,
                remotePathRaw = remotePath,
                serial = args.optString("serial", "").ifEmpty { null },
                host = args.optString("host", "").ifEmpty { null },
                port = adbArgPort(args, required = false),
                timeoutSec = adbTimeout(args, 300, 1800),
            )
        } catch (e: AdbWirelessException) {
            throw ToolException(e.message ?: "push ADB gagal")
        }
        commandLog.logNote(
            "adb push ${result.localPath} -> ${result.serial}:" +
                "${result.remotePath} (${result.size} byte)"
        )
        return JSONObject()
            .put("serial", result.serial)
            .put("local_path", result.localPath)
            .put("remote_path", result.remotePath)
            .put("size", result.size)
    }

    private fun toolAdbPull(args: JSONObject): JSONObject {
        val remotePath = args.optString("remote_path", "")
        if (remotePath.isEmpty()) throw ToolException("remote_path kosong")
        val localArg = args.optString("local_path", "")
        val remoteName = remotePath.trimEnd('/').substringAfterLast('/')
            .ifEmpty { "hasil-pull" }
        val destFile = when {
            localArg.isEmpty() -> File(baseDir, remoteName)
            localArg.endsWith("/") -> File(resolve(localArg), remoteName)
            else -> {
                val resolved = resolve(localArg)
                if (resolved.isDirectory) File(resolved, remoteName)
                else resolved
            }
        }
        val result = try {
            AdbWirelessManager.pull(
                remotePathRaw = remotePath,
                destFile = destFile,
                serial = args.optString("serial", "").ifEmpty { null },
                host = args.optString("host", "").ifEmpty { null },
                port = adbArgPort(args, required = false),
                timeoutSec = adbTimeout(args, 300, 1800),
            )
        } catch (e: AdbWirelessException) {
            throw ToolException(e.message ?: "pull ADB gagal")
        }
        commandLog.logNote(
            "adb pull ${result.serial}:${result.remotePath} -> " +
                "${result.localPath} (${result.size} byte)"
        )
        return JSONObject()
            .put("serial", result.serial)
            .put("local_path", result.localPath)
            .put("remote_path", result.remotePath)
            .put("size", result.size)
    }

    private fun toolAdbInstall(args: JSONObject): JSONObject {
        val localArg = args.optString("local_path", "")
        if (localArg.isEmpty()) throw ToolException("local_path kosong")
        val localFile = resolve(localArg)
        if (!localFile.isFile) {
            throw ToolException("file APK tidak ada: ${localFile.absolutePath}")
        }
        if (!localFile.name.lowercase().endsWith(".apk")) {
            throw ToolException("file harus berekstensi .apk: ${localFile.name}")
        }
        val magic = localFile.inputStream().use { it.readNBytesCompat(4) }
        if (!magic.contentEquals(ZIP_MAGIC)) {
            throw ToolException("file bukan APK valid (magic ZIP tidak cocok)")
        }
        val result = try {
            AdbWirelessManager.install(
                localFile = localFile,
                serial = args.optString("serial", "").ifEmpty { null },
                host = args.optString("host", "").ifEmpty { null },
                port = adbArgPort(args, required = false),
                timeoutSec = adbTimeout(args, 300, 1800),
            )
        } catch (e: AdbWirelessException) {
            commandLog.logNote(
                "adb install ${localFile.absolutePath} gagal"
            )
            throw ToolException(e.message ?: "install ADB gagal")
        }
        commandLog.logNote(
            "adb install ${result.localPath} -> ${result.serial} " +
                "berhasil (${result.size} byte)"
        )
        return JSONObject()
            .put("serial", result.serial)
            .put("local_path", result.localPath)
            .put("size", result.size)
            .put("success", true)
            .put("stdout", truncate(result.stdout))
            .put("stderr", truncate(result.stderr))
            .put("exit_code", result.exitCode)
    }

    private fun toolAdbScreencap(args: JSONObject): JSONObject {
        val formatRaw = args.optString("format", "png").lowercase()
        val format = when (formatRaw) {
            "png" -> "png"
            "jpeg", "jpg" -> "jpeg"
            else -> throw ToolException("format harus 'png' atau 'jpeg'")
        }
        val maxWidth = if (args.has("max_width") && !args.isNull("max_width")) {
            intArgStrict(args, "max_width")
        } else {
            null
        }
        if (maxWidth != null && (maxWidth < 100 || maxWidth > 10000)) {
            throw ToolException("max_width harus 100..10000")
        }
        val quality = if (args.has("quality") && !args.isNull("quality")) {
            intArgStrict(args, "quality")
        } else {
            70
        }
        if (quality < 1 || quality > 100) {
            throw ToolException("quality harus 1..100")
        }
        val captured = try {
            AdbWirelessManager.screencapPng(
                serial = args.optString("serial", "").ifEmpty { null },
                host = args.optString("host", "").ifEmpty { null },
                port = adbArgPort(args, required = false),
                timeoutSec = adbTimeout(args, 60, 300),
            )
        } catch (e: AdbWirelessException) {
            throw ToolException(e.message ?: "screencap ADB gagal")
        }
        val png = captured.pngBytes
        if (png.size < PNG_MAGIC.size ||
            !png.copyOfRange(0, PNG_MAGIC.size).contentEquals(PNG_MAGIC)
        ) {
            throw ToolException(
                "screencap ${captured.serial} menghasilkan file bukan PNG"
            )
        }
        val ext = if (format == "jpeg") "jpg" else "png"
        val dest = resolve(
            args.optString("path", "").ifEmpty {
                "screencaps/adb-screencap-${stamp()}-${randomHex(3)}.$ext"
            }
        )
        dest.parentFile?.mkdirs()
        var width = 0
        var height = 0
        if (format == "png" && maxWidth == null) {
            dest.writeBytes(png)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(png, 0, png.size, opts)
            width = opts.outWidth
            height = opts.outHeight
        } else {
            val original = BitmapFactory.decodeByteArray(png, 0, png.size)
                ?: throw ToolException(
                    "screencap PNG ${captured.serial} tidak bisa didekode"
                )
            val scaled = if (maxWidth != null && original.width > maxWidth) {
                val targetHeight =
                    (original.height.toLong() * maxWidth / original.width)
                        .toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(original, maxWidth, targetHeight, true)
            } else {
                original
            }
            width = scaled.width
            height = scaled.height
            FileOutputStream(dest).use { out ->
                val ok = if (format == "jpeg") {
                    scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                } else {
                    scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                if (!ok) {
                    throw ToolException("kompres screencap ADB ke $format gagal")
                }
            }
            if (scaled !== original) scaled.recycle()
            original.recycle()
        }
        val size = dest.length()
        commandLog.logNote(
            "adb screencap ${captured.serial} -> ${dest.absolutePath} " +
                "($size byte, $format ${width}x$height)"
        )
        return JSONObject()
            .put("serial", captured.serial)
            .put("path", dest.absolutePath)
            .put("size", size)
            .put("format", format)
            .put("width", width)
            .put("height", height)
    }

    /** Jalankan binary /system/bin lewat root shell, argumen di-quote satu-satu. */
    private fun androidCmd(argv: List<String>, timeoutSec: Long): ExecResult {
        val full = listOf("/system/bin/${argv.first()}") + argv.drop(1)
        return RootExec.run(full.joinToString(" ") { shellQuote(it) }, timeoutSec)
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    /** Integer ketat seperti isinstance(int) Python: Double/Boolean ditolak. */
    private fun intArgStrict(args: JSONObject, name: String): Int {
        return when (val value = args.opt(name)) {
            is Int -> value
            is Long -> {
                if (value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                    value.toInt()
                } else {
                    throw ToolException("$name harus integer")
                }
            }
            else -> throw ToolException("$name harus integer")
        }
    }

    private fun inputCoord(args: JSONObject, name: String): Int {
        val value = intArgStrict(args, name)
        if (value < 0 || value > 10000) {
            throw ToolException("$name harus 0..10000")
        }
        return value
    }

    private fun inputKeyArg(key: Any?): String {
        return when (key) {
            is Int, is Long -> {
                val n = (key as Number).toLong()
                if (n in 0..255) n.toString()
                else throw ToolException("key angka harus 0..255")
            }
            is String -> {
                val s = key.trim()
                if (s.isNotEmpty() && s.all { it.isDigit() }) {
                    val n = s.toLongOrNull()
                    if (n != null && n in 0..255) return n.toString()
                    throw ToolException("key angka harus 0..255")
                }
                var name = s.uppercase()
                if (name.startsWith("KEYCODE_")) name = name.removePrefix("KEYCODE_")
                if (name.length == 1 && name[0].isLetterOrDigit()) {
                    return "KEYCODE_$name"
                }
                if (name in INPUT_KEY_NAMES) return "KEYCODE_$name"
                throw ToolException("key tidak dikenal: $key")
            }
            else -> throw ToolException("key harus angka atau nama key")
        }
    }

    private fun parseBounds(bounds: String): IntArray? {
        return try {
            val parts = bounds.replace("][", ",").trim('[', ']').split(",")
            if (parts.size != 4) return null
            IntArray(4) { parts[it].trim().toInt() }
        } catch (e: Exception) {
            null
        }
    }

    private fun validatePackage(pkg: Any?): String {
        if (pkg !is String || !PACKAGE_RE.matches(pkg)) {
            throw ToolException(
                "package harus nama package Android yang valid (mis. com.whatsapp)"
            )
        }
        return pkg
    }

    private fun parseActivityRecord(line: String): Pair<String, String>? {
        val match = ACTIVITY_RE.find(line) ?: return null
        val pkg = match.groupValues[1]
        var act = match.groupValues[2]
        if (act.startsWith(".")) act = pkg + act
        return pkg to act
    }

    // ------------------------------------------------------------------
    // Helper
    // ------------------------------------------------------------------

    private fun resolve(path: String): File {
        val file = File(path)
        return if (file.isAbsolute) file else File(baseDir, path)
    }

    private fun resolveCwd(cwd: String): File {
        if (cwd.isEmpty()) return baseDir
        val dir = resolve(cwd)
        return if (dir.isDirectory) dir else baseDir
    }

    private fun checkDangerous(command: String) {
        // Guard yang sama dengan server lama: hanya typo katastrofik ini
        // yang ditolak, sisanya bebas karena user memberi keleluasaan penuh.
        if (command.replace("  ", " ").contains("rm -rf /") ||
            command.trim() in listOf("rm -rf /", "rm -rf /*")
        ) {
            throw ToolException("ditolak: rm -rf /")
        }
    }

    private fun truncate(text: String): String {
        return if (text.length > MAX_OUTPUT) {
            text.substring(0, MAX_OUTPUT) + "\n...[dipotong, total ${text.length} karakter]"
        } else {
            text
        }
    }

    /** Seperti Python str.splitlines() untuk teks \n: baris kosong terakhir dibuang. */
    private fun splitLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val parts = text.split("\n")
        return if (parts.last().isEmpty()) parts.dropLast(1) else parts
    }

    private fun countLines(text: String): Int = splitLines(text).size


    // ------------------------------------------------------------------
    // Tool v0.6.0: overlay (panel arahan melayang)
    // ------------------------------------------------------------------

    private fun toolOverlay(args: JSONObject): JSONObject {
        val action = args.optString("action", "")
        return when (action) {
            "status" -> overlayStatusJson()
            "show" -> overlayShow(args)
            "hide" -> {
                com.arbdevai.devmcp.OverlayService.hide()
                commandLog.logNote("overlay hide")
                overlayStatusJson().put("action", "hide")
            }
            "set_message" -> overlaySetMessage(args)
            "replies" -> {
                val drain = if (args.has("drain") && !args.isNull("drain")) {
                    args.optBoolean("drain", true)
                } else {
                    true
                }
                val replies = OverlayStore.readReplies(drain)
                val arr = JSONArray()
                for (reply in replies) {
                    arr.put(
                        JSONObject()
                            .put("id", reply.id)
                            .put("ts_ms", reply.tsMs)
                            .put("kind", reply.kind)
                            .put("text", reply.text)
                    )
                }
                commandLog.logNote(
                    "overlay replies dibaca: ${replies.size} balasan" +
                        if (drain) " (antrean dikosongkan)" else " (intip)"
                )
                JSONObject()
                    .put("action", "replies")
                    .put("count", replies.size)
                    .put("drained", drain)
                    .put("replies", arr)
                    .put("pending", OverlayStore.pendingReplyCount())
            }
            "session_end" -> {
                val state = com.arbdevai.devmcp.ScreenIndicator
                    .sessionEnd(context)
                commandLog.logNote(
                    "overlay session_end: sesi kendali layar " +
                        "ditutup agen (keadaan $state)"
                )
                overlayStatusJson()
                    .put("action", "session_end")
                    .put("indicator_state", state)
            }
            "clear_replies" -> {
                val cleared = OverlayStore.clearReplies()
                commandLog.logNote("overlay antrean balasan dikosongkan: $cleared")
                JSONObject()
                    .put("action", "clear_replies")
                    .put("cleared", cleared)
                    .put("pending", 0)
            }
            else -> throw ToolException(
                "action overlay tidak dikenal: '$action'. Pakai " +
                    "show, hide, set_message, replies, clear_replies, " +
                    "status, atau session_end."
            )
        }
    }

    private fun overlayStatusJson(): JSONObject {
        val granted = com.arbdevai.devmcp.OverlayService.canDraw(context)
        return JSONObject()
            .put("action", "status")
            .put("permission_granted", granted)
            .put("visible", OverlayStore.visible.value)
            .put("minimized", OverlayStore.isMinimized())
            .put("has_message", OverlayStore.message.isNotEmpty())
            .put("has_code", OverlayStore.code.isNotEmpty())
            .put("unread", OverlayStore.unread)
            .put("replies_pending", OverlayStore.pendingReplyCount())
            .put(
                "indicator_enabled",
                com.arbdevai.devmcp.ScreenIndicator.isEnabled(context),
            )
            .put(
                "indicator_state",
                com.arbdevai.devmcp.ScreenIndicator.stateName(context),
            )
            .put(
                "indicator_paused",
                com.arbdevai.devmcp.ScreenIndicator.isPaused(),
            )
            .put("reply_status", OverlayStore.replyStatus.name.lowercase())
            .put("reply_status_at_ms", OverlayStore.replyStatusAtMs)
            .put("replies_dropped", OverlayStore.droppedReplies)
    }

    private fun overlayMessageArg(args: JSONObject, required: Boolean): String? {
        if (!args.has("message") || args.isNull("message")) {
            if (required) {
                throw ToolException("argumen message wajib diisi untuk set_message")
            }
            return null
        }
        val message = args.optString("message", "")
        if (message.length > 20000) {
            throw ToolException(
                "message terlalu panjang: ${message.length} karakter, maks 20000"
            )
        }
        return message
    }

    private fun overlayCodeArg(args: JSONObject): String? {
        if (!args.has("code") || args.isNull("code")) return null
        val code = args.optString("code", "")
        if (code.length > 100000) {
            throw ToolException(
                "code terlalu panjang: ${code.length} karakter, maks 100000"
            )
        }
        return code
    }

    private fun overlayShow(args: JSONObject): JSONObject {
        val message = overlayMessageArg(args, required = false)
        val code = overlayCodeArg(args)
        if (!com.arbdevai.devmcp.OverlayService.canDraw(context)) {
            throw ToolException(
                "panel arahan tidak bisa ditampilkan: izin tampil " +
                    "di atas aplikasi lain belum aktif. Minta user " +
                    "mengaktifkannya di DevMCP tab Pengaturan > " +
                    "Panel arahan > Beri izin tampil di atas " +
                    "aplikasi lain, lalu nyalakan untuk DevMCP."
            )
        }
        if (message != null || code != null) {
            OverlayStore.setMessage(message ?: OverlayStore.message, code)
        }
        if (!com.arbdevai.devmcp.OverlayService.show(context, expand = true)) {
            throw ToolException(
                "panel arahan gagal ditampilkan: Android menolak " +
                    "memulai layanan panel dari background. Minta " +
                    "user membuka DevMCP lalu ketuk Tampilkan panel " +
                    "di Pengaturan > Panel arahan sekali."
            )
        }
        commandLog.logNote(
            "overlay show" +
                (if (message != null) ", arahan ${message.length} karakter" else "") +
                (if (code != null) ", code ${code.length} karakter" else "")
        )
        return overlayStatusJson()
            .put("action", "show")
            .put("visible", true)
            .put("minimized", false)
    }

    private fun overlaySetMessage(args: JSONObject): JSONObject {
        val message = overlayMessageArg(args, required = true) ?: ""
        val code = overlayCodeArg(args)
        OverlayStore.setMessage(message, code)
        val granted = com.arbdevai.devmcp.OverlayService.canDraw(context)
        // Panel belum tampil: tampilkan (tetap gelembung + badge
        // bila user sedang meminimize). Izin belum ada: arahan
        // tetap tersimpan dan muncul saat user mengaktifkan izin
        // lalu menampilkan panel.
        var startedNow = false
        if (granted && !OverlayStore.visible.value) {
            startedNow =
                com.arbdevai.devmcp.OverlayService.show(context, expand = false)
        }
        commandLog.logNote(
            "overlay arahan baru ${message.length} karakter" +
                (if (code != null) ", code ${code.length} karakter" else "") +
                if (granted) "" else " (izin overlay belum aktif, tersimpan)"
        )
        val out = overlayStatusJson().put("action", "set_message")
        if (startedNow) out.put("visible", true)
        if (!granted) {
            out.put(
                "note",
                "Arahan tersimpan tetapi panel belum bisa tampil: " +
                    "izin tampil di atas aplikasi lain belum aktif. " +
                    "Minta user mengaktifkannya di DevMCP tab " +
                    "Pengaturan > Panel arahan."
            )
        }
        return out
    }

    companion object {
        private const val MAX_OUTPUT = 20000
        // State senter terakhir (v0.4.1), disinkronkan TorchCallback;
        // Tools dibuat ulang tiap Start jadi state di companion.
        @Volatile
        private var torchOn = false
        @Volatile
        private var torchCallbackRegistered = false
        private const val MAX_FILE = 50000
        private const val CHUNK_DEFAULT = 32768
        private const val CHUNK_MAX = 1048576
        private const val ARCHIVE_MAX_ENTRIES = 20000
        private const val ARCHIVE_MAX_BYTES = 2_000_000_000L
        private val PNG_MAGIC = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        private val PACKAGE_RE = Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+$")
        private val ACTIVITY_RE = Regex("([a-z][a-z0-9_.]*)/([^\\s}]+)")
        private val INPUT_KEY_NAMES = (
            "HOME BACK MENU SEARCH APP_SWITCH POWER SLEEP WAKEUP " +
                "VOLUME_UP VOLUME_DOWN VOLUME_MUTE MUTE ENTER TAB SPACE DEL ESCAPE " +
                "DPAD_UP DPAD_DOWN DPAD_LEFT DPAD_RIGHT DPAD_CENTER CAMERA CALL ENDCALL " +
                "MEDIA_PLAY MEDIA_PAUSE MEDIA_PLAY_PAUSE MEDIA_NEXT MEDIA_PREVIOUS " +
                "MEDIA_STOP MEDIA_RECORD MEDIA_EJECT HEADSETHOOK NOTIFICATION SYSRQ BREAK " +
                "MOVE_HOME MOVE_END PAGE_UP PAGE_DOWN INSERT FORWARD FORWARD_DEL " +
                "BRIGHTNESS_UP BRIGHTNESS_DOWN ASSIST VOICE_ASSIST WINDOW GUIDE DVR " +
                "TV_POWER TV_INPUT STB_POWER STB_INPUT TV CALENDAR CONTACTS MUSIC " +
                "CALCULATOR CUT COPY PASTE ENVELOPE EXPLORER FUNCTION " +
                "META_LEFT META_RIGHT CTRL_LEFT CTRL_RIGHT ALT_LEFT ALT_RIGHT " +
                "SHIFT_LEFT SHIFT_RIGHT CAPS_LOCK NUM_LOCK SCROLL_LOCK " +
                "F1 F2 F3 F4 F5 F6 F7 F8 F9 F10 F11 F12 " +
                "PLUS MINUS EQUALS AT STAR POUND COMMA PERIOD SEMICOLON SLASH " +
                "GRAVE APOSTROPHE LEFT_BRACKET RIGHT_BRACKET BACKSLASH " +
                "STEM_PRIMARY STEM_1 STEM_2 STEM_3 " +
                "NAVIGATE_PREVIOUS NAVIGATE_NEXT NAVIGATE_IN NAVIGATE_OUT MEDIA_TOP_MENU " +
                "PAIRING PROG_RED PROG_GREEN PROG_YELLOW PROG_BLUE CHANNEL_UP CHANNEL_DOWN " +
                "0 1 2 3 4 5 6 7 8 9 " +
                "A B C D E F G H I J K L M N O P Q R S T U V W X Y Z"
            ).split(" ").toSet()

        private fun prop(type: String, description: String?): JSONObject {
            val obj = JSONObject().put("type", type)
            if (description != null) obj.put("description", description)
            return obj
        }

        private fun schema(
            properties: Map<String, JSONObject>,
            required: List<String>,
        ): JSONObject {
            val props = JSONObject()
            for ((key, value) in properties) props.put(key, value)
            val obj = JSONObject()
                .put("type", "object")
                .put("properties", props)
            if (required.isNotEmpty()) {
                obj.put("required", JSONArray(required))
            }
            return obj
        }
    }
}

/** Baca sampai [count] byte (pengganti InputStream.readNBytes, API 33+). */
private fun java.io.InputStream.readNBytesCompat(count: Int): ByteArray {
    val buf = ByteArray(count)
    var read = 0
    while (read < count) {
        val n = read(buf, read, count - read)
        if (n < 0) break
        read += n
    }
    return if (read == count) buf else buf.copyOf(read)
}
