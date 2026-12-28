package com.maya.ytdl;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.MediaStore;

import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.StreamExtractor;
import org.schabi.newpipe.extractor.stream.SubtitlesStream;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// MayaMadi Downloader (MMD) 1.10 - download jalan di Foreground Service,
// bukan di
// Activity. Jadi app diminimalkan / digeser dari recent TIDAK membatalkan
// download (di v4 onDestroy Activity membatalkan semuanya).
// - Notifikasi persisten dengan progres + kecepatan + ETA + tombol STOP.
// - Partial WakeLock selama download biar CPU tidak tidur.
// - STOP bisa dari notifikasi maupun tombol STOP di UI.
// - v6: 12 koneksi chunk 2 MB (ParallelDownloader), video+audio format
//   terpisah (1080p) diunduh BERSAMAAN lalu digabung MediaMuxer +
//   verifikasi track hasil gabungan.
// - v7: gabung per BLOK 5 detik langsung ke MediaStore fd, progres %.
//   Di HP Madi tetap cuma 3 MB/s (~5 menit buat 960 MB).
// - 1.8: gabung pakai muxer MP4 sendiri (Mp4Muxer, salin byte
//   transferTo, tanpa per-sample JNI) target 1 GB < 30 detik;
//   fallback otomatis ke MediaMuxer v7 kalau struktur sumber aneh.
//   Download 24 koneksi chunk 512 KB keep-alive. Multi-sumber:
//   YouTube, Facebook, X, halaman web (og:video), HLS, dan file
//   langsung apa pun. Progres % + MB/s + ETA di semua jalur.
// - 1.9: di HP Madi gabung 1.8 malah 1 MB/s karena mux langsung ke
//   MediaStore FileDescriptor lewat FUSE (transferTo jatuh ke
//   potongan kecil). Sekarang gabung SELALU ke file internal app
//   dulu (sendfile beneran), baru dipindah ke Download sekali jalan
//   buffer 4 MB + progres tahap pindah. Log menampilkan jalur salin
//   + kecepatan tiap tahap (gabung, pindah).
// - 1.10: log kosong diperbaiki (scroll log melewati ujung teks);
//   file sementara + gabungan di filesDir internal murni (cacheDir
//   di sebagian HP tetap lewat FUSE), salin gabung paralel 4 thread
//   ke offset masing-masing, tanpa fsync di akhir gabung.
public class DownloadService extends Service {

    public static final String ACTION_START = "com.maya.ytdl.START";
    public static final String ACTION_STOP = "com.maya.ytdl.STOP";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_FMT = "fmt";
    public static final String EXTRA_SUBTITLE = "subtitle";
    public static final String EXTRA_SUBTITLE_LANG = "subtitle_lang";
    public static final String EXTRA_FOLDER = "folder";
    public static final String EXTRA_SUBTITLE_ONLY = "subtitle_only";

    private static final String CHANNEL_ID = "ytdl_download";
    private static final int NOTIF_ID = 1001;

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    private static boolean newPipeReady = false;

    private final java.util.List<ParallelDownloader> activeDownloaders =
            java.util.Collections.synchronizedList(
                    new java.util.ArrayList<ParallelDownloader>());
    private final java.util.List<ResumableDownloader> activeResumable =
            java.util.Collections.synchronizedList(
                    new java.util.ArrayList<ResumableDownloader>());
    private Thread downloadThread;
    private volatile boolean cancelRequested = false;
    private PowerManager.WakeLock wakeLock;
    private long lastUiProgressMs = 0;
    private long lastNotifMs = 0;
    private String currentTitle = "";
    private String folderUri;

    // Akuntansi progres gabungan (video slot 0 + audio slot 1) buat
    // persen, kecepatan (EMA), dan ETA yang ditampilkan ke pengguna.
    private final long[] slotDownloaded = new long[2];
    private final long[] slotTotal = new long[2];
    private int progressCapPct = 100;
    private int maxPctShown = 0;
    private long speedSampleMs = 0;
    private long speedSampleBytes = 0;
    private double speedEmaBps = 0;

    // Downloader NewPipeExtractor berbasis HttpURLConnection bawaan Android.
    static class AndroidDownloader extends Downloader {
        @Override
        public Response execute(Request request)
                throws IOException, ReCaptchaException {
            IOException last = null;
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    return executeOnce(request);
                } catch (IOException e) {
                    last = e;
                    try {
                        Thread.sleep(1500L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            throw last;
        }

        private Response executeOnce(Request request)
                throws IOException, ReCaptchaException {
            HttpURLConnection c =
                    (HttpURLConnection) new URL(request.url()).openConnection();
            c.setRequestMethod(request.httpMethod());
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(30000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            if (request.headers() != null) {
                for (Map.Entry<String, List<String>> e : request.headers().entrySet()) {
                    if (e.getKey() == null) {
                        continue;
                    }
                    for (String v : e.getValue()) {
                        c.addRequestProperty(e.getKey(), v);
                    }
                }
            }
            if (request.dataToSend() != null && request.dataToSend().length > 0) {
                c.setDoOutput(true);
                c.getOutputStream().write(request.dataToSend());
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = "";
            if (in != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                body = out.toString("UTF-8");
            }
            Map<String, List<String>> headers = new HashMap<>();
            for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
                if (e.getKey() != null) {
                    headers.put(e.getKey(), e.getValue());
                }
            }
            return new Response(code, c.getResponseMessage(), headers, body,
                    request.url());
        }
    }

    private static synchronized void ensureNewPipe() {
        if (!newPipeReady) {
            NewPipe.init(new AndroidDownloader());
            newPipeReady = true;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            requestCancel();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            if (DownloadState.running) {
                return START_NOT_STICKY;
            }
            final String url = intent.getStringExtra(EXTRA_URL);
            final int fmt = intent.getIntExtra(EXTRA_FMT, 1);
            final boolean subtitleOn =
                    intent.getBooleanExtra(EXTRA_SUBTITLE, true);
            final int subtitleLang = intent.getIntExtra(
                    EXTRA_SUBTITLE_LANG, SubtitleDownloader.MODE_AUTO_ID);
            final boolean subtitleOnly = intent.getBooleanExtra(
                    EXTRA_SUBTITLE_ONLY, false);
            folderUri = intent.getStringExtra(EXTRA_FOLDER);
            if (url == null || url.trim().isEmpty()) {
                stopSelf();
                return START_NOT_STICKY;
            }
            startForegroundWithNotification("Lagi ngambil info video...", 0);
            acquireWakeLock();
            cancelRequested = false;
            synchronized (activeDownloaders) {
                activeDownloaders.clear();
            }
            synchronized (activeResumable) {
                activeResumable.clear();
            }
            resetProgressAccounting(100);
            DownloadState.clearLog();
            DownloadState.setProgress(0);
            DownloadState.setStatus("Lagi ngambil info video...");
            DownloadState.setRunning(true);
            log("Link: " + url);
            downloadThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runJob(url.trim(), fmt, subtitleOn, subtitleLang, subtitleOnly);
                }
            });
            downloadThread.start();
        }
        return START_NOT_STICKY;
    }

    // App digeser dari recent: JANGAN berhenti. Foreground service tetap
    // jalan sampai download selesai / di-STOP dari notifikasi.
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // sengaja kosong
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        super.onDestroy();
    }

    private void requestCancel() {
        cancelRequested = true;
        synchronized (activeDownloaders) {
            for (ParallelDownloader d : activeDownloaders) {
                d.cancel();
            }
        }
        synchronized (activeResumable) {
            for (ResumableDownloader d : activeResumable) {
                d.cancel();
            }
        }
        if (downloadThread != null) {
            downloadThread.interrupt();
        }
        DownloadState.setStatus("Membatalkan...");
        log("Membatalkan download...");
    }

    private void runJob(final String url, final int fmt,
                        final boolean subtitleOn,
                        final int subtitleLang,
                        final boolean subtitleOnly) {
        File tmpAudio = null;
        boolean success = false;
        boolean cancelled = false;
        try {
            SourceResolver.Kind kind = SourceResolver.detect(url);
            log("Sumber terdeteksi: " + SourceResolver.kindLabel(kind));
            if (kind != SourceResolver.Kind.YOUTUBE) {
                downloadGeneric(url, fmt, kind);
                success = true;
                return;
            }
            ensureNewPipe();
            StreamExtractor ex = NewPipe.getServiceByUrl(url)
                    .getStreamExtractor(url);
            ex.fetchPage();
            String title = ex.getName();
            currentTitle = title;
            log("Judul: " + title);
            if (subtitleOnly) {
                // v1.24 (Madi): hanya .srt, video tidak didownload
                // ulang. Nama + folder sama seperti aturan video.
                log("Mode hanya subtitle (.srt), video tidak "
                        + "didownload.");
                downloadSubtitle(ex, title, subtitleLang);
                DownloadState.setProgress(100);
                DownloadState.setStatus(
                        "Selesai! Subtitle ada di folder tujuan.");
                success = true;
                return;
            }
            if (fmt <= 2) {
                int maxH = fmt == 0 ? 1080 : fmt == 1 ? 720 : 360;
                downloadVideo(ex, url, title, maxH);
            } else {
                AudioStream pick = StreamPicker.pickAudio(
                        ex.getAudioStreams(), fmt == 4);
                if (pick == null) {
                    throw new Exception(
                            "Tidak ada stream audio yang bisa diunduh.");
                }
                String ext = StreamPicker.suffixOf(pick.getFormat());
                log("Audio: " + pick.getAverageBitrate() + " kbps, ." + ext);
                if (fmt == 3) {
                    log("Catatan: audio asli YouTube format ."
                            + ext + " (MP3 murni butuh converter).");
                }
                tmpAudio = downloadOne(pick.getContent(), "tmp_a", 24, 100, 0,
                        null, resumeKeyFor(url, "a" + fmt));
                saveToDownloads(tmpAudio,
                        safeName(title) + "." + ext,
                        StreamPicker.mimeOf(pick.getFormat(), "audio/mp4"));
                DownloadState.setProgress(100);
                DownloadState.setStatus("Selesai! File ada di folder tujuan.");
                log("SELESAI.");
            }
            if (subtitleOn && !cancelRequested) {
                // v1.20: subtitle otomatis ikut sesudah video/audio.
                // Gagal subtitle TIDAK menggagalkan download utama.
                try {
                    downloadSubtitle(ex, title, subtitleLang);
                } catch (Exception subErr) {
                    log("Subtitle otomatis gagal: "
                            + subErr.getMessage());
                }
                DownloadState.setProgress(100);
                DownloadState.setStatus(
                        "Selesai! File ada di folder tujuan.");
            }
            success = true;
        } catch (ParallelDownloader.CancelledException ce) {
            cancelled = true;
            DownloadState.setStatus("Download dihentikan.");
            log("Download dihentikan.");
            DownloadState.setProgress(0);
        } catch (final Exception e) {
            if (cancelRequested) {
                cancelled = true;
                DownloadState.setStatus("Download dihentikan.");
                log("Download dihentikan.");
            } else {
                // v1.14: status utama ringkas; pesan panjang /
                // diagnostik hanya masuk kotak log.
                String msg = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
                String detail = e instanceof SourceResolver.ResolveException
                        ? ((SourceResolver.ResolveException) e).detail : null;
                DownloadState.setStatus("Gagal: " + shortStatus(msg));
                log("ERROR: " + msg);
                if (detail != null && !detail.isEmpty()) {
                    log(detail);
                }
            }
            DownloadState.setProgress(0);
        } finally {
            // v1.22: sukses saja file sementara dihapus; gagal/STOP
            // .part + state resume disimpan buat lanjut DOWNLOAD lagi.
            if (success) {
                deleteQuietly(tmpAudio);
            }
            // v1.15 (permintaan Madi): sesudah selesai sukses atau
            // dihentikan (STOP), form di-clear — kolom Link kosong,
            // deteksi + Format + progress bar reset. Log TIDAK
            // dihapus dan status hasil ("Selesai! ..." / "Download
            // dihentikan.") tetap tampil sampai link baru ditempel.
            // Gagal/error tidak clear, biar link bisa di-retry.
            if (success || cancelled) {
                DownloadState.requestFormClear(url);
                DownloadState.setProgress(0);
            }
            DownloadState.setRunning(false);
            releaseWakeLock();
            finishNotification(success, cancelled);
            stopSelf();
        }
    }

    // v1.20: subtitle YouTube -> file .srt di folder Download.
    // Track dari extractor (VTT), prioritas Bahasa Indonesia;
    // track bahasa lain dicoba auto-translate ke Indonesia dulu.
    private void downloadSubtitle(StreamExtractor ex, String title,
                                  int subtitleLang)
            throws Exception {
        log("Download subtitle otomatis (pilihan "
                + SubtitleDownloader.modeLabel(subtitleLang) + ")...");
        List<SubtitlesStream> tracks =
                ex.getSubtitles(org.schabi.newpipe.extractor.MediaFormat.VTT);
        if (tracks == null || tracks.isEmpty()) {
            tracks = ex.getSubtitlesDefault();
        }
        if (tracks == null || tracks.isEmpty()) {
            throw new Exception("Video ini tidak punya subtitle "
                    + "yang bisa diunduh.");
        }
        StringBuilder trackLangs = new StringBuilder();
        for (SubtitlesStream t : tracks) {
            if (trackLangs.length() > 0) {
                trackLangs.append(", ");
            }
            trackLangs.append(SubtitleDownloader.langOf(t));
        }
        log("Subtitle tersedia: " + tracks.size() + " track ("
                + trackLangs + ").");
        DownloadState.setProgress(50);
        SubtitleDownloader.Result r = SubtitleDownloader.download(
                tracks, subtitleLang,
                new SubtitleDownloader.Logger() {
                    @Override public void log(String msg) {
                        DownloadService.this.log(msg);
                    }
                });
        log("Subtitle: " + r.note
                + " | bahasa asal " + r.sourceLang
                + (r.autoGenerated ? " (otomatis)" : " (manual)")
                + " -> ." + r.langTag + ".srt");
        File tmp = new File(getFilesDir(), "tmp_sub.srt");
        try (FileOutputStream os = new FileOutputStream(tmp)) {
            os.write(r.srt.getBytes("UTF-8"));
        }
        try {
            saveToDownloads(tmp,
                    safeName(title) + "." + r.langTag + ".srt",
                    "application/x-subrip");
        } finally {
            deleteQuietly(tmp);
        }
        log("Subtitle selesai: " + safeName(title) + "."
                + r.langTag + ".srt");
    }

    // Alur video sama dengan v4: progresif extractor -> fallback client
    // Android -> gabung video-only + audio (MediaMuxer) -> 2 file terpisah.
    private void downloadVideo(StreamExtractor ex, String url,
                               String title, int maxH) throws Exception {
        File tmpVideo = null;
        File tmpAudio = null;
        File tmpMerged = null;
        boolean saved = false;
        try {
            if (maxH < 1080) {
                VideoStream prog = StreamPicker.pickVideo(
                        ex.getVideoStreams(), maxH);
                if (prog != null) {
                    log("Video: " + prog.getResolution() + " (dengan suara)");
                    tmpVideo = downloadOne(prog.getContent(), "tmp_v", 24, 100, 0,
                            null, resumeKeyFor(url, "v" + maxH));
                    saveToDownloads(tmpVideo,
                            safeName(title) + "."
                                    + StreamPicker.suffixOf(prog.getFormat()),
                            StreamPicker.mimeOf(prog.getFormat(), "video/mp4"));
                    DownloadState.setProgress(100);
                    DownloadState.setStatus("Selesai! File ada di folder tujuan.");
                    log("SELESAI.");
                    saved = true;
                    return;
                }
                log("Versi bersuara langsung (progresif) tidak ada dari"
                        + " extractor, coba client Android...");
                DownloadState.setStatus("Lagi nyari versi bersuara...");
                String videoId = extractVideoId(url);
                AndroidClient.Progressive ap = null;
                if (videoId != null) {
                    ap = AndroidClient.fetchProgressive(videoId, maxH);
                }
                if (ap != null) {
                    log("Video: " + ap.height + "p (dengan suara, via Android)");
                    tmpVideo = downloadOne(ap.url, "tmp_v", 24, 100, 0,
                            null, resumeKeyFor(url, "v" + maxH));
                    saveToDownloads(tmpVideo, safeName(title) + ".mp4",
                            "video/mp4");
                    DownloadState.setProgress(100);
                    DownloadState.setStatus("Selesai! File ada di folder tujuan.");
                    log("SELESAI.");
                    saved = true;
                    return;
                }
            }
            VideoStream vo = StreamPicker.pickVideoOnlyMp4(
                    ex.getVideoOnlyStreams(), maxH);
            AudioStream au = StreamPicker.pickAudioM4a(ex.getAudioStreams());
            if (vo == null || au == null) {
                throw new Exception(
                        "Tidak ada stream video/audio yang bisa diunduh.");
            }
            if (maxH == 1080 && vo.getHeight() < 1080) {
                log("1080p tidak tersedia, ambil " + vo.getHeight() + "p");
            }
            log("Video: " + vo.getResolution()
                    + " + audio terpisah dari YouTube, diunduh bersamaan"
                    + " lalu digabung biar bersuara...");
            log("Audio gabungan: " + au.getAverageBitrate() + " kbps, ."
                    + StreamPicker.suffixOf(au.getFormat()));
            // Video (24 koneksi) + audio (6 koneksi) BERSAMAAN, bukan
            // bergantian - total tetap wajar buat rate-limit YouTube.
            resetProgressAccounting(92);
            final File[] both = new File[2];
            final Exception[] bothErr = new Exception[1];
            final String vUrl = vo.getContent();
            final String aUrl = au.getContent();
            Thread tVideo = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        both[0] = downloadOne(vUrl, "tmp_v", 24, 92, 0,
                                null, resumeKeyFor(url, "v" + maxH));
                    } catch (Exception e) {
                        synchronized (bothErr) {
                            if (bothErr[0] == null) {
                                bothErr[0] = e;
                            }
                        }
                        requestCancelQuiet();
                    }
                }
            });
            Thread tAudio = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        both[1] = downloadOne(aUrl, "tmp_a", 6, 92, 1,
                                null, resumeKeyFor(url, "a" + maxH));
                    } catch (Exception e) {
                        synchronized (bothErr) {
                            if (bothErr[0] == null) {
                                bothErr[0] = e;
                            }
                        }
                        requestCancelQuiet();
                    }
                }
            });
            tVideo.start();
            tAudio.start();
            tVideo.join();
            tAudio.join();
            tmpVideo = both[0];
            tmpAudio = both[1];
            if (bothErr[0] != null) {
                throw bothErr[0];
            }
            DownloadState.setStatus("Lagi gabung video + audio... 0%");
            DownloadState.setProgress(92);
            updateNotification("Lagi gabung video + audio... 0%", 92);
            // v1.9: gabung SELALU ke file internal app dulu (cacheDir,
            // jalur file biasa), baru dipindah ke folder Download
            // sekali jalan. Di 1.8 mux langsung ke MediaStore
            // FileDescriptor lewat FUSE dan di HP Madi cuma 1 MB/s.
            // Gagal -> MediaMuxer ke file internal -> 2 file.
            tmpMerged = chooseMergeFile(
                    tmpVideo.length() + tmpAudio.length());
            boolean merged = fastMergeToFile(tmpVideo, tmpAudio,
                    tmpMerged);
            if (!merged && !cancelRequested) {
                merged = mergeMp4(tmpVideo, tmpAudio, tmpMerged);
            }
            if (merged && !cancelRequested) {
                moveMergedToDownloads(tmpMerged,
                        safeName(title) + ".mp4");
            }
            if (cancelRequested) {
                throw new ParallelDownloader.CancelledException();
            }
            saved = true;
            if (merged) {
                DownloadState.setProgress(100);
                DownloadState.setStatus("Selesai! File ada di folder tujuan.");
                log("SELESAI (video+suara digabung).");
            } else {
                saveToDownloads(tmpVideo,
                        safeName(title) + "_video.mp4", "video/mp4");
                saveToDownloads(tmpAudio,
                        safeName(title) + "_audio.m4a", "audio/mp4");
                DownloadState.setProgress(100);
                DownloadState.setStatus("Selesai (2 file: video + audio terpisah).");
                log("Catatan: gabung gagal, disimpan 2 file: "
                        + "_video (tanpa suara) dan _audio.");
            }
        } finally {
            // v1.22: gagal/STOP jangan hapus .part video/audio,
            // DOWNLOAD lagi link+format sama = resume potongan.
            if (saved) {
                deleteQuietly(tmpVideo);
                deleteQuietly(tmpAudio);
            } else if (tmpVideo != null || tmpAudio != null) {
                log("Progres download tersimpan. Tekan DOWNLOAD lagi "
                        + "link+format yang sama buat lanjut, "
                        + "tidak dari nol.");
            }
            deleteQuietly(tmpMerged);
        }
    }

    // Batalkan semua downloader aktif tanpa mengubah status UI
    // (dipakai kalau salah satu dari video/audio gagal duluan).
    private void requestCancelQuiet() {
        synchronized (activeDownloaders) {
            for (ParallelDownloader d : activeDownloaders) {
                d.cancel();
            }
        }
    }

    private synchronized void resetProgressAccounting(int capPct) {
        slotDownloaded[0] = 0;
        slotDownloaded[1] = 0;
        slotTotal[0] = 0;
        slotTotal[1] = 0;
        progressCapPct = capPct;
        maxPctShown = 0;
        speedSampleMs = 0;
        speedSampleBytes = 0;
        speedEmaBps = 0;
        lastUiProgressMs = 0;
        lastNotifMs = 0;
    }

    // Update progres satu slot, hitung persen gabungan + kecepatan + ETA,
    // lalu tampilkan ke UI dan notifikasi (ter-throttle).
    private void onSlotProgress(int slot, long downloaded, long total) {
        String text;
        int pct;
        synchronized (this) {
            slotDownloaded[slot] = downloaded;
            if (total > 0) {
                slotTotal[slot] = total;
            }
            long aggDown = slotDownloaded[0] + slotDownloaded[1];
            long aggTotal = slotTotal[0] + slotTotal[1];
            long now = System.currentTimeMillis();
            if (speedSampleMs == 0) {
                speedSampleMs = now;
                speedSampleBytes = aggDown;
            } else if (now - speedSampleMs >= 500) {
                double inst = (aggDown - speedSampleBytes) * 1000.0
                        / (now - speedSampleMs);
                if (inst >= 0) {
                    speedEmaBps = speedEmaBps == 0
                            ? inst : speedEmaBps * 0.7 + inst * 0.3;
                }
                speedSampleMs = now;
                speedSampleBytes = aggDown;
            }
            if (aggTotal <= 0) {
                return;
            }
            pct = (int) Math.min(progressCapPct,
                    aggDown * progressCapPct / aggTotal);
            if (pct < maxPctShown) {
                pct = maxPctShown;
            } else {
                maxPctShown = pct;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Download... ").append(pct).append("% \u2022 ")
                    .append(formatSize(aggDown)).append(" / ")
                    .append(formatSize(aggTotal));
            if (speedEmaBps > 0) {
                sb.append(" \u2022 ").append(formatSpeed(speedEmaBps));
                long remain = aggTotal - aggDown;
                if (remain > 0) {
                    sb.append(" \u2022 sisa ~")
                            .append(formatEta(remain / speedEmaBps));
                }
            }
            text = sb.toString();
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastUiProgressMs > 200 || pct >= progressCapPct) {
                lastUiProgressMs = nowMs;
                DownloadState.setProgress(pct);
                DownloadState.setStatus(text);
            } else {
                return;
            }
            if (nowMs - lastNotifMs <= 700 && pct < progressCapPct) {
                return;
            }
            lastNotifMs = nowMs;
        }
        updateNotification(text, pct);
    }

    private static String formatSpeed(double bps) {
        if (bps >= 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.1f MB/s",
                    bps / (1024 * 1024)).replace('.', ',');
        }
        return String.format(java.util.Locale.US, "%.0f KB/s", bps / 1024);
    }

    private static String formatEta(double seconds) {
        long s = Math.max(1, Math.round(seconds));
        if (s < 60) {
            return s + " dtk";
        }
        long m = s / 60;
        long r = s % 60;
        if (m < 60) {
            return r == 0 ? m + " mnt" : m + " mnt " + r + " dtk";
        }
        return (m / 60) + " jam " + (m % 60) + " mnt";
    }

    private File downloadOne(final String streamUrl, String prefix,
                             int connections, final int capPct,
                             final int slot) throws Exception {
        return downloadOne(streamUrl, prefix, connections, capPct, slot,
                null);
    }

    // Kunci resume YouTube: video+format sama = .part yang sama,
    // walau URL stream-nya baru tiap resolve. Ukuran total tetap
    // divalidasi downloader, beda ukuran = mulai bersih.
    private String resumeKeyFor(String pageUrl, String suffix) {
        String id = extractVideoId(pageUrl);
        return resumeKey((id != null ? id : pageUrl) + "|" + suffix,
                suffix);
    }

    private File downloadOne(final String streamUrl, String prefix,
                             int connections, final int capPct,
                             final int slot,
                             java.util.Map<String, String> headers)
            throws Exception {
        return downloadOne(streamUrl, prefix, connections, capPct, slot,
                headers, null);
    }

    private File downloadOne(final String streamUrl, String prefix,
                             int connections, final int capPct,
                             final int slot,
                             java.util.Map<String, String> headers,
                             String resumeKey)
            throws Exception {
        final File tmp;
        final File state;
        if (resumeKey != null) {
            tmp = new File(resumeDir(), resumeKey + ".part");
            state = new File(resumeDir(), resumeKey + ".state");
        } else {
            tmp = File.createTempFile(prefix, ".bin", tmpDir());
            state = null;
        }
        if (slot == 0 && progressCapPct != capPct) {
            resetProgressAccounting(capPct);
        }
        final ParallelDownloader dl = new ParallelDownloader(connections);
        dl.setExtraHeaders(headers);
        dl.setLogListener(new ParallelDownloader.LogListener() {
            @Override
            public void onLog(String s) {
                log(s);
            }
        });
        activeDownloaders.add(dl);
        try {
            dl.download(streamUrl, tmp,
                    new ParallelDownloader.ProgressListener() {
                        @Override
                        public void onProgress(long downloaded, long total) {
                            onSlotProgress(slot, downloaded, total);
                        }
                    }, state);
            // Sukses: state resume tidak dibutuhkan lagi.
            deleteQuietly(state);
        } finally {
            activeDownloaders.remove(dl);
        }
        if (cancelRequested) {
            throw new ParallelDownloader.CancelledException();
        }
        return tmp;
    }

    // Gabung video-only + audio jadi satu MP4 bersuara (kayak di Windows).
    // Murni salin sample (AVC + AAC), TIDAK ada transcoding.
    //
    // KUNCI KECEPATAN (v7): sample ditulis interleaved per BLOK 5 detik,
    // bukan per sample. MPEG4Writer mem-flush chunk setiap ganti track;
    // interleave per sample pada file 2 jam = ~580 ribu chunk kecil dan
    // gabung 8 menit lebih (laporan Madi 14 Des). Blok 5 detik = ~3 ribu
    // chunk, tetap cukup interleaved buat seek/streaming player, dan
    // gabungnya tinggal salin sekuensial. Buffer direct 8 MB dipakai
    // ulang, waktu sample di-cache (tidak getSampleTime berulang).
    private static final long MERGE_BLOCK_US = 5_000_000L;


    // ---------- multi-sumber (FB / X / web / HLS / file apa pun) ----------

    private void downloadGeneric(String url, int fmt,
                                 SourceResolver.Kind kind) throws Exception {
        int maxHeight = fmt == 0 ? 1080 : fmt == 1 ? 720 : fmt == 2 ? 360 : 0;
        DownloadState.setStatus("Lagi ngambil info "
                + SourceResolver.kindLabel(kind) + "...");
        SourceResolver.Result r = SourceResolver.resolve(url, maxHeight);
        if (r.title != null && !r.title.isEmpty()) {
            currentTitle = r.title;
            log("Judul: " + r.title);
        }
        if (r.note != null && !r.note.isEmpty()) {
            log("Sumber: " + r.note);
        }
        log("File: " + r.fileName
                + (r.sizeBytes > 0
                        ? " (" + formatSize(r.sizeBytes) + ")" : ""));
        if (fmt >= 3 && r.kind != SourceResolver.Kind.DIRECT_AUDIO) {
            log("Catatan: sumber ini cuma menyediakan satu file video, "
                    + "audio terpisah tidak tersedia; file diunduh apa adanya.");
        }
        File tmp = null;
        try {
            if (r.kind == SourceResolver.Kind.HLS
                    || r.kind == SourceResolver.Kind.DAILYMOTION) {
                tmp = File.createTempFile("tmp_hls", ".bin", tmpDir());
                resetProgressAccounting(100);
                final long[] hlsStart = {System.currentTimeMillis()};
                HlsDownloader.Result hr = HlsDownloader.download(
                        r.mediaUrl, maxHeight, tmp, tmpDir(),
                        new HlsDownloader.Progress() {
                            @Override
                            public void onProgress(long done, long est,
                                                   int segDone, int segTotal) {
                                onSlotProgress(0, done, est);
                            }

                            @Override
                            public boolean isCancelled() {
                                return cancelRequested;
                            }
                        });
                if (cancelRequested) {
                    throw new ParallelDownloader.CancelledException();
                }
                String name = r.fileName;
                if (!hr.fmp4 && name.endsWith(".mp4")) {
                    name = name.substring(0, name.length() - 4) + ".ts";
                }
                log("HLS: " + hr.segments + " segmen, "
                        + formatSize(hr.bytes)
                        + (hr.note != null && !hr.note.isEmpty()
                                ? " (" + hr.note + ")" : ""));
                saveToDownloads(tmp, name,
                        hr.fmp4 ? "video/mp4" : "video/mp2t");
            } else if (r.kind == SourceResolver.Kind.DIRECT_FILE
                    || r.kind == SourceResolver.Kind.DIRECT_VIDEO
                    || r.kind == SourceResolver.Kind.DIRECT_AUDIO) {
                // MMD 1.18: file langsung / Drive lewat downloader
                // multi-connection + resume per segmen. File .part
                // persisten: STOP / gagal / app mati tidak menghapus
                // progres, start link yang sama = lanjut.
                tmp = downloadResumable(url, r);
                saveToDownloads(tmp, r.fileName,
                        r.mime != null ? r.mime : "application/octet-stream");
                deleteQuietly(tmp);
                deleteQuietly(stateFileFor(url, r.fileName));
                tmp = null;
            } else {
                tmp = downloadOne(r.mediaUrl, "tmp_g", 24, 100, 0, r.headers);
                saveToDownloads(tmp, r.fileName,
                        r.mime != null ? r.mime : "application/octet-stream");
            }
            DownloadState.setProgress(100);
            DownloadState.setStatus("Selesai! File ada di folder tujuan.");
            log("SELESAI.");
        } catch (ParallelDownloader.CancelledException ce) {
            log("Progres segmen tersimpan. Jalankan link yang sama "
                    + "buat resume, tidak dari nol.");
            throw ce;
        } catch (Exception e) {
            if (r.kind == SourceResolver.Kind.DIRECT_FILE
                    || r.kind == SourceResolver.Kind.DIRECT_VIDEO
                    || r.kind == SourceResolver.Kind.DIRECT_AUDIO) {
                log("Progres segmen tersimpan. Jalankan link yang sama "
                        + "buat resume, tidak dari nol.");
            }
            throw e;
        } finally {
            // tmp hanya non-null buat jalur non-resumable; .part
            // resumable sengaja TIDAK dihapus di sini.
            deleteQuietly(tmp);
        }
    }

    // ---------- downloader resumable (1.18) ----------

    private File resumeDir() {
        File d = new File(getFilesDir(), "resume");
        if (!d.exists()) {
            d.mkdirs();
        }
        return d;
    }

    private String resumeKey(String url, String fileName) {
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest((url + "\n" + fileName)
                    .getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", h[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString((url + fileName).hashCode());
        }
    }

    private File partFileFor(String url, String fileName) {
        return new File(resumeDir(),
                resumeKey(url, fileName) + ".part");
    }

    private File stateFileFor(String url, String fileName) {
        return new File(resumeDir(),
                resumeKey(url, fileName) + ".state");
    }

    private File downloadResumable(String url, SourceResolver.Result r)
            throws Exception {
        File part = partFileFor(url, r.fileName);
        File state = stateFileFor(url, r.fileName);
        boolean isDrive = SourceResolver.driveFileId(url) != null;
        // Kecepatan penuh: 16 koneksi umum, 8 buat Drive (lebih
        // dari itu Drive mulai rate-limit / quota).
        int connections = isDrive ? 8 : 16;
        log("Downloader: " + connections + " koneksi paralel, "
                + "resume per segmen aktif.");
        resetProgressAccounting(100);
        final ResumableDownloader dl =
                new ResumableDownloader(connections);
        dl.setExtraHeaders(r.headers);
        dl.setLogListener(new ResumableDownloader.LogListener() {
            @Override
            public void onLog(String s) {
                log(s);
            }
        });
        activeResumable.add(dl);
        try {
            dl.download(r.mediaUrl, part, state,
                    new ResumableDownloader.ProgressListener() {
                        @Override
                        public void onProgress(long downloaded,
                                               long total) {
                            onSlotProgress(0, downloaded, total);
                        }
                    });
        } catch (ResumableDownloader.CancelledException ce) {
            throw new ParallelDownloader.CancelledException();
        } finally {
            activeResumable.remove(dl);
        }
        if (cancelRequested) {
            throw new ParallelDownloader.CancelledException();
        }
        return part;
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.2f GB",
                    bytes / 1073741824.0).replace('.', ',');
        }
        if (bytes >= 1024L * 1024) {
            return String.format(java.util.Locale.US, "%.1f MB",
                    bytes / 1048576.0).replace('.', ',');
        }
        if (bytes >= 1024) {
            return String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    // ---------- gabung cepat (muxer sendiri) ----------

    private Mp4Muxer.Progress mergeProgress(final long startMs) {
        return new Mp4Muxer.Progress() {
            private long lastMs = 0;
            private int lastPct = -1;

            @Override
            public void onProgress(long done, long total) {
                long now = System.currentTimeMillis();
                if (total <= 0 || now - lastMs < 300) {
                    return;
                }
                int pct = (int) Math.min(99, done * 100 / total);
                if (pct == lastPct) {
                    return;
                }
                lastMs = now;
                lastPct = pct;
                double mbps = done / 1048576.0
                        / Math.max(1, now - startMs) * 1000.0;
                String text = "Lagi gabung video + audio... " + pct
                        + "% \u2022 " + String.format(java.util.Locale.US,
                                "%.0f MB/s", mbps);
                DownloadState.setStatus(text);
                // Gabung 92-96%, tahap pindah ke Download 96-99%.
                DownloadState.setProgress(92 + pct * 4 / 100);
                updateNotification(text, 92 + pct * 4 / 100);
            }

            @Override
            public boolean isCancelled() {
                return cancelRequested;
            }
        };
    }

    // Folder file sementara: filesDir internal murni
    // (/data/data/<package>/files). cacheDir di sebagian HP tetap
    // lewat FUSE/adopted storage dan bikin salin gabung lambat
    // (3 MB/s di HP Madi, 14 Des), jadi semua tmp + hasil gabungan
    // ditaruh di sini.
    private File tmpDir() {
        File d = new File(getFilesDir(), "tmp");
        if (!d.exists()) {
            d.mkdirs();
        }
        return d;
    }

    // File tujuan gabungan: filesDir internal murni supaya salin
    // paralel benar-benar ke storage internal. Kalau ruang internal
    // tidak cukup, pakai folder eksternal app.
    private File chooseMergeFile(long neededBytes) {
        File internal = tmpDir();
        long free = internal.getUsableSpace();
        if (free > neededBytes + 64L * 1024 * 1024) {
            log("Jalur gabung: filesDir internal murni (bebas "
                    + formatSize(free) + ")...");
            return new File(internal, "tmp_merged.mp4");
        }
        File ext = getExternalFilesDir(null);
        if (ext != null) {
            log("Ruang internal kurang (" + formatSize(free)
                    + "), gabung ke folder eksternal app...");
            return new File(ext, "tmp_merged.mp4");
        }
        log("Ruang internal kurang (" + formatSize(free)
                + "), tetap gabung ke filesDir...");
        return new File(internal, "tmp_merged.mp4");
    }

    // Pindah hasil gabungan ke folder Download sekali jalan, dengan
    // progres % + MB/s. Android 9 ke bawah: rename kalau bisa.
    // Android 10+: entri MediaStore + salin stream buffer 4 MB
    // (tulis sekuensial potongan besar, bukan transferTo ke FD FUSE
    // yang jatuh ke potongan kecil).
    private void saveToMoviesProgress(File merged, String fileName,
                                      long total, long startMs)
            throws IOException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File dest = new File(dir, fileName);
            try (InputStream is = new FileInputStream(merged);
                 OutputStream os = new FileOutputStream(dest)) {
                copyStreamProgress(is, os, total, startMs);
            }
            MediaScannerConnection.scanFile(this,
                    new String[]{dest.getAbsolutePath()}, null, null);
        } else {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES);
            v.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IOException("MediaStore Movies insert gagal.");
            }
            try {
                try (OutputStream os =
                             getContentResolver().openOutputStream(uri);
                     InputStream is = new FileInputStream(merged)) {
                    if (os == null) {
                        throw new IOException("openOutputStream gagal.");
                    }
                    copyStreamProgress(is, os, total, startMs);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
            } catch (IOException | RuntimeException e) {
                try {
                    getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            }
        }
        double secs = (System.currentTimeMillis() - startMs) / 1000.0;
        log(String.format(java.util.Locale.US,
                "Disimpan ke folder Video: %s (pindah %.1f dtk, "
                        + "%.0f MB, %.0f MB/s).",
                fileName, secs, total / 1048576.0,
                total / 1048576.0 / Math.max(0.1, secs)));
    }

    private void moveMergedToDownloads(File merged, String fileName)
            throws IOException {
        long total = merged.length();
        long startMs = System.currentTimeMillis();
        log("Pindah hasil gabungan ke Download (" + formatSize(total)
                + ")...");
        DownloadState.setStatus("Lagi pindah ke Download... 0%");
        DownloadState.setProgress(96);
        updateNotification("Lagi pindah ke Download... 0%", 96);
        if (folderUri == null || folderUri.isEmpty()) {
            try {
                // Belum pilih folder: hasil gabungan ke Video.
                // Salin dengan progres lewat saveToMoviesProgress.
                saveToMoviesProgress(merged, fileName, total, startMs);
                return;
            } catch (Exception e) {
                log("Folder Video tidak bisa diakses ("
                        + e.getMessage()
                        + "), pindah ke folder Download bawaan.");
            }
        }
        if (saveToChosenFolder(merged, fileName, "video/mp4", true)) {
            double secsChosen =
                    (System.currentTimeMillis() - startMs) / 1000.0;
            log(String.format(java.util.Locale.US,
                    "Pindah selesai %.1f dtk (%.0f MB, %.0f MB/s).",
                    secsChosen, total / 1048576.0,
                    total / 1048576.0 / Math.max(0.1, secsChosen)));
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            v.put(MediaStore.Downloads.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS);
            v.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IOException("MediaStore insert gagal.");
            }
            try {
                try (OutputStream os =
                             getContentResolver().openOutputStream(uri);
                     InputStream is = new FileInputStream(merged)) {
                    if (os == null) {
                        throw new IOException("openOutputStream gagal.");
                    }
                    copyStreamProgress(is, os, total, startMs);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
            } catch (IOException | RuntimeException e) {
                try {
                    getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            }
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File dest = new File(dir, fileName);
            if (!merged.renameTo(dest)) {
                try (InputStream is = new FileInputStream(merged);
                     OutputStream os = new FileOutputStream(dest)) {
                    copyStreamProgress(is, os, total, startMs);
                }
            }
            MediaScannerConnection.scanFile(this,
                    new String[]{dest.getAbsolutePath()}, null, null);
        }
        double secs = (System.currentTimeMillis() - startMs) / 1000.0;
        log(String.format(java.util.Locale.US,
                "Pindah selesai %.1f dtk (%.0f MB, %.0f MB/s).",
                secs, total / 1048576.0,
                total / 1048576.0 / Math.max(0.1, secs)));
        log("Disimpan ke folder Download: " + fileName);
    }

    private void copyStreamProgress(InputStream in, OutputStream out,
                                    long total, long startMs)
            throws IOException {
        byte[] buf = new byte[4 * 1024 * 1024];
        long done = 0;
        long lastMs = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (cancelRequested) {
                throw new IOException("dibatalkan");
            }
            out.write(buf, 0, n);
            done += n;
            long now = System.currentTimeMillis();
            if (total > 0 && now - lastMs >= 300) {
                lastMs = now;
                int pct = (int) Math.min(99, done * 100 / total);
                double mbps = done / 1048576.0
                        / Math.max(1, now - startMs) * 1000.0;
                String text = "Lagi pindah ke Download... " + pct
                        + "% \u2022 " + String.format(java.util.Locale.US,
                                "%.0f MB/s", mbps);
                DownloadState.setStatus(text);
                DownloadState.setProgress(96 + pct * 3 / 100);
                updateNotification(text, 96 + pct * 3 / 100);
            }
        }
        out.flush();
    }

    private boolean fastMergeToFile(File videoFile, File audioFile,
                                    File outFile) {
        try {
            log("Jalur gabung: muxer sendiri (salin paralel 4 thread)"
                    + " ke filesDir...");
            long startMs = System.currentTimeMillis();
            Mp4Muxer.Result r = Mp4Muxer.mux(videoFile, audioFile,
                    outFile, mergeProgress(startMs));
            logMergeResult(r, startMs);
            if (!outFile.exists() || outFile.length() == 0) {
                return false;
            }
            return verifyMerged(outFile);
        } catch (Exception e) {
            log("Gabung cepat gagal (" + e.getClass().getSimpleName()
                    + ": " + e.getMessage() + "), fallback MediaMuxer...");
            return false;
        }
    }

    private void logMergeResult(Mp4Muxer.Result r, long startMs) {
        double secs = (System.currentTimeMillis() - startMs) / 1000.0;
        log(String.format(java.util.Locale.US,
                "Gabung selesai %.1f dtk (%.0f MB, %.0f MB/s).",
                secs, r.bytesCopied / 1048576.0,
                r.bytesCopied / 1048576.0 / Math.max(0.1, secs)));
        if (r.videoFragmented || r.audioFragmented) {
            log("Sumber fragmented MP4 (DASH): video="
                    + r.videoFragmented + ", audio=" + r.audioFragmented
                    + " — tabel sample dibangun dari fragmen moof/trun.");
        }
        log("Jalur salin gabung: muxer sendiri, " + r.copyThreads
                + " thread paralel, manual " + formatSize(r.manualBytes)
                + ", transferTo " + r.transferToCalls + " panggilan.");
    }

    private boolean mergeMp4(File videoFile, File audioFile, File outFile) {
        try {
            log("Jalur gabung: MediaMuxer (fallback, per-sample)...");
            MediaMuxer muxer = new MediaMuxer(outFile.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (!runMerge(videoFile, audioFile, muxer)) {
                return false;
            }
            if (!outFile.exists() || outFile.length() == 0) {
                return false;
            }
            return verifyMerged(outFile);
        } catch (Exception e) {
            log("ERROR merge: " + e.getMessage());
            return false;
        }
    }

    // Inti gabung: salin sample dua track ke muxer per blok waktu.
    // Mengembalikan false kalau batal/gagal; muxer selalu di-release.
    private boolean runMerge(File videoFile, File audioFile,
                             MediaMuxer muxer) {
        MediaExtractor vEx = new MediaExtractor();
        MediaExtractor aEx = new MediaExtractor();
        boolean muxerStarted = false;
        try {
            vEx.setDataSource(videoFile.getAbsolutePath());
            aEx.setDataSource(audioFile.getAbsolutePath());
            int vTrack = selectTrack(vEx, "video/");
            int aTrack = selectTrack(aEx, "audio/");
            if (vTrack < 0 || aTrack < 0) {
                log("ERROR merge: track video/audio tidak ketemu.");
                return false;
            }
            MediaFormat vFmt = vEx.getTrackFormat(vTrack);
            MediaFormat aFmt = aEx.getTrackFormat(aTrack);
            log("Gabung: " + vFmt.getString(MediaFormat.KEY_MIME)
                    + " + " + aFmt.getString(MediaFormat.KEY_MIME)
                    + " -> MP4 bersuara (blok 5 dtk)...");
            int vOut = muxer.addTrack(vFmt);
            int aOut = muxer.addTrack(aFmt);
            muxer.start();
            muxerStarted = true;
            vEx.selectTrack(vTrack);
            aEx.selectTrack(aTrack);

            long durationUs = 0;
            if (vFmt.containsKey(MediaFormat.KEY_DURATION)) {
                durationUs = Math.max(durationUs,
                        vFmt.getLong(MediaFormat.KEY_DURATION));
            }
            if (aFmt.containsKey(MediaFormat.KEY_DURATION)) {
                durationUs = Math.max(durationUs,
                        aFmt.getLong(MediaFormat.KEY_DURATION));
            }
            int bufSize = 8 * 1024 * 1024;
            if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                bufSize = Math.max(bufSize,
                        vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
            if (aFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                bufSize = Math.max(bufSize,
                        aFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
            ByteBuffer buf = ByteBuffer.allocateDirect(
                    Math.min(bufSize, 32 * 1024 * 1024));
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            info.offset = 0;

            long vTime = vEx.getSampleTime();
            long aTime = aEx.getSampleTime();
            long bytesWritten = 0;
            long mergeStartMs = System.currentTimeMillis();
            long lastProgressMs = 0;
            int lastPct = -1;
            while (vTime >= 0 || aTime >= 0) {
                if (cancelRequested) {
                    return false;
                }
                // Track yang waktunya paling tertinggal ditulis duluan,
                // sebanyak satu blok (5 detik) sekali jalan.
                boolean takeVideo = aTime < 0
                        || (vTime >= 0 && vTime <= aTime);
                MediaExtractor ex = takeVideo ? vEx : aEx;
                int outTrack = takeVideo ? vOut : aOut;
                long otherTime = takeVideo ? aTime : vTime;
                long blockEnd = otherTime < 0 ? Long.MAX_VALUE
                        : otherTime + MERGE_BLOCK_US;
                long t = takeVideo ? vTime : aTime;
                while (t >= 0 && t <= blockEnd) {
                    buf.clear();
                    info.size = ex.readSampleData(buf, 0);
                    if (info.size < 0) {
                        t = -1;
                        break;
                    }
                    info.presentationTimeUs = t;
                    info.flags = ex.getSampleFlags();
                    muxer.writeSampleData(outTrack, buf, info);
                    bytesWritten += info.size;
                    ex.advance();
                    t = ex.getSampleTime();
                }
                if (takeVideo) {
                    vTime = t;
                } else {
                    aTime = t;
                }
                // Progres gabung % dari timestamp terjauh / durasi.
                long nowMs = System.currentTimeMillis();
                if (durationUs > 0 && nowMs - lastProgressMs >= 500) {
                    lastProgressMs = nowMs;
                    long doneUs = Math.max(vTime, aTime);
                    int pct = (int) Math.min(99, doneUs * 100 / durationUs);
                    if (pct != lastPct) {
                        lastPct = pct;
                        double mbps = bytesWritten / 1048576.0
                                / Math.max(1, nowMs - mergeStartMs) * 1000.0;
                        String text = "Lagi gabung video + audio... "
                                + pct + "% \u2022 "
                                + String.format(java.util.Locale.US,
                                        "%.0f MB/s", mbps);
                        DownloadState.setStatus(text);
                        DownloadState.setProgress(92 + pct * 7 / 100);
                        updateNotification(text, 92 + pct * 7 / 100);
                    }
                }
            }
            muxer.stop();
            muxerStarted = false;
            double secs = (System.currentTimeMillis() - mergeStartMs)
                    / 1000.0;
            log(String.format(java.util.Locale.US,
                    "Gabung selesai %.1f dtk (%.0f MB, %.0f MB/s).",
                    secs, bytesWritten / 1048576.0,
                    bytesWritten / 1048576.0 / Math.max(0.1, secs)));
            return true;
        } catch (Exception e) {
            log("ERROR merge: " + e.getMessage());
            return false;
        } finally {
            try {
                muxer.release();
            } catch (Exception ignored) {
            }
            try {
                vEx.release();
            } catch (Exception ignored) {
            }
            try {
                aEx.release();
            } catch (Exception ignored) {
            }
        }
    }

    // Pastikan file hasil gabungan benar-benar punya track video + audio.
    private boolean verifyMerged(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            return verifyTracks(ex, f.length());
        } catch (Exception e) {
            log("ERROR verifikasi gabungan: " + e.getMessage());
            return false;
        } finally {
            try {
                ex.release();
            } catch (Exception ignored) {
            }
        }
    }

    private boolean verifyTracks(MediaExtractor ex, long sizeBytes) {
        boolean hasVideo = selectTrack(ex, "video/") >= 0;
        boolean hasAudio = selectTrack(ex, "audio/") >= 0;
        log("Verifikasi gabungan: video=" + hasVideo
                + ", audio=" + hasAudio
                + (sizeBytes >= 0
                        ? ", ukuran=" + (sizeBytes / (1024 * 1024)) + " MB"
                        : ""));
        return hasVideo && hasAudio;
    }

    private static int selectTrack(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    // v1.20: simpan ke folder pilihan Madi (SAF). Gagal apa pun
    // (izin hilang, folder terhapus) -> false, pemanggil fallback
    // ke folder Download bawaan. Download tidak boleh gagal
    // gara-gara folder pilihan.
    private boolean saveToChosenFolder(File tmp, String fileName,
                                       String mime, boolean progress) {
        return saveToChosenFolder(tmp, fileName, mime, progress, null);
    }

    private boolean saveToChosenFolder(File tmp, String fileName,
                                       String mime, boolean progress,
                                       String subFolder) {
        if (folderUri == null || folderUri.isEmpty()) {
            return false;
        }
        try {
            Uri tree = Uri.parse(folderUri);
            String docId = android.provider.DocumentsContract
                    .getTreeDocumentId(tree);
            Uri parent = android.provider.DocumentsContract
                    .buildDocumentUriUsingTree(tree, docId);
            if (subFolder != null) {
                parent = findOrCreateSubFolder(tree, docId, subFolder);
            }
            Uri dest = android.provider.DocumentsContract
                    .createDocument(getContentResolver(), parent,
                            mime, fileName);
            if (dest == null) {
                throw new IOException("createDocument gagal.");
            }
            try (OutputStream os =
                         getContentResolver().openOutputStream(dest);
                 InputStream is = new FileInputStream(tmp)) {
                if (os == null) {
                    throw new IOException("openOutputStream gagal.");
                }
                if (progress) {
                    copyStreamProgress(is, os, tmp.length(),
                            System.currentTimeMillis());
                } else {
                    copyStream(is, os);
                }
            }
            log("Disimpan ke folder pilihan"
                    + (subFolder != null ? "/" + subFolder : "")
                    + ": " + fileName);
            return true;
        } catch (Exception e) {
            log("Folder pilihan tidak bisa diakses (" + e.getMessage()
                    + "), simpan ke folder Download bawaan.");
            return false;
        }
    }

    // Cari subfolder di folder pilihan, buat kalau belum ada.
    private Uri findOrCreateSubFolder(Uri tree, String parentDocId,
                                      String name) throws IOException {
        Uri children = android.provider.DocumentsContract
                .buildChildDocumentsUriUsingTree(tree, parentDocId);
        try (android.database.Cursor c = getContentResolver().query(
                children,
                new String[]{
                        android.provider.DocumentsContract.Document
                                .COLUMN_DOCUMENT_ID,
                        android.provider.DocumentsContract.Document
                                .COLUMN_DISPLAY_NAME,
                        android.provider.DocumentsContract.Document
                                .COLUMN_MIME_TYPE},
                null, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    if (name.equalsIgnoreCase(c.getString(1))
                            && android.provider.DocumentsContract
                                    .Document.MIME_TYPE_DIR
                                    .equals(c.getString(2))) {
                        return android.provider.DocumentsContract
                                .buildDocumentUriUsingTree(
                                        tree, c.getString(0));
                    }
                }
            }
        }
        Uri parent = android.provider.DocumentsContract
                .buildDocumentUriUsingTree(tree, parentDocId);
        Uri created = android.provider.DocumentsContract
                .createDocument(getContentResolver(), parent,
                        android.provider.DocumentsContract.Document
                                .MIME_TYPE_DIR, name);
        if (created == null) {
            throw new IOException("buat subfolder " + name + " gagal.");
        }
        return created;
    }

    static boolean isAudioFile(String fileName, String mime) {
        if (mime != null && mime.startsWith("audio/")) {
            return true;
        }
        String n = fileName.toLowerCase(java.util.Locale.US);
        return n.endsWith(".mp3") || n.endsWith(".m4a")
                || n.endsWith(".aac") || n.endsWith(".ogg")
                || n.endsWith(".opus") || n.endsWith(".wav")
                || n.endsWith(".flac") || n.endsWith(".webm-audio");
    }

    static boolean isVideoFile(String fileName, String mime) {
        if (mime != null && mime.startsWith("video/")) {
            return true;
        }
        String n = fileName.toLowerCase(java.util.Locale.US);
        return n.endsWith(".mp4") || n.endsWith(".mkv")
                || n.endsWith(".webm") || n.endsWith(".mov")
                || n.endsWith(".ts") || n.endsWith(".avi")
                || n.endsWith(".3gp") || n.endsWith(".srt");
    }

    // v1.20: audio otomatis ke folder Music publik.
    private void saveToMusic(File tmp, String fileName, String mime)
            throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Audio.Media.DISPLAY_NAME, fileName);
            v.put(MediaStore.Audio.Media.MIME_TYPE, mime);
            v.put(MediaStore.Audio.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC);
            Uri uri = getContentResolver().insert(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IOException("MediaStore Music insert gagal.");
            }
            try (OutputStream os =
                         getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(tmp)) {
                if (os == null) {
                    throw new IOException("openOutputStream gagal.");
                }
                copyStream(is, os);
            }
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MUSIC);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File dest = new File(dir, fileName);
            try (InputStream is = new FileInputStream(tmp);
                 OutputStream os = new FileOutputStream(dest)) {
                copyStream(is, os);
            }
            MediaScannerConnection.scanFile(this,
                    new String[]{dest.getAbsolutePath()}, null, null);
        }
        log("Disimpan ke folder Music: " + fileName);
    }

    // v1.20: video + subtitle otomatis ke folder Video/Movies
    // publik (kalau aa belum pilih folder khusus).
    private void saveToMovies(File tmp, String fileName, String mime)
            throws IOException {
        boolean isSub = fileName.toLowerCase(java.util.Locale.US)
                .endsWith(".srt");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !isSub) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
            v.put(MediaStore.Video.Media.MIME_TYPE, mime);
            v.put(MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES);
            Uri uri = getContentResolver().insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IOException("MediaStore Movies insert gagal.");
            }
            try (OutputStream os =
                         getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(tmp)) {
                if (os == null) {
                    throw new IOException("openOutputStream gagal.");
                }
                copyStream(is, os);
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // .srt bukan media video: tulis ke Movies lewat
            // koleksi Downloads dengan RELATIVE_PATH Movies.
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            v.put(MediaStore.Downloads.MIME_TYPE, mime);
            v.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES);
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IOException("MediaStore Movies insert gagal.");
            }
            try (OutputStream os =
                         getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(tmp)) {
                if (os == null) {
                    throw new IOException("openOutputStream gagal.");
                }
                copyStream(is, os);
            }
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File dest = new File(dir, fileName);
            try (InputStream is = new FileInputStream(tmp);
                 OutputStream os = new FileOutputStream(dest)) {
                copyStream(is, os);
            }
            MediaScannerConnection.scanFile(this,
                    new String[]{dest.getAbsolutePath()}, null, null);
        }
        log("Disimpan ke folder Video: " + fileName);
    }

    private void saveToDownloads(File tmp, String fileName, String mime)
            throws IOException {
        if (isAudioFile(fileName, mime)) {
            // Audio (MP3/M4A/MP4-audio) otomatis ke Music:
            // subfolder Music kalau ada folder pilihan, kalau
            // tidak / gagal, folder Music publik.
            if (saveToChosenFolder(tmp, fileName, mime, false,
                    "Music")) {
                return;
            }
            try {
                saveToMusic(tmp, fileName, mime);
                return;
            } catch (Exception e) {
                log("Folder Music tidak bisa diakses ("
                        + e.getMessage()
                        + "), simpan ke folder Download bawaan.");
            }
        } else if (isVideoFile(fileName, mime)) {
            // Video + subtitle .srt: folder pilihan aa menang;
            // belum pilih -> otomatis folder Video/Movies.
            if (saveToChosenFolder(tmp, fileName, mime, false)) {
                return;
            }
            try {
                saveToMovies(tmp, fileName, mime);
                return;
            } catch (Exception e) {
                log("Folder Video tidak bisa diakses ("
                        + e.getMessage()
                        + "), simpan ke folder Download bawaan.");
            }
        }
        // ZIP/RAR/APK/PDF/gambar/lain-lain: folder Download saja,
        // tidak ikut folder pilihan video, tidak ke Music.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            v.put(MediaStore.Downloads.MIME_TYPE, mime);
            v.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS);
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IOException("MediaStore insert gagal.");
            }
            try (OutputStream os = getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(tmp)) {
                copyStream(is, os);
            }
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File dest = new File(dir, fileName);
            try (InputStream is = new FileInputStream(tmp);
                 OutputStream os = new FileOutputStream(dest)) {
                copyStream(is, os);
            }
            MediaScannerConnection.scanFile(this,
                    new String[]{dest.getAbsolutePath()}, null, null);
        }
        log("Disimpan ke folder Download: " + fileName);
    }

    private static void copyStream(InputStream in, OutputStream out)
            throws IOException {
        byte[] buf = new byte[1024 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            f.delete();
        }
    }

    // v1.21: satu jalur sanitasi dengan SourceResolver supaya nama
    // video dan .srt selalu sama persis dan hanzi tidak terhapus.
    private static String safeName(String title) {
        return SourceResolver.safeBase(title, "video");
    }

    private static final Pattern[] VIDEO_ID_PATTERNS = new Pattern[]{
            Pattern.compile("[?&]v=([A-Za-z0-9_-]{11})"),
            Pattern.compile("youtu\\.be/([A-Za-z0-9_-]{11})"),
            Pattern.compile("/shorts/([A-Za-z0-9_-]{11})"),
            Pattern.compile("/live/([A-Za-z0-9_-]{11})"),
            Pattern.compile("/embed/([A-Za-z0-9_-]{11})")
    };

    private static String extractVideoId(String url) {
        for (Pattern p : VIDEO_ID_PATTERNS) {
            Matcher m = p.matcher(url);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    private void log(String s) {
        DownloadState.appendLog(s);
    }

    // Status utama maksimal ~2 baris: ambil baris pertama, potong
    // kalau kepanjangan. Versi lengkapnya selalu masuk log.
    private static String shortStatus(String msg) {
        String s = msg.trim();
        int nl = s.indexOf('\n');
        if (nl >= 0) {
            s = s.substring(0, nl).trim();
        }
        if (s.length() > 180) {
            s = s.substring(0, 177).trim() + "... (detail di log)";
        }
        return s;
    }

    // ---- Foreground service: notifikasi + wakelock ----

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(
                    Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "ytdl:download");
                wakeLock.setReferenceCounted(false);
                // Maksimal 6 jam, cukup buat video terpanjang sekalipun.
                wakeLock.acquire(6L * 60 * 60 * 1000);
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
        wakeLock = null;
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Download MMD",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Progres MayaMadi Downloader (MMD)");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String text, int pct,
                                           boolean ongoing) {
        ensureChannel();
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, open, piFlags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        String title = currentTitle == null || currentTitle.isEmpty()
                ? "MayaMadi Downloader (MMD)" : currentTitle;
        b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentIntent(contentPi)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true);
        if (ongoing) {
            b.setProgress(100, pct, pct <= 0);
            Intent stop = new Intent(this, DownloadService.class);
            stop.setAction(ACTION_STOP);
            PendingIntent stopPi = PendingIntent.getService(
                    this, 1, stop, piFlags);
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel,
                    "STOP", stopPi);
        } else {
            b.setAutoCancel(true);
            b.setSmallIcon(android.R.drawable.stat_sys_download_done);
        }
        return b.build();
    }

    private void startForegroundWithNotification(String text, int pct) {
        Notification n = buildNotification(text, pct, true);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification(String text, int pct) {
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(text, pct, true));
            }
        } catch (Exception ignored) {
        }
    }

    private void finishNotification(boolean success, boolean cancelled) {
        try {
            if (cancelled) {
                stopForeground(true);
                return;
            }
            String text = success
                    ? "Selesai! File ada di folder tujuan."
                    : DownloadState.status;
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(
                        text, success ? 100 : 0, false));
            }
            // Lepas status foreground tapi biarkan notifikasi hasil tetap
            // tampil sampai di-tap/digeser pengguna.
            stopForeground(false);
        } catch (Exception ignored) {
        }
    }
}
