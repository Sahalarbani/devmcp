# STATE DevMCP

## Status

- v0.7.5 (vc27): indikator kendali layar varian A (acc user
  2026-12-28; keluhan: saat agen memakai layar HP tidak ada tanda,
  user bingung masih dipakai atau sudah selesai). Pill kecil di
  atas tengah + ripple di titik sentuh HANYA untuk aksi yang
  memerlukan layar (input, ui_tap, app launch, screencap,
  screenrecord, ui_dump/ui_find, device lock, wake on);
  kerja latar belakang (exec, file, install, ADB HP lain, dll)
  tanpa indikator sama sekali. Tiga keadaan: aktif, jeda mikir
  (redup + hitung mundur lease 90 detik sejak aksi layar
  terakhir), selesai ("HP bebas" 2 detik lalu hilang); lease
  habis sendiri = selesai (anti-nyangkut). Tap pill = jeda
  kendali layar (tool layar ditolak pesan jelas, latar belakang
  tetap jalan), tap lagi = lanjut. Screencap menyembunyikan
  indikator sesaat (screenshot bersih), screenrecord pill tetap
  tampil. Toggle "Indikator kendali layar" default ON di
  Pengaturan > Panel arahan, ikut export/import backup. Tool
  overlay action baru session_end (total tetap 35): agen wajib
  memanggilnya sesudah selesai kerja layar. Klasifikasi + lease
  murni di core/ScreenAction.kt dengan unit test; window overlay
  dikelola ScreenIndicator.kt + ScreenRippleView.kt (bukan
  service, izin sama dengan panel arahan). CI hijau; belum
  terbukti di HP — tes: update in-app, minta agen tap/scroll/
  screenshot, pill + ripple tampil, exec tidak memunculkan,
  tap pill menjeda, session_end menampilkan HP bebas.
  Syarat tambahan user hari yang sama, masuk rilis ini juga:
  (1) trigger jalur exec: exec/exec_bg berisi input/am start/
  monkey LAUNCHER/screencap/screenrecord/uiautomator dump ikut
  menyalakan indikator + ripple koordinat terparse; echo/grep/cat
  yang hanya menyebut kata layar tidak menyalakan (deteksi
  perintah pertama per segmen shell; perintah dinamis/script
  file di luar jangkauan deteksi string). (2) Anti lupa mati:
  lease habis -> selesai -> window dilepas tanpa session_end
  (unit test state machine), server Stop/service mati melepas
  semua window (ScreenIndicator.forceStop), panel arahan
  auto-minimize jadi gelembung sesudah 10 menit tanpa aktivitas
  kecuali user mengetik. (3) Balasan panel tidak dijawab: akar
  dari code = balasan hanya antre, tidak ada sinyal balik; panel
  kini menampilkan Terkirim HH:MM menunggu / Dibaca HH:MM
  (replies drain), health membawa overlay_replies_pending, skill
  mewajibkan cek replies di awal sesi + sesudah set_message.
  Audit hilang balasan: antrean persisten (restart aman), drain
  atomik, >100 tertua terbuang kini tercatat log +
  replies_dropped (dulu diam-diam), clear_replies eksplisit agen
  kini terlihat di panel. (4) Rotasi layar suka aktif: akar
  TIDAK terbukti (grep code DevMCP bersih dari setting rotasi;
  hipotesis tile QS kena tap / exec agen / app memaksa orientasi
  belum dibedakan), mitigasi guard sesi: snapshot rotasi awal
  sesi, berubah selama sesi = dikembalikan di akhir sesi +
  logNote, exec pengubah rotasi terdeteksi + peringatan, user
  menjeda = tidak dikembalikan paksa.
- v0.7.4 (vc26): perbaikan discovery ADB wireless sesudah kejadian
  vivo V2310 2026-12-24 (pairing terdeteksi + berhasil 2x, port
  connect tidak pernah terdeteksi, user terpaksa isi manual).
  AdbDiscovery sekarang mencatat semua peristiwa found/lost/resolve
  mentah (dulu ConnectDisc kosong total di log, tidak bisa
  dibedakan layanan tidak ditemukan vs resolve gagal), resolve
  diantre satu-satu dengan listener baru per percobaan + retry
  backoff 1/2/4/8 detik + watchdog timeout 10 detik + generation
  guard callback sesi lama, MulticastLock dilepas di semua jalur
  berhenti/gagal (dulu bocor). Sesudah pairing berhasil, discovery
  connect di-restart sekali untuk query ulang lalu ditunggu maks
  15 detik (dulu hanya menunggu StateFlow 8 detik). CI hijau;
  belum terbukti di HP — tes: update in-app, nyalakan discovery,
  pairing HP lain, port connect ketemu otomatis atau baca log
  ConnectDisc baru.
- v0.7.3 (vc25): transisi halaman diperbaiki (screenshot user
  v0.7.2: halaman sebelah bocor ngintip dari tepi kanan saat
  geser, animasi menyamping dinilai kuno). Penyebab dari code:
  HorizontalPager memang menampilkan halaman tetangga selama
  geser, diperparah efek parallax translationX 36dp + scale
  mengecil yang membuka celah tepi, beyondViewportPageCount=1
  ikut men-compose tetangga. Sekarang pager dibuang: satu
  halaman tampil penuh ter-clip (clipToBounds), transisi
  fade-through (keluar fade+scale 0,98, masuk fade+scale dari
  0,96 spring damping 0,86), geser horizontal tetap memicu
  pindah tab dengan ambang 72dp, tap navbar + back ke Dashboard
  transisi sama, indikator pill navbar meluncur spring sinkron.
  Alpha/scale saja, ringan Helio G35. Nol regresi gestur
  back/predictive/saklar ADB/fungsi/setting.
- v0.7.2 (vc24): poles tiga keluhan user dari screenshot v0.7.1
  ("udah bagus tapi card lu jelek ada garis hijau dan navbar lu
  kuno dan animasi perpindahan halaman kaku kurang smooth").
  Garis aksen hijau vertikal hero DIHAPUS; status cukup pill
  Tunnel Online + glow hijau samar di pill + border kartu
  gradasi ungu halus (Palette.cardBorderBrush, dipakai DashCard
  + hero, shadow konsisten). Navbar floating pill melayang:
  margin, radius penuh, latar ungu gelap semi-transparan +
  stroke gradasi + shadow ungu, indikator pill ungu menyala
  bergerak mengikuti posisi pager persis (termasuk geser
  setengah), label hanya di pill aktif memudar mengikuti
  geseran, ikon nonaktif redup, inset gesture bar tetap.
  Animasi halaman smooth: pager spring physics (snap +
  animateScrollToPage damping 0.86 stiffness MediumLow) +
  efek halaman fade/scale ringan/parallax transform-alpha saja
  (aman Helio G35, tanpa blur runtime); back ke Dashboard ikut
  spring yang sama. Ring gauge sudah animateFloatAsState sejak
  v0.7.0. Nol regresi fungsi/setting/gerbang/gestur.
- v0.7.1 (vc23): poles visual ke referensi + gestur (keluhan user
  2026-12-20 membandingkan screenshot v0.7.0 dengan referensi:
  tidak pakai library, aset dekorasi tidak di-generate, gestur
  navigasi buruk). Aset generate: ilustrasi server 3D ungu
  menyala di hero (drawable-nodpi/hero_server.webp 640px) + logo
  server-di-atas-awan di header (logo_server.webp 384px), total
  ~52 KB. Chart library beneran Vico compose-m3 2.1.2 dari Maven
  Central (2.5.2 butuh compileSdk 37, proyek compileSdk 36/AGP
  8.13) untuk Aktivitas Network (kurva kubik dua seri + gradasi),
  sparkline ring, batang Statistik; scroll/zoom chart mati supaya
  tidak bentrok gestur. Ring gauge lebih tebal + glow, kartu
  shadow ungu, glow radial latar atas. Meta chipset diperbaiki:
  SOC_MODEL "unknown" di LineageOS Redmi 9C tidak lagi tampil;
  baca ro.soc.model/ro.board.platform/HARDWARE dan petakan
  mt6765 -> Helio G35 (plus peta umum lain), fallback platform
  mentah. Gestur: HorizontalPager geser horizontal antar 4 tab
  mengikuti jari (tap ikon bawah menganimasikan pager sama),
  BackHandler back dari tab mana pun ke Dashboard dulu baru
  keluar dari Dashboard, enableOnBackInvokedCallback predictive
  back, navigationBarsPadding di tab bar + ikon 26dp target
  sentuh lebih besar. Nol regresi fungsi/setting/gerbang.
- v0.7.0 (vc22): redesain UI total mengikuti referensi dashboard
  yang dipilih user 2026-12-20 (screenshot DevBox Server
  Monitoring): latar gradasi navy-ungu gelap, kartu ungu tua
  radius 20, aksen ungu #8B5CFF, hijau online, biru, kuning.
  Empat tab: Dashboard (header logo+refresh+lonceng badge error,
  hero Tunnel Online garis hijau + angka koneksi + ilustrasi
  server + meta Android/chipset/versi, Start/Stop besar, badge
  read-only, empat ring gauge RAM/Storage/Baterai/Network dengan
  sparkline, chart Aktivitas Network dua seri download biru /
  upload ungu tab 1j/6j/12j/24j nyata, Status Layanan MCP +
  Tunnel + Panel Overlay, Log Terakhir 4 entri), Statistik
  (perintah per jam 24 jam, total/error hari ini, tool teratas,
  transfer terakhir, daftar 35 tool berkelompok + status
  gerbang), Log (chip Semua/Transfer/Tunnel/Error/Perintah +
  pencarian + Salin/Bersihkan), Pengaturan (semua setting v0.6.2
  utuh, seksi berikon + penjelasan). Chart custom Canvas
  (ui/Charts.kt ring/sparkline/area/batang), TANPA library baru:
  Compose Material3 yang sudah ada cukup, APK tidak membengkak.
  Data nyata dari core/StatsStore.kt: sampel throughput +
  koneksi tiap 5 detik saat server jalan (byte dihitung di loop
  endpoint biner), agregat per jam + perintah/error per jam +
  tool teratas + 5 transfer terakhir (chunk sefile digabung
  60 detik) + uptime/peak/total hari ini disimpan persisten
  JSON kecil, dipangkas 48 jam, reset harian; tanpa polling
  saat server berhenti, refresh dashboard 1x/detik hanya saat
  tab tampil. Keadaan kosong jujur bila data belum ada.
  Nol perubahan perilaku server/tool/gerbang/update.
- v0.6.2 (vc21): transfer file besar biner, target 1 GB+ (user
  2026-12-20: "tunnel kita bisa kirim file 1GB atau lebih bisa
  kenceng"; bukti ukur HTTP2 dini hari itu: MCP JSON 1 stream
  ~46 KB/s, 4 paralel 188 KB/s, 8 paralel 324 KB/s plafon —
  boros karena base64 +33% DAN payload diduplikasi di content +
  structuredContent, chunk 128 KB = ~350 KB di kabel; internet HP
  bukan bottleneck, upload terukur 1,57 MB/s). Endpoint baru di
  server yang sama, auth Bearer token MCP yang sama (401 bila
  salah): `GET /files/download?path=<path>` streaming biner murni
  per potong 64 KB, dukung `Range: bytes=start-end` (206 +
  Content-Range + Accept-Ranges; tanpa Range = 200 full; range
  tidak valid = 416 + `Content-Range: bytes */<size>`; file tidak
  ada = 404 JSON). `POST /files/upload?path=<path>&offset=<n>`
  body biner mentah (wajib Content-Length, chunked tidak didukung)
  ditulis streaming di offset itu, file dibuat bila belum ada,
  truncate hanya bila offset=0 dan `truncate=1`; balas JSON kecil
  {path, offset, bytes_written, total}; body terpotong = 400
  dengan bytes_written; mode read-only MENOLAK upload 403 JSON,
  download tetap boleh. Path relatif = folder kerja, absolut
  diterima (sama seperti tool file). Body request endpoint ini
  tidak dibuffer utuh; concurrency thread-per-koneksi pool yang
  sama, 8 download paralel jalan bersamaan. Log ringkas
  mulai/selesai/terputus + byte + durasi ke commands.log + log UI,
  tanpa isi file, tidak per chunk. structuredContent tidak lagi
  disertakan bila hasil tool JSON > 64 KB (content text tetap ada;
  hasil kecil tidak berubah) — memangkas separuh kabel chunk dan
  screencap inline. Contoh:
  `curl -H "Authorization: Bearer <TOKEN_MCP>" -H "Range: bytes=0-1048575" "https://devbox.sahalarbani.my.id/files/download?path=film.mkv" -o part0`
  dan
  `curl -H "Authorization: Bearer <TOKEN_MCP>" --data-binary @film.mkv "https://devbox.sahalarbani.my.id/files/upload?path=film.mkv&offset=0&truncate=1"`.
  Belum terbukti live: download range paralel 8 stream 10 MB hash
  cocok, upload biner 10 MB hash cocok, read-only menolak upload,
  chunk MCP 256 KB tidak terpotong lagi. Multi-connector
  (replica) cloudflared 1-4 di Pengaturan > Perilaku (default 1 =
  perilaku lama; tiap replica proses terpisah token sama, resmi
  didukung Cloudflare, total koneksi UI = jumlah semua replica,
  watchdog/restart/log per replica berlabel #n bila >1,
  export/import ikut membawa tunnel_replicas, file export lama
  tanpa field = 1). Gzip respons MCP teks >64 KB bila klien
  mengirim Accept-Encoding: gzip dan hasil kompres lebih kecil.
  Flag --retries/--grace-period TIDAK ditambah: posisi flag belum
  terverifikasi dari help binary dan default cloudflared sudah
  retries 5 — flag salah posisi pernah membunuh tunnel (v0.1.1).
  Fakta riset: QUIC cloudflared jauh lebih lambat dari HTTP2
  untuk bulk transfer (NewReno runtuh kena packet loss kecil;
  HTTP2 memakai TCP BBR kernel) — user sudah di HTTP2,
  pertahankan. Batas Cloudflare plan Free 100 MB per request
  body, jadi chunk/range wajib untuk 1 GB.
- v0.6.1 (vc20): form ADB wireless satu tombol "Pair & Sambung"
  (user 2026-12-17: "form lu bikin bingung" — kejadian nyata form
  lama v0.4.0-v0.6.0 menampilkan 4 field + dua port + dua tombol
  Pair/Sambung sekaligus; pairing HP tamu 192.168.1.5 sukses dan
  port connect sudah terisi manual, tapi connect tidak pernah
  terjadi karena urutan langkah tidak jelas, pemilik HP pulang
  sebelum terhubung). Sekarang core/AdbDiscovery.kt mendeteksi HP
  target otomatis lewat mDNS NsdManager: _adb-tls-pairing._tcp
  (hanya selama dialog pairing terbuka) DAN _adb-tls-connect._tcp
  (selama Wireless debugging nyala) — adaptasi
  PairingDiscovery/ConnectDiscovery DrxTool yang terbukti, plus
  multicast lock selama discovery (izin
  CHANGE_WIFI_MULTICAST_STATE) supaya paket mDNS tidak dibuang ROM
  saat WiFi hemat daya. Discovery hanya jalan selama kartu ADB di
  Pengaturan tampil (DisposableEffect start/stop). UI: langkah
  1-2-3 eksplisit, kotak status pencarian (HP ketemu + alamat +
  port pairing/connect, atau panduan membuka dialog), user hanya
  ketik kode 6 digit, satu tombol besar Pair & Sambung menjalankan
  pairing lalu langsung connect memakai port connect berlapis
  (discovery host yang sama -> field manual -> tersimpan; bila
  belum ketemu tunggu discovery maks 8 detik sebelum menyerah;
  port host lain tidak pernah dipakai). Pesan hasil dekat tombol
  dan menyebut langkah yang gagal (pairing vs sambung). Field
  manual (host, port pairing, port connect) disembunyikan di balik
  "Isi manual" buka-tutup, ter-prefill dari discovery bila kosong
  tanpa menimpa ketikan user. Connect gagal sesudah pairing sukses
  = tombol berubah "Coba sambung lagi" (retry connect saja, trust
  sudah tersimpan, tidak pairing ulang) + form manual terbuka
  terisi host/port untuk dibetulkan. Daftar perangkat: tombol
  selalu "Sambung" untuk yang belum terhubung (termasuk entri lama
  sudah-pair-belum-connect seperti 192.168.1.5) — connect langsung
  bila port diketahui dari discovery/tersimpan, atau membuka form
  manual terisi host + arahan mengisi satu field port connect lalu
  Coba sambung lagi; status perangkat berubah dari "sudah pair,
  isi port connect" menjadi "sudah pair, belum terhubung — tap
  Sambung" (juga terlihat di adb_devices). Anti port basi dari
  data log DrxTool kejadian yang sama (discovery di sana bekerja:
  connect 192.168.1.5:35263 + pairing 35971 ketemu, tetapi tombol
  Pair tetap memakai 36235 lama dan ECONNREFUSED tiga kali
  sementara port pairing berganti 35403 lalu 42847; fallback
  loopback 127.0.0.1 untuk host remote ikut refused): deteksi
  segar selalu menimpa field host/port pairing + port connect dan
  target tombol (chooseAdbPairingTarget di AdbDiscovery.kt,
  manual hanya bila discovery kosong), kartu deteksi menampilkan
  IP + port pairing + port connect + pukul deteksi untuk
  dicocokkan user, onServiceLost menandai port lama basi
  (isStaleAdbPairingPort) + membersihkan kode sesi lama +
  menonaktifkan Pair & Sambung sampai deteksi segar atau field
  diganti port dialog baru, port berubah saat kode sudah diketik
  memunculkan pengingat kode mungkin ikut ganti, tidak ada
  fallback loopback untuk host remote, ECONNREFUSED pada
  pair/connect diterjemahkan AdbWirelessManager menjadi bahasa
  manusia + langkah berikutnya (buka lagi dialog/tunggu deteksi
  segar/ketik kode baru; nyalakan Wireless debugging/cocokkan
  port connect). Unit test logika murni
  app/src/test/.../AdbDiscoveryTest.kt (8 tes, termasuk skenario
  36235 basi vs 42847 segar) jalan di CI sebelum build APK
  (testDebugUnitTest, JUnit 4.13.2). Logging peristiwa ADB
  (core/AdbLog.kt, syarat tambahan user dari log DevMCP kejadian
  yang sama: log UI lama hanya menangkap start server/tunnel +
  exec agen, aksi ADB dari UI tidak tercatat sama sekali):
  discovery mulai/ditemukan/hilang/gagal (D/Pairing,
  D/ConnectDisc), Pair & Sambung ditekan + sumber port, pairing
  sukses/gagal + alasan terjemahan, connect/retry/auto-connect
  ditekan + sukses/gagal + alasan, port pairing berubah, pair
  dibatalkan karena port basi, port connect tidak ketemu,
  disconnect (I/ADB, E/ADB) — satu baris ringkas pola DrxTool ke
  log UI + commands.log lewat CommandLog.logNote yang sama
  (attach di service saat Start, fallback folder kerja bila form
  dipakai sebelum Start; hasil pair/connect dari tool MCP
  adb_pair/adb_connect ikut tercatat karena logging di
  AdbWirelessManager). Kode 6 digit dan token tidak pernah
  dicatat. Kode pairing tetap
  tidak disimpan/dibersihkan sesudah percobaan. Jumlah tool tetap
  35, tidak ada perubahan tool MCP; catatan form/versi diperbarui
  di CONNECTOR.md repo devmcp-skill dalam rilis yang sama. Belum
  terbukti di HP: discovery menemukan HP asli, pair+auto-connect
  satu tombol, fallback manual, retry sambung, tombol Sambung
  entri lama (HP target untuk tes tidak ada, pemiliknya pulang).

- v0.6.0 (vc19): panel arahan overlay (desain final disetujui user
  2026-12-16, untuk memandu user di aplikasi lain mis. Roblox
  Studio Lite). Tool baru `overlay` (total 35 tool): show
  {message?, code?}, hide, set_message {message, code?}, replies
  {drain? default true}, clear_replies, status. Panel melayang
  TYPE_APPLICATION_OVERLAY dari foreground service terpisah
  OverlayService (specialUse, notifikasi sendiri; tetap hidup
  walau server MCP di-Stop). Implementasi View klasik +
  WindowManager, bukan Compose: ComposeView di service butuh
  LifecycleOwner/SavedStateRegistryOwner buatan dan rawan crash
  rotasi/keyboard; View klasik native untuk fokus EditText.
  Drag dari kepala panel, resize tarik pojok kanan bawah (min
  250x280dp), slider Pekat 30-100% (default 80%, alpha latar
  panel/gelembung), minimize jadi gelembung 56dp (tap membuka,
  badge "!" bila arahan baru datang saat minimized), posisi/
  ukuran/transparansi + posisi gelembung diingat per orientasi
  (portrait/landscape terpisah, OverlayStore SharedPreferences
  devmcp_overlay). Isi: teks arahan scroll, pratinjau code
  monospace + tombol Salin code (sembunyi bila tidak ada code;
  code:"" membersihkan, code tidak diisi = dipertahankan),
  tombol cepat Udah/Bingung/Error, kolom balas bebas + Kirim.
  Balasan masuk antrean persisten (maks 100, kind quick/free)
  yang dibaca asisten lewat overlay replies (drain mengosongkan).
  Fokus: panel default FLAG_NOT_FOCUSABLE + NOT_TOUCH_MODAL
  (sentuhan luar tembus, Back milik aplikasi bawah); sentuh
  kolom balas mencabut NOT_FOCUSABLE + keyboard muncul; Kirim/
  minimize/drag/Back memasangnya lagi. Izin
  SYSTEM_ALERT_WINDOW: seksi Pengaturan > Panel arahan (status
  izin, tombol ke pengaturan sistem, Tampilkan/Sembunyikan
  panel, status dibaca ulang tiap resume). show tanpa izin =
  error Indonesia jelas; set_message tanpa izin tetap menyimpan
  arahan + note. Gerbang read-only: show/hide/set_message/
  clear_replies/replies drain=true ditolak; status + replies
  drain=false boleh. Isi arahan/code/balasan tidak masuk log
  (hanya panjang/jumlah). Allowlist klien devbox-mcp.py +
  SKILL.md/CONNECTOR.md repo devmcp-skill diperbarui dalam rilis
  yang sama (35 tool). Belum terbukti di HP: izin overlay,
  drag/resize/slider/minimize+badge, salin code dari overlay
  lalu tempel di aplikasi lain (clipboard background selama ini
  terkunci), balasan cepat+bebas terbaca asisten, rotasi
  portrait/landscape mengingat geometri masing-masing.
- v0.5.2 (vc18): kestabilan tunnel + fix bug respons besar
  (paket kedua dari tiga upgrade yang disetujui user 2026-12-16).
  BUG PRIORITAS dari tes live v0.5.1 (2026-12-16 18:13 WIB):
  read_file_chunk 131072 byte OK, tetapi 262144 dan 524288 byte
  respons HTTP terpotong persis di 28672 byte terbaca klien
  (IncompleteRead deterministik), arah upload 512 KB aman. Akar di
  McpHttpServer.sendBytes lama: head+body ditulis sekali
  out.write(data) ke stream socket mentah, lalu handle menutup
  socket langsung lewat client.use — menutup socket selagi receive
  buffer belum kosong membuat kernel mengirim RST yang membuang
  data kirim belum ter-ACK, body besar (base64 chunk di content +
  structuredContent, >350 KB) terpotong walau Content-Length
  menjanjikan utuh; kegagalan tulis juga ditelan catch diam-diam
  di handle. Fix: send buffer socket 256 KB + TCP_NODELAY,
  BufferedOutputStream 64 KB, body ditulis per potong 32 KB
  sampai habis + flush, lalu closeGracefully (shutdownOutput
  supaya FIN antre sesudah data, drain sisa input maks 1,5 detik /
  256 KB sampai EOF, baru close); kegagalan tulis di tengah
  di-log dengan byte terkirim/total. Batas chunk tetap 1 MB.
  Opsi protokol tunnel di Pengaturan > Perilaku (chip
  Otomatis/QUIC/HTTP2, Settings.tunnelProtocol default auto):
  diteruskan --protocol <nilai> sebelum run (tunnel command
  option menurut docs Cloudflare), dibaca tiap launch jadi
  restart watchdog memakai nilai terbaru, perubahan berlaku
  Start berikutnya. HTTP2 = TCP, untuk jaringan/ISP yang
  membuang paket UDP (tunnel putus 30-40 detik 2026-12-16 QUIC
  timeout). Protokol aktif tampil di log start ("tunnel
  menyambung (protokol HTTP2)") dan baris Tunnel tab Server
  (dari protocol= di baris Registered, jadi mode Otomatis yang
  jatuh ke HTTP2 terlihat apa adanya). Export/import ikut
  membawa tunnel_protocol (file export lama tanpa field ini =
  Otomatis, nilai asing ditolak). Wake lock pintar: toggle
  "Jaga CPU tetap bangun" (default tetap OFF) sekarang hanya
  menahan partial wake lock saat layar mati DAN server jalan;
  layar menyala dilepas. Receiver ACTION_SCREEN_OFF/ON di
  service (dibersihkan onDestroy), keadaan awal dari
  PowerManager.isInteractive, transisi ambil/lepas + alasannya
  di-log. Jumlah tool tetap 34. Belum terbukti di HP: read chunk
  512 KB utuh, tunnel HTTP2 tersambung, wake lock diambil saat
  layar mati dan dilepas saat menyala.
- v0.5.1 (vc17): paket "agent nggak trial-error lagi" (user
  menyetujui semua daftar upgrade 2026-12-16; ini paket pertama
  dari tiga, berikutnya kestabilan tunnel lalu log+health).
  Bukti kebutuhan dari log HP 2026-12-16: agent membongkar APK
  manual pakai unzip (zip 46 MB) hanya untuk ikon aplikasi, dan
  memecah zip jadi part 1 MB karena chunk mentok 32 KB.
  `app` action baru `icon` {package, size? default 192 maks 512,
  inline?}: ikon dirender persis seperti launcher lewat
  PackageManager.getApplicationIcon — AdaptiveIconDrawable
  dikomposisi background+foreground full-bleed (sebelum mask
  launcher), ikon legacy dimuat dalam persegi menjaga rasio di
  tengah; PNG disimpan icons/<package>.png di folder kerja,
  balas {package, path, width, height, bytes, adaptive},
  inline=true menambah base64; package tidak terpasang = error
  jelas; read-only boleh (gerbang app hanya menolak launch).
  `app list`: tiap entri tambah launcher_activity (komponen
  MAIN/LAUNCHER "pkg/activity", null bila tidak ada, dari satu
  queryIntentActivities bukan resolve per app) + parameter
  launcher_only menyaring hanya app ber-launcher. `app info`:
  tambah launcher_activity + apk_paths (base + semua split,
  seperti pm path). Chunk naik: read_file_chunk dan
  write_file_chunk menerima sampai 1 MB (1048576) per panggilan
  dari 32 KB; default baca tetap 32768 supaya klien lama tidak
  berubah perilaku, tulis melebihi batas = error jelas.
  `screencap` parameter inline: hasil menyertakan base64 gambar,
  file tetap disimpan seperti sekarang. Jumlah tool tetap 34.
  Belum terbukti di HP: app icon adaptive + legacy, app list
  launcher_only, chunk 512 KB bolak-balik, screencap inline.
- v0.5.0 (vc16): kompatibilitas MCP resmi (keputusan user
  2026-12-13) supaya klien MCP standar lain (Claude Code, agent CLI
  lain) bisa nyambung langsung lewat tunnel. Audit: protokol lama
  ternyata sudah subset MCP 2025-03-26 (JSON-RPC 2.0,
  initialize/ping/tools/list/tools/call, Bearer, content+isError;
  klien agen devbox-mcp.py pun sudah berbentuk klien MCP standar),
  jadi perubahan hanya melengkapi spec di McpHttpServer, jalur lama
  tidak berubah perilaku. Streamable HTTP stateless: negosiasi
  protocolVersion (didukung 2025-03-26, 2025-06-18, 2025-11-25;
  versi klien yang didukung dibalas persis, di luar itu versi
  didukung terdekat), capabilities tools listChanged false,
  serverInfo + instructions, notifications/* -> 202 tanpa body,
  GET/DELETE /mcp -> 405 Allow: POST (tanpa SSE/sesi), batch
  JSON-RPC diterima (spec 2025-03-26), kode error benar (parse
  -32700 HTTP 400, invalid request -32600, method tidak dikenal
  -32601, params/tool tidak dikenal -32602, internal -32603),
  error tool tetap isError, hasil tools/call tambah
  structuredContent (objek sama dengan content[0].text JSON),
  resources/list + resources/templates/list + prompts/list
  membalas daftar kosong, header MCP-Protocol-Version dicek
  longgar (versi asing tetap dilayani). Auth sama Bearer token MCP;
  gerbang read-only/toggle berlaku sama (Tools.call yang sama);
  health tidak berubah. Contoh konfigurasi klien siap salin di
  docs/MCP-CLIENT.md (Claude Code .mcp.json + generik + curl,
  placeholder token). Belum terbukti di HP: handshake MCP standar
  dari klien agen/Claude Code + klien lama tetap jalan sesudah
  update.
- v0.4.1 (vc15): paket sisa roadmap. Tool baru `device` (total 34
  tool): torch {on} lewat CameraManager.setTorchMode (izin CAMERA
  diberi ke diri sendiri via root pm grant bila belum ada; state
  disinkronkan TorchCallback), volume {level? 0-100} stream musik
  AudioManager (tanpa level = baca), brightness {level? 0-100}
  Settings.System mode manual (WRITE_SETTINGS diberi via root
  appops bila canWrite false; tanpa level = baca + mode), lock
  lewat root keyevent SLEEP 223 (bukan POWER yang toggle) +
  verifikasi dumpsys power. Respons menyertakan nilai sesudah
  diubah. Gerbang: torch/lock dan volume/brightness berlevel =
  pengubah keadaan (ditolak read-only); baca volume/brightness
  boleh. Izin manifest FLASHLIGHT + CAMERA + WRITE_SETTINGS.
  Riwayat perintah: chip filter baru "Perintah" di tab Log (tanpa
  tab baru, chip bisa digeser horizontal), daftar terstruktur dari
  commands.log (core/CommandHistory.kt: parse blok exec/adb_shell,
  catatan tool, penolakan gerbang; waktu + nama tool + ringkasan +
  hasil sukses/gagal/ditolak berwarna, maks 200 terakhir, terbaru
  di atas, baca ekor file 512 KB; baris tak dikenal dilewati).
  Auto-restart service: Settings.wasRunning true sesudah Start
  berhasil, false sesudah Stop manual/auto-stop/Start gagal;
  onStartCommand intent kosong (dihidupkan lagi sistem via
  START_STICKY sesudah proses dibunuh) menyalakan server + tunnel
  kembali sendiri hanya bila wasRunning, tercatat di log; Stop
  manual mengembalikan START_NOT_STICKY. Wake lock opsional:
  toggle "Jaga CPU tetap bangun" di Pengaturan > Perilaku, default
  OFF (sebelumnya wake lock selalu diambil); ON = partial wake
  lock selama server jalan, dilepas saat Stop, toggle saat server
  jalan berlaku langsung, keterangan baterai di UI. Export/import
  pengaturan: seksi "Cadangan pengaturan" di Pengaturan, export
  JSON via SAF CreateDocument (port, autostart, auto-stop+menit,
  cek update, notifikasi tunnel, wake lock, toggle keamanan;
  token MCP/tunnel TIDAK ikut), import via SAF OpenDocument
  divalidasi ketat (app/version/tipe/rentang) + dialog konfirmasi
  ringkasan perubahan sebelum diterapkan; file tidak valid =
  error jelas, tidak ada yang berubah; hasil import berlaku
  seperti diubah manual (port Start berikutnya, keamanan + wake
  lock langsung, state UI dibaca ulang). Dua bagian: Bagian 1
  device + riwayat CI hijau run 49025142121 (7c8b3a1). Belum
  terbukti di HP: torch/volume/brightness/lock live, chip
  Perintah membaca riwayat asli, auto-restart sesudah service
  dibunuh sistem, wake lock toggle, export/import SAF bolak-balik.
- v0.4.0 (vc14): fitur ADB wireless (permintaan user 2026-12-13):
  dari HP utama, agen bisa pair/connect ke HP lain Android 11+
  yang mendukung Wireless debugging, lalu shell, transfer file,
  install APK, dan screencap di HP itu. Sembilan tool baru,
  total 33 tool. Pendekatan sama persis dengan DrxTool yang
  pairing-nya terbukti di Android 14: libadb-android 3.1.1
  (JitPack, com.github.MuntashirAkon:libadb-android), pairing
  SPAKE2/TLS, tanpa binary adb. Dependensi vendored disalin dari
  DrxTool ke app/libs/: conscrypt-android-2.5.3.aar (wajib:
  libadb memanggil refleksi org.conscrypt.Conscrypt
  .exportKeyingMaterial untuk SPAKE2, Conscrypt platform Android
  14 tidak punya method itu), spongycastle core/prov/bcpkix
  1.58.0.0 (sertifikat pairing; BouncyCastle platform dipangkas).
  Kunci pairing RSA 2048 + sertifikat self-signed CN=DevMCP di
  filesDir/adb/ (adbkey.pkcs8 + adbkey.crt), dibuat sekali,
  tidak pernah masuk log/repo; kode pairing 6 digit tidak
  disimpan dan tidak masuk log (pesan exception disanitasi).
  Conscrypt provider dipasang lazy saat ADB pertama dipakai,
  bukan saat app Start. Model perangkat: satu manager koneksi
  per host, perangkat dikenal dipersist (host, port pairing,
  port connect, status pair, terakhir terlihat, error terakhir)
  karena port pairing dan port connect Wireless debugging
  berbeda; serial = host:portConnect (atau host:portPairing
  sebelum connect). Alur user di HP satunya: Developer options
  > Wireless debugging ON > "Pair device with pairing code"
  tampil IP + port pairing + kode 6 digit -> adb_pair
  {host, port, code}; sesudah pair, layar Wireless debugging
  menampilkan IP + port connect (berbeda) -> adb_connect
  {host, port}. Tool: adb_pair {host, port, code} ->
  {paired, device, message}; adb_connect {host, port} ->
  {connected, device}; adb_disconnect {serial?, host?, port?}
  (kosong = semua) -> {disconnected, count}; adb_devices {} ->
  {count, connected_count, devices[{serial, host, port,
  connect_port, pairing_port, paired, connected, status,
  last_seen_ms, last_error}]}; adb_shell {command, serial?,
  host?, port?, timeout? default 60 maks 300} ->
  {serial, stdout, stderr, exit_code, stdout_truncated,
  stderr_truncated} lewat protokol shell v2 (shell,v2,raw:)
  diparse manual, stdout/stderr/exit terpisah, cap 1 MB per
  stream; adb_push {local_path (relatif folder kerja),
  remote_path absolut, serial?, host?, port?, timeout? default
  300 maks 1800} -> {serial, local_path, remote_path, size}
  lewat protokol sync ADB (SEND/DATA/DONE, mode 0100644, chunk
  64 KB; remote_path berakhiran "/" = nama file lokal
  ditambahkan); adb_pull {remote_path, local_path?, serial?,
  host?, port?, timeout?} -> {serial, local_path, remote_path,
  size} lewat sync RECV, cap 2 GB, tulis .part lalu rename,
  partial dihapus bila gagal; adb_install {local_path APK di
  folder kerja, serial?, host?, port?, timeout?} -> {serial,
  local_path, size, success, stdout, stderr, exit_code}
  streaming install shell v2 (cmd package install -S <size>
  -r -t, APK dikirim sebagai stdin, tanpa file sementara di HP
  tujuan, sukses hanya exit 0 + stdout mengandung Success);
  adb_screencap {serial?, host?, port?, path?, format png|jpeg,
  max_width?, quality?, timeout?} -> {serial, path, size,
  format, width, height}, screencap -p biner di HP lain (cap
  50 MB), disimpan screencaps/ folder kerja, kompres sama
  seperti screencap lokal. Resolusi perangkat: serial cocok
  serial/host/host:portPairing/host:portConnect, atau host+port;
  tanpa penyebutan hanya boleh bila tepat satu terhubung, banyak
  kandidat = error berisi daftar serial, dikenal tapi belum
  terhubung = error menyuruh adb_connect. Operasi stream per
  perangkat diserialisasi (stream shell paralel bisa macet,
  pelajaran DrxTool), pair/connect/disconnect diserialisasi
  global, timeout menutup stream (blocking read tidak merespons
  interrupt). UI: seksi "ADB wireless" di Pengaturan sebelum
  Keamanan — penjelasan langkah di HP satunya, daftar perangkat
  + status + error terakhir, tombol Putus/Sambung/Isi form per
  perangkat, form pair manual (host, port pairing, kode 6 digit
  field password dibersihkan sesudah percobaan) + form connect
  (port connect). Gerbang: toggle "Izinkan ADB" di Keamanan
  default ON (mati = semua adb_* ditolak kecuali adb_devices);
  mode read-only menolak adb_pair, adb_connect, adb_disconnect,
  adb_shell, adb_push, adb_pull, adb_install; adb_devices dan
  adb_screencap boleh. Log perintah adb_shell/push/pull/install/
  screencap hanya path/serial/ukuran/status, isi file dan kode
  pairing tidak masuk log. Dua bagian: Bagian 1 koneksi+shell+
  UI+gerbang CI awal MERAH run 49021659704 (internal Session
  mengekspos private-in-file DevMcpAdbConnectionManager), fix
  visibilitas CI hijau run 49021928640 (2e27da8); Bagian 2
  push/pull/install/screencap CI awal MERAH run 49022480799
  (modifier inner tidak berlaku di dalam object), fix masuk
  commit Release v0.4.0. Allowlist
  klien agen (devbox-mcp.py) perlu ditambah tool adb_* agar
  bisa dipanggil dari klien. Belum terbukti: pair/connect/
  shell/push/pull/install/screencap ke HP kedua asli (menunggu
  user menyiapkan HP satunya + Wireless debugging).
- v0.3.4 (vc13): paket "keandalan + UX" + dua perbaikan tes live
  v0.3.3. Process top cepat: versi lama loop shell per proses
  (cat+tr+echo, 3 fork x ~600 proses x 2 snapshot) TIMEOUT 30 detik
  di Helio G35; sekarang satu cat glob stat /proc per snapshot
  (glob diekspansi shell, satu proses membaca semua file stat),
  nama cmdline hanya untuk kandidat teratas yang ditampilkan
  (maks limit), timeout turun ke 15 detik. Clipboard jujur: tes
  live membuktikan set dari background tidak tembus di LineageOS 21
  walau appop allow (verified:false, get kosong), jadi set yang
  baca baliknya tidak cocok (termasuk null) sekarang ERROR jelas
  berbahasa Indonesia (buka DevMCP ke depan layar), bukan sukses
  tidak terverifikasi; get kosong menyertakan field note bahwa
  kosong dari background bisa berarti dibatasi. Jalur
  ClipboardManager dipertahankan (berfungsi saat foreground).
  Watchdog tunnel: thread cek tiap 15 detik, cloudflared hidup tapi
  0 koneksi >90 detik sejak launch/terakhir tersambung -> proses
  dimatikan, watch() restart dengan backoff 5/10/15/20/25 detik
  (batas 5 percobaan, reset saat tersambung); tunnel sehat tidak
  disentuh. Notifikasi sistem tunnel putus/tersambung lagi (channel
  devmcp_tunnel, hanya transisi sesudah pernah tersambung,
  Start/Stop manual tidak dinotifikasi, toggle Pengaturan > Perilaku
  default ON). Crash report lokal: uncaught exception handler
  (MainActivity + service) menulis stack trace+waktu+versi ke
  folder kerja crashes/crash-<stamp>.txt (fallback filesDir),
  handler lama tetap dipanggil, Start berikutnya menyebut crash
  report baru di log sekali; tidak mengirim ke mana pun.
  Peringatan baterai: receiver ACTION_BATTERY_CHANGED di service,
  baris Baterai di tab Server (kuning "rendah" bila <=20% tidak
  dicas), health battery_warning + tool_calls_today, log peringatan
  sekali per melewati ambang. Statistik tab Server sebaris:
  perintah tool hari ini (Settings tanggal+hitungan, reset harian,
  termasuk yang ditolak gerbang), uptime tunnel
  (tunnelConnectedSinceMs), job jalan. Daftar job background di
  tab Server (maks 8, jalan dulu lalu terbaru, perintah+status,
  tombol Stop untuk yang jalan lewat DevMcpService.killJob);
  JobManager mempublikasikan snapshot ke ServerState dan membuang
  job selesai lama dari memori. Tab Server kini bisa di-scroll.
  Gerbang read-only/toggle tidak berubah. Commit: Bagian 1
  perbaikan process+clipboard CI MERAH run 49018725361 (KDoc
  mengandung penutup komentar), fix masuk Bagian 2.
  Belum terbukti di HP: process top <5 detik, clipboard set error
  jujur dari background + sukses saat foreground, watchdog restart
  zombie, notifikasi putus/nyambung, crash report tertulis,
  peringatan baterai, statistik + daftar job + Stop dari UI.
- v0.3.3 (vc12): paket "tool kerja lanjutan" (roadmap user;
  v0.3.2 live, read-only terbukti). Empat tool baru, total 24 tool.
  clipboard (get/set): Android 10+ membatasi akses clipboard dari
  background (hanya app fokus/IME default, kecuali appop
  READ_CLIPBOARD/WRITE_CLIPBOARD allow). Jalur: ClipboardManager ->
  bila kosong/gagal set appop allow via root (appops set) -> ulangi
  sekali -> bila tetap tidak terbaca, bedakan clipboard kosong vs
  akses dibatasi lewat mode appop + keberadaan primary clip di
  dumpsys clipboard (isi tidak diparse dari dumpsys), error
  Indonesia jelas bila dibatasi, bukan kosong palsu. Set
  diverifikasi baca balik (verified true/false; isi tidak berubah
  = error jelas). Tanpa activity transparan. Isi clipboard tidak
  pernah masuk log, hanya action + panjang teks. Keterbatasan:
  apakah appop allow benar-benar membuka akses dari background
  tergantung ROM/Android; Android 12+ bisa menampilkan toast
  "pasted from clipboard" saat get berhasil. network (info):
  tipe koneksi wifi/seluler/ethernet/vpn/tidak ada, SSID, IP lokal,
  gateway, DNS, sinyal dBm, link speed Mbps, interface; field tak
  tersedia = null. SSID/sinyal/link speed jalur utama root
  `dumpsys wifi` baris mWifiInfo (SSID dari API butuh izin lokasi,
  hasil "<unknown ssid>"), fallback WifiManager.connectionInfo;
  izin ACCESS_WIFI_STATE ditambah. process (top, limit default 15
  maks 100): dua snapshot /proc selang 1 detik dalam satu perintah
  root, parse stat sesudah ')' terakhir (comm bisa mengandung
  spasi), nama dari cmdline token pertama fallback comm, urut RSS
  terbesar; rss_mb dari halaman RSS x PAGESIZE, cpu_percent gaya
  top (100% = satu core penuh). archive (zip/unzip/hash): path
  relatif folder kerja (absolut juga diterima seperti tool file
  lain); zip file/folder dest default <nama>.zip di sampingnya,
  entri folder berawalan nama folder; unzip dest default folder
  bernama sama, zip slip ditolak (canonical path harus di dalam
  folder tujuan); hash SHA-256 hex. Batas 20000 entri + total 2 GB
  (input zip / hasil ekstrak), error jelas file tidak ada/format
  salah. Gerbang keamanan: clipboard set + archive zip/unzip =
  pengubah keadaan (ditolak read-only); clipboard get, network,
  process, archive hash = baca (boleh saat read-only). Dua commit:
  Bagian 1 clipboard+network, Bagian 2 process+archive = commit
  Release v0.3.3. Belum terbukti di HP: keempat tool live
  (termasuk apakah appop clipboard membuka akses background di
  LineageOS 21 user).
- v0.3.2 (vc11): paket "kendali + keandalan" (roadmap disetujui
  user 2026-12-13; v0.3.1 live + in-app update terbukti jalan).
  Seksi baru Keamanan di tab Pengaturan, semua persisten + berlaku
  langsung tanpa restart server (Tools.checkAllowed membaca Settings
  pada tiap panggilan; SharedPreferences satu proses jadi toggle UI
  langsung terbaca service). Mode read-only (default OFF): tool
  pengubah keadaan ditolak error Indonesia jelas — exec, exec_bg,
  job_kill, write_file, write_file_chunk, input, ui_tap,
  install_apk, wake on/off (status boleh), app launch
  (current/list/info boleh); yang tetap boleh list_dir, read_file,
  read_file_chunk, tail_log, logcat, screencap, screenrecord,
  ui_dump, ui_find, app current/list/info, job_status, wake status.
  Badge READ-ONLY kuning jelas di tab Server selama aktif. Toggle
  tool berbahaya (default ON): Izinkan exec (exec+exec_bg), Izinkan
  input & ui_tap, Izinkan install_apk; read-only menang atas toggle.
  Penolakan dicatat commands.log + log UI sebagai peringatan kuning
  ("peringatan: tool X tidak dijalankan, ..." — teks log sengaja
  tanpa kata error/ditolak/gagal supaya LogClassifier = WARNING).
  Rotasi commands.log: batas 2 MB dicek saat Start (ensureExists)
  dan sebelum tiap penulisan; melewati batas -> arsip satu generasi
  commands.log.1 (menimpa arsip lama), file baru header sama,
  baris log UI menyebut rotasi; rename gagal -> file dikosongkan.
  Badge error tab Log: ServerState.errorSeq menghitung baris
  LogClassifier ERROR sejak proses jalan; titik merah di ikon tab
  Log bila ada error baru sejak tab Log terakhir dibuka, hilang
  saat tab dibuka, baris sebelum app dibuka tidak dihitung.
  Dua commit: Bagian 1 keamanan CI hijau run 49005727182 (1c53b59),
  Bagian 2 rotasi+badge = commit Release v0.3.2. Mesin lama tidak
  berubah selain gerbang di Tools.call. Belum terbukti di HP:
  read-only menolak exec, toggle mematikan tool, badge error
  muncul/hilang, rotasi log.
- v0.3.1 (vc10): paket "kerja agen lebih cepat" (roadmap disetujui
  user 2026-12-13). Tool baru ui_find (query, exact opsional: cari
  node yang text/content-desc/resource-id mengandung query
  case-insensitive, exact = sama persis case-sensitive; kandidat
  ringkas text/resource-id/content-desc/class/clickable/
  parent_clickable/bounds/center, maks 50, tidak ketemu = daftar
  kosong + message) dan ui_tap (tepat satu dari text/resource_id/
  content_desc, exact + index opsional; kandidat banyak tanpa index
  = error berisi daftar kandidat, tidak ketemu = error jelas; tap
  center node terpilih walau node tidak clickable, note menyebut
  clickable/parent_clickable). Jalur dump/parse hierarchy dipakai
  bersama ui_dump/ui_find/ui_tap (dumpHierarchyXml + parseUiNodes,
  parent_clickable dari tumpukan kedalaman); format respons ui_dump
  tidak berubah. Screencap kompres: parameter format png|jpeg
  (default png), max_width (resize proporsional), quality 1..100
  (default 70); default tanpa parameter = perilaku persis semula;
  respons tambah format/width/height. App list/info: action list
  (filter + limit default 100 maks 500; package/label/version_name/
  apk_size base+split) dan info (label, version_name/code, apk_size,
  first_install/last_update epoch+ISO, target/min SDK, system_app)
  via PackageManager (izin QUERY_ALL_PACKAGES ditambah; Tools kini
  menerima Context). Total 20 tool (health/status menyesuaikan
  otomatis dari registry). Mesin lama tidak berubah. Rilis ini tes
  pertama in-app update v0.3.0 -> v0.3.1. Belum terbukti di HP:
  ui_find/ui_tap live, screencap jpeg/resize, app list/info,
  in-app update.
- v0.3.0 (vc9): redesain UI 3 tab + log berwarna + in-app update
  (mockup disetujui user 2026-12-12). Tab bawah Server/Log/
  Pengaturan, ikon vektor garis sendiri (ic_tab_*). Tab Server:
  kartu status saja (nilai tunnel tersambung lime, error merah) +
  Start/Stop besar. Tab Log layar penuh berwarna per baris
  (core/LogClassifier.kt): merah #FF5C5C error/gagal/ditolak/tidak
  valid/ERR cloudflared/exit non-nol, kuning #FFC94D
  WRN/warning/restart/percobaan/peringatan, lime #C6F135
  tersambung/jalan di/Registered/diterima/siap/berhasil/pembaruan
  tersedia (dinegasikan tidak/belum bukan sukses), biru #7DD3FC
  baris diawali $, abu #777 info cloudflared lain, timestamp abu
  gelap; klasifikasi dari teks saat digambar jadi baris lama ikut
  berwarna. Chip filter Semua/Error (error+warning)/Tunnel
  (mengandung tunnel/cloudflared); Salin log menyalin yang tampil;
  Bersihkan mengosongkan buffer tampilan (ServerState.clearLog).
  Tab Pengaturan tiga seksi: Pembaruan aplikasi, Token (fungsi lama
  utuh), Perilaku (autostart, auto-stop, folder kerja); kartu izin
  akses semua file pindah ke sini. In-app update
  (core/UpdateManager.kt): GET releases/latest Sahalarbani/devmcp
  tanpa auth, banding SemVer numerik, asset DevMCP-vX.Y.Z.apk,
  download streaming + progress ke updates/ di folder kerja (fallback
  cacheDir/updates), verifikasi ukuran + SHA-256 bila digest ada +
  package/versionCode via getPackageArchiveInfo, install via
  FileProvider (REQUEST_INSTALL_PACKAGES; belum ada izin -> penjelasan
  + tombol ke pengaturan, file tetap siap). File update lama milik
  app dibersihkan sebelum download baru dan sesudah install terpicu
  (file yang sedang diinstall tidak dihapus); /sdcard/Download tidak
  pernah disentuh. Toggle cek otomatis saat Start default ON
  (Settings.autoCheckUpdate): cek diam-diam di service sesudah server
  jalan, tanpa auto-download, hanya baris log bila ada pembaruan.
  Dua commit: Bagian 1 tab+log CI hijau run 49000573396 (c78090d),
  Bagian 2 pengaturan+update = commit Release v0.3.0. Mesin tidak
  berubah: server, tunnel, 18 tool, folder kerja, redaksi secret.
  Port server pindah 8000 -> 24711 (permintaan user: 8000 terlalu
  pasaran/rawan bentrok; 24711 tidak terdaftar layanan populer, di
  bawah ephemeral Linux 32768+), bisa diganti di Pengaturan >
  Perilaku (validasi 1024-65535, persisten, berlaku Start
  berikutnya, keterangan di UI bila server jalan). Tab Server
  menampilkan alamat aktif sebenarnya. Bind gagal (port dipakai
  aplikasi lain) = failStart pesan jelas menyebut port + saran
  ganti port, tanpa restart loop. Instalasi lama ikut pindah ke
  24711 (belum ada nilai tersimpan). PENTING: ingress tunnel di
  dashboard Cloudflare harus diganti user sekali dari
  http://localhost:8000 ke http://localhost:24711, kalau tidak
  tunnel 502. Klien agen tidak berubah (tetap
  devbox.sahalarbani.my.id); health + protokol MCP tidak berubah.
  Belum terbukti di HP: pindah tab, warna log live, cek update,
  alur install dari dalam app. v0.3.0 install manual terakhir bila
  in-app update terbukti di rilis berikutnya.
- v0.2.5 (vc8): folder kerja lokal /sdcard/DevMCP (permintaan user:
  folder khusus hasil kerja agen, gampang dibuka dari file manager).
  Saat Start service menentukan folder kerja: bila izin akses semua
  file (MANAGE_EXTERNAL_STORAGE) diberikan, baseDir = /sdcard/DevMCP
  (subfolder logs/, logs/jobs/, screencaps/, recordings/, ui_dumps/
  dibuat saat Start; mkdir app, fallback root shell mkdir+chmod bila
  gagal). Semua path relatif tool file (read_file, write_file,
  read_file_chunk, write_file_chunk, list_dir, tail_log) dan cwd
  default exec/exec_bg resolve ke folder kerja; default screencap
  screencaps/, screenrecord recordings/, ui_dump ui_dumps/;
  commands.log di logs/commands.log (format identik; path tail_log
  untuk dorongan log terminal sekarang "logs/commands.log" relatif
  folder kerja), job log di logs/jobs/. App menulis langsung lewat
  java.io.File dengan izin itu (jalur andal); token file + bundel CA
  tetap di filesDir privat. Izin diminta sekali saat Start (buka
  pengaturan sistem) + kartu penjelasan bahasa Indonesia dan tombol
  "Beri izin akses semua file" di UI selama belum diberikan. User
  menolak/belum memberi: fallback baseDir filesDir + peringatan jelas
  di log, Start tidak gagal. UI status menampilkan path folder kerja
  + tombol "Buka folder" (intent DocumentsProvider). File lama di
  filesDir/devbox-mcp tidak dimigrasi. Belum terbukti di HP.
- v0.2.4 (vc7): fix ui_dump. Tunnel v0.2.3 TERSAMBUNG di HP user dan
  13 tool terverifikasi live dari klien; satu yang gagal ui_dump:
  "XML hierarchy tidak bisa diparse: Unexpected token (position:TEXT
  ANDROID_ART_ROOT...@26:1 ...)". Akar: teks non-XML ikut masuk
  stdout yang diumpankan ke parser (export tanpa argumen mencetak
  seluruh environment; uiautomator mencetak "UI hierarchy dumped
  to: ..."). Fix dua lapis: (1) stdout export + uiautomator dibuang
  ke /dev/null, stderr uiautomator disimpan ke file dan diteruskan
  bila dump gagal, jadi stdout sukses murni isi file hasil dump;
  (2) substring XML diekstrak (<?xml/<hierarchy yang lebih dulu ..
  </hierarchy> terakhir) sebelum diparse/disimpan/dikembalikan.
  Bila substring tidak ditemukan (atau parse tetap gagal), error
  menyertakan 200 karakter pertama teks teredaksi SecretRedactor.
  Format respons sukses tidak berubah. ui_dump live di HP belum
  terbukti.
- v0.2.3 (vc6): token tunnel tahan tempelan kotor + validasi lokal.
  Latar: v0.2.2 di HP user berhenti "Provided Tunnel token is not
  valid" (exit 255, restart loop 5x); jalur token di code bersih dan
  v0.2.1 terbukti berisi token benar, jadi isi field berubah di
  antara tes (kemungkinan rotate + tempelan tidak utuh / teks
  ekstra). Perubahan (core/TokenNormalizer.kt baru): normalisasi
  saat disimpan (Settings) DAN sebelum token-file ditulis
  (TunnelManager) — buang semua whitespace, ekstrak substring token
  (eyJ + base64 >= 100) dari tempelan perintah install utuh; token
  MCP buang semua whitespace. Validasi format lokal sebelum
  cloudflared jalan: base64-decode -> JSON {a,t,s} terisi; tidak
  valid -> tunnel ERROR pesan Indonesia jelas, cloudflared tidak
  dijalankan. Log tersamar selalu: panjang + 4 awal + 4 akhir token
  (saat diterima maupun ditolak) untuk diagnosis tempelan terpotong
  tanpa membocorkan token. Balasan cloudflared "Provided Tunnel
  token is not valid" menghentikan restart loop (ERROR, pesan token
  mungkin sudah di-rotate/dicabut). Tunnel tersambung belum terbukti,
  butuh tes HP user.
- v0.2.2 (vc5): fix bug tunnel dari log HP user 2026-12-12 23:08 WIB
  + keamanan token. Akar bug: `--loglevel` ditaruh sesudah `run`
  padahal itu TUNNEL COMMAND OPTION (wajib sebelum `run`) ->
  "Incorrect Usage: flag provided but not defined: -loglevel", help
  tercetak, proses berhenti exit 0. `--loglevel` baru ditambah di
  v0.1.1; v0.1.0 belum memakainya (exit 255 waktu itu kegagalan lain,
  stderr terfilter). Fix: `cloudflared tunnel --no-autoupdate
  --loglevel info run --token-file <filesDir/tunnel-token>`.
  Keamanan: token tidak lagi lewat env TUNNEL_TOKEN — help
  cloudflared mencetak nilai default --token dari env itu sehingga
  token tunnel user bocor ke log app di v0.2.1. Sekarang token
  ditulis ke file privat filesDir chmod 600 + `--token-file`, env
  TUNNEL_TOKEN di-unset, dan semua baris log app + commands.log
  melewati SecretRedactor (nilai token MCP/tunnel terkonfigurasi dan
  pola JWT eyJ... panjang diganti ***). Fix lama yang terbukti jalan
  di HP dipertahankan: bundel CA + SSL_CERT_FILE, HOME=filesDir,
  resolv.conf bind-mount direktori /etc (sukses di HP), trim token,
  --version ter-log, semua output cloudflared ke log (dengan
  redaksi). Tunnel tersambung belum terbukti, butuh tes HP user.
  CATATAN: token tunnel lama sudah terlanjur terlihat di log/chat;
  user disarankan rotate token tunnel di dashboard Cloudflare.
- v0.2.1 (vc4): tambah tombol "Salin log" di samping label Log —
  menyalin seluruh buffer log app ke clipboard + toast "Log disalin"
  (permintaan user 2026-12-12, biar gampang kirim log tanpa
  screenshot). Tanpa perubahan lain.
- Bagian 2 v0.2.0 (vc3) CI hijau run 48989687303 (commit 5c1bb8d),
  release terbit, APK 38.897.133 byte sha256
  926c52d06d216954231b7c6654d9effdb7e7f1cf62fafe47dbfb5832b93a035f,
  cert sama v0.1.0. Isi: 11 tool tambahan persis mcp_server.py —
  read_file, write_file, read_file_chunk, write_file_chunk (base64
  chunk 32 KB), screencap, input (tap/swipe/keyevent/text, validasi
  sama), ui_dump (uiautomator + env dipanen dari /proc/1/environ,
  parse XML XmlPullParser, clickable maks 100), app (current/launch),
  screenrecord, install_apk, wake. Total 18 tool (PTY shell_* dibuang
  permanen). Tool Android lewat root shell native; file sementara
  /data/local/tmp disalin root ke tujuan + chmod 666 karena app tidak
  bisa membaca /data/local/tmp (SELinux). Belum terbukti di HP.
- Fix v0.1.1 (vc2) CI hijau run 48989369054 (commit 9464a4e), release
  terbit, APK 38.868.357 byte sha256
  72a1781b269f1c0929f1bfb2b4f79694fb5725fc4700b568f05dff9b1aa7399a,
  cert sama v0.1.0, assets/cacert.pem terbukti di dalam APK.
- Bug v0.1.0 (tes HP user 2026-12-12 22:02 WIB): server MCP + root jalan,
  tapi cloudflared mati exit 255 seketika tiap Start. Penyebab tidak
  terlihat karena TunnelManager memfilter baris log cloudflared (hanya
  ERR / error+failed yang ditampilkan). Tersangka utama dari analisis
  binary Go di Android: (1) DNS — resolver Go membaca /etc/resolv.conf
  yang tidak ada di Android, fallback 127.0.0.1:53 pasti gagal;
  (2) TLS — crypto/x509 tidak menemukan CA sistem (/etc/ssl/certs tidak
  ada). Keduanya terverifikasi ada di string binary terpin
  (/etc/resolv.conf, 127.0.0.1:53, SSL_CERT_FILE, TUNNEL_TOKEN).
- Fix v0.1.1 (vc2): semua baris stdout+stderr cloudflared diteruskan ke
  log app prefix "cloudflared:"; cek `libcloudflared.so --version` saat
  Start; bundel CA Mozilla assets/cacert.pem (189.475 byte, 113 cert,
  sha256 e356a5219f234da64b8589947e3a6f1ed9fc0906358c8d354d804bf3c0ff2f12)
  disalin ke filesDir + SSL_CERT_FILE; HOME=filesDir; token di-trim;
  cloudflared jalan lewat sesi su (script via stdin, token via env
  TUNNEL_TOKEN, tidak masuk argv) dan /etc/resolv.conf dipastikan
  berisi nameserver 1.1.1.1/8.8.8.8 di sesi yang sama (tulis langsung
  -> bind-mount file -> bind-mount salinan direktori /etc), hasil
  di-log. Fix belum terbukti di HP sampai user tes v0.1.1.
- Bagian 1 SELESAI 2026-12-12: CI hijau run 48987566340 (commit 807ced2),
  release v0.1.0 terbit. APK 38.754.582 byte, sha256
  `e8fd80087e3c1a9ff0bd158285d68871fa5dd3b3ae6c66a70cf0cdd080b92838`.
  Terverifikasi dari APK: package com.arbdevai.devmcp v0.1.0 vc1,
  minSdk 29 targetSdk 34, native-code arm64-v8a saja,
  libcloudflared.so 37.846.263 byte sha256 sama persis binary resmi
  terpin, extractNativeLibs=true, FGS specialUse + subtype property,
  tanda tangan v3 (v1/v2 dilewati AGP karena minSdk 29), cert SHA-256
  `48d69c3bb6f2f4aa540cbf9c84ea914b44281c457df6f8ec4ef9cd04105de39a`.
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

- v0.3.0: pindah tab, warna log live + filter, cek pembaruan
  menemukan versi terbaru, download + install dari dalam app
  (termasuk alur izin install pertama kali).
- Folder kerja /sdcard/DevMCP v0.2.5 (izin akses semua file, tombol
  Buka folder, fallback filesDir bila izin ditolak) — sebagian
  terbukti live 2026-12-12 malam (folder + ui_dump jalan).
- Tool selain 13 yang terverifikasi live (termasuk ui_dump sesudah
  fix v0.2.4).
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
