# MayaMadi Downloader (MMD)

Downloader Android serba bisa buatan Madi & Maya. Tempel link apa aja,
app deteksi sendiri sumbernya, lalu unduh dengan progres persen,
kecepatan MB/s, dan ETA — di UI maupun notifikasi.

Versi: **1.24** (versionCode 24) · Package: `com.maya.ytdl` ·
Lisensi: **GPL-3.0** (lihat [LICENSE](LICENSE))

Copyright (C) 2026 Madi & Maya

## Fitur

- **File besar / Google Drive (1.18, fix 1.19)** — 1.19: probe Drive
  mengikuti form halaman peringatan virus-scan sampai dapat URL
  uuid + 206 + nama/ukuran asli (1.18 cuma confirm=t, ke-probe
  jadi file HTML 2 KB lalu loop Range); halaman quota exceeded
  (EN/ID) dilaporkan jujur dan berhenti, uuid kedaluwarsa di
  tengah download diambil ulang otomatis, server tanpa Range
  jatuh ke stream bukan loop segmen.
- **File besar / Google Drive (1.18)** — downloader pengganti
  bawaan Chrome: multi-connection per segmen (16 koneksi umum,
  8 buat Drive) buat kecepatan penuh, resume per segmen yang
  persisten (koneksi putus, STOP, app ditutup, HP restart ->
  lanjut dari segmen terakhir, bukan dari nol), retry otomatis
  dengan backoff. Link Drive bentuk apa pun (`/file/d/.../view`,
  `open?id=`, `uc?id=`, `download?id=`) dikenali dan halaman
  peringatan virus-scan file besar dilewati otomatis. Integrasi
  Chrome lewat Share -> MMD, Open with link Drive, dan teks
  terpilih; link yang masuk langsung download sendiri. Android
  tidak mengizinkan mengganti downloader bawaan Chrome secara
  native, jadi intent/share ini jalur maksimalnya.

- **YouTube** — video 1080p / 720p / 360p (MP4 bersuara) dan audio.
  Video+audio yang terpisah dari YouTube digabung otomatis pakai
  muxer MP4 sendiri (salin byte langsung, target 1 GB di bawah
  30 detik), fallback ke MediaMuxer Android kalau perlu.
  Sejak 1.9 gabungan ditulis ke penyimpanan internal app dulu
  (di 1.8 mux langsung ke MediaStore lewat FUSE cuma 1 MB/s di
  sebagian HP), baru dipindah ke folder Download sekali jalan
  dengan progres tahap pindah. Di 1.10 file sementara + gabungan
  di filesDir internal murni, salin gabung paralel 4 thread, dan
  kotak log diperbaiki (sebelumnya log tergeser melewati ujung
  teks sehingga kelihatan kosong). Di 1.11 muxer sendiri mendukung
  fragmented MP4 (fMP4/DASH, format stream adaptif YouTube yang
  tabel sample moov-nya kosong): sample dibaca dari fragmen
  moof/traf/trun dan tabelnya dibangun ulang, jadi jalur gabung
  cepat tidak lagi fallback ke MediaMuxer buat video YouTube.
- **Facebook** — video publik HD/SD dari link `facebook.com` /
  `fb.watch`, tanpa login. Link `share/v`, `share/r`, reel, watch,
  `video.php`, dan `/videos/` didukung. Sejak 1.13 jalur FB tidak
  lagi memakai User-Agent Chrome (facebook.com membalas HTTP 400
  buat UA Chrome di link reel/share): dicoba berurutan URL asli dan
  kanonis reel/watch dengan UA app, redirect share diikuti sampai
  ID video ketemu, lalu `playable_url` / `browser_native_*_url` /
  `og:video` diparse dari HTML. Log mencatat status HTTP + pola
  yang ketemu tiap percobaan. Video privat/wajib login tetap tidak
  bisa — app tidak minta password/cookie. Sejak 1.14 pesan gagal
  di status utama ringkas; daftar percobaan FB yang panjang hanya
  tampil di kotak log, tidak memenuhi layar.
- **Dailymotion** — sejak 1.17 link `dailymotion.com/video/...`
  dan `dai.ly/...` dideteksi sendiri; info video diambil dari
  metadata player publik (tanpa login), stream HLS-nya diunduh
  lewat jalur HLS yang sama dengan varian sesuai pilihan Format,
  judul dari metadata jadi nama file. Audio rendition terpisah
  di master playlist digabung muxer sendiri. Video privat /
  berpassword / dibatasi wilayah dilaporkan jujur.
- **TikTok** — sejak 1.17 link `tiktok.com/@user/video/...`,
  `vt.tiktok.com/...`, dan `vm.tiktok.com/...` dideteksi sendiri;
  stream diambil dari halaman video publik tanpa login, diutamakan
  `playAddr` yang tanpa watermark (fallback `downloadAddr`
  ber-watermark kalau playAddr tidak ada). Media CDN TikTok butuh
  Referer halaman + cookie tamu dari fetch halaman publik itu
  (bukan cookie akun). Video privat / wajib login / dibatasi
  wilayah dilaporkan jujur.
- **X (Twitter)** — video dari postingan publik, varian MP4 sesuai
  pilihan kualitas, tanpa login.
- **Halaman web umum** — dicari videonya otomatis dari `og:video`,
  `twitter:player:stream`, atau tag `<video>` / `<source>`.
- **Stream HLS (.m3u8)** — segmen diunduh paralel lalu digabung;
  AES-128 standar didukung, DRM (Widevine/FairPlay) tidak bisa.
- **File apa aja** — ZIP, RAR, 7z, APK, PDF, gambar, audio, dokumen,
  dll. Nama file dari Content-Disposition / ujung URL, ekstensi dari
  Content-Type kalau URL tidak punya. Sejak 1.12 ekstensi file dikenal
  di segmen path mana pun terdeteksi sebagai file — termasuk pola
  SourceForge `.../file.iso/download` — dan link SourceForge
  diarahkan langsung ke host mirror resminya. Jalur file memakai
  User-Agent app (UA Chrome palsu kena 403 challenge Cloudflare di
  SourceForge), header Accept/Accept-Language wajar, dan cookie
  sederhana diteruskan antar-redirect. Log menampilkan URL akhir
  sesudah redirect + ukuran file.
- **Pilihan kualitas video** muncul buat link video; **file langsung**
  tampil nama + ukurannya lalu tinggal klik DOWNLOAD.
- **Download ngebut** — 24 koneksi paralel, chunk Range 512 KB,
  koneksi HTTP dipakai ulang (keep-alive) buat menembus throttle
  per-koneksi. Kena 403/429 dihadapi backoff, bukan makin ngegas.
- **Download di latar** — jalan di foreground service dengan
  notifikasi progres + tombol STOP. App diminimalkan atau digeser
  dari recent tidak membatalkan download.
- **Resume** — koneksi putus di tengah chunk dilanjutkan dari byte
  terakhir, bukan dari nol.
- **Progres lengkap** — persen, MB/s, ETA, dan bar progres di UI dan
  notifikasi untuk semua jalur: video, gabung, HLS, dan file biasa.
- **Form clear otomatis (1.15)** — download selesai sukses atau
  tombol **STOP** diklik: kolom Link dikosongkan, teks deteksi +
  pilihan Format + progress bar di-reset. Log dan status hasil
  ("Selesai! ..." / "Download dihentikan.") tetap tampil. Kalau
  download gagal, form tidak di-clear supaya link bisa di-retry.
- **Subtitle otomatis YouTube (1.20)** — toggle ON/OFF
  "Download subtitle otomatis (.srt)" di bawah pilihan Format,
  default ON, pilihan tersimpan. Tiap video YouTube yang
  diunduh, subtitle-nya ikut otomatis (prioritas Bahasa
  Indonesia, auto-translate ke Indonesia kalau track-nya bahasa
  lain, fallback bahasa asli) jadi file `.srt` dengan nama
  dasar sama persis dengan videonya dan sefolder, supaya player
  langsung mengenalinya. Gagal subtitle tidak menggagalkan
  download video; alasannya ditulis di log.
- **Folder tujuan otomatis + pilihan folder (1.20)** — video ke
  folder **Video/Movies**, audio MP3/MP4 audio/M4A ke folder
  **Music**, ZIP/RAR/APK/PDF/gambar/lain-lain ke folder
  **Download** saja. Menu **Folder:** buat memilih folder tujuan
  video sendiri (pemilih folder Android, pilihan tersimpan,
  tombol Reset buat balik otomatis); folder pilihan tidak bisa
  diakses -> fallback otomatis, download tidak gagal.
- **Nama file Unicode utuh (1.21)** — judul hanzi/emoji tidak
  lagi jadi garis bawah; yang diganti cuma karakter terlarang
  filesystem. Nama video dan `.srt` selalu sama persis.
- **Bahasa subtitle: ID / Auto to ID / Malay / EN (1.23)** —
  dropdown "Bahasa subtitle:" di bawah toggle subtitle, default
  **Auto to ID** (auto-translate ke Indonesia dari track asli
  video), pilihan tersimpan. Fix bug 1.22 subtitle turun bahasa
  Cina: `&tlang=id` di URL playlist HLS timedtext diabaikan
  YouTube; sekarang parameter `lang=` diganti per segmen
  timedtext (terbukti menghasilkan Indonesia) dan bahasa hasil
  diverifikasi dari header VTT. Nama file `.id.srt` (ID/Auto to
  ID), `.ms.srt` (Malay), `.en.srt` (EN). Kalau jalur bahasa
  pilihan gagal semua, bahasa asli diturunkan dengan catatan
  jelas di log, tidak diam-diam.
- **Auto to ID tahan banting + Hanya subtitle (1.24)** — track
  bahasa pilihan langsung dicoba duluan di semua mode, lalu
  semua track asli dicoba bergantian (`lang=` buat track ASR,
  `&tlang=` buat track manual yang `lang=`-nya balik kosong),
  HTTP 429 rate-limit di-retry backoff, tiap jalur gagal
  dicatat di log (status + sebab), bahasa asli hanya turun
  sesudah semua jalur habis dengan nama jujur. Tombol
  **"Hanya subtitle (.srt)"**: tempel link, pilih bahasa,
  tekan tombol itu = cuma `.srt` yang turun, video tidak
  didownload ulang; nama dari judul video + kode bahasa,
  folder sama seperti aturan video.
- **Download stabil: watchdog + retry + resume (1.22)** —
  koneksi macet >20 detik diputus dan potongannya diulang dari
  byte terakhir lewat koneksi baru, retry per potongan dengan
  backoff, satu worker gagal tidak membatalkan worker lain,
  dan bitmap potongan selesai disimpan: STOP/gagal/app mati,
  tekan DOWNLOAD lagi link+format yang sama = resume.

## Cara pakai

1. Salin link (YouTube / Facebook / X / halaman web / file apa pun).
2. Buka MMD, klik **Paste** (atau tempel manual). App langsung
   mendeteksi sumbernya:
   - Video → pilih kualitas (1080p / 720p / 360p / Audio).
   - File → nama dan ukuran tampil, tanpa pilihan kualitas.
3. Klik **DOWNLOAD**. Progres kelihatan di app dan notifikasi.
   App boleh diminimalkan; berhentiin pakai tombol **STOP**.

## Batas (jujur)

- Video Facebook/X yang **privat atau wajib login** tidak bisa
  diunduh. App ini tidak pernah minta password atau cookie akun.
- Stream **DRM** (Widevine/FairPlay) tidak bisa diunduh.
- Halaman web yang videonya dimuat player JavaScript khusus mungkin
  tidak ketemu videonya — app akan bilang jujur di log.
- Audio "MP3" dari YouTube adalah audio asli YouTube (m4a/opus);
  MP3 murni butuh converter yang tidak disertakan.

## Cara build manual

Tanpa Gradle. Butuh Android SDK build-tools 34, JDK 17, dan jar
dependensi NewPipeExtractor dkk di folder `../libs` relatif terhadap
folder ini (lihat `build-v17.py`).

```bash
python3 build-v23.py
```

Hasilnya APK v1.23 di folder induk, ditandatangani
debug keystore lokal (`~/.android/debug.keystore`). Ikon launcher
PNG tidak disertakan di repo ini; sediakan `res/mipmap-*/ic_launcher*.png`
sendiri sebelum build.

Struktur sumber:

- `src/com/maya/ytdl/MainActivity.java` — UI + deteksi link.
- `src/com/maya/ytdl/DownloadService.java` — foreground service,
  routing sumber, progres, notifikasi.
- `src/com/maya/ytdl/ParallelDownloader.java` — downloader Range
  paralel 24 koneksi chunk 512 KB.
- `src/com/maya/ytdl/Mp4Muxer.java` — muxer MP4 murni Java
  (gabung video+audio cepat).
- `src/com/maya/ytdl/SourceResolver.java` — deteksi + resolusi
  FB/X/web/file langsung.
- `src/com/maya/ytdl/HlsDownloader.java` — pengunduh HLS.
- `src/com/maya/ytdl/StreamPicker.java`, `AndroidClient.java` —
  pemilihan stream YouTube.
- `src/com/maya/ytdl/SubtitleDownloader.java` — subtitle
  otomatis YouTube jadi `.srt`.
- `src/com/maya/ytdl/ResumableDownloader.java` — jalur file
  langsung dengan resume.

## Lisensi

GNU General Public License v3.0 (GPL-3.0). Lihat [LICENSE](LICENSE).
