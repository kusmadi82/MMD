package com.maya.ytdl;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

// MMD 1.19 (1.18 + fix Drive uuid/quota): downloader file besar pengganti downloader bawaan Chrome.
// - Multi-connection: file dipecah segmen, N worker narik paralel
//   (Range request) biar kecepatan penuh, tidak kena throttle
//   per-koneksi.
// - Resume per segmen: bitmap segmen selesai disimpan ke file state
//   di samping file .part. Koneksi putus, app ditutup, HP restart,
//   atau STOP diklik -> jalan lagi dari segmen yang belum selesai,
//   BUKAN dari nol. Di dalam segmen pun lanjut dari byte terakhir.
// - Retry otomatis dengan backoff kalau koneksi putus di jalan.
// Murni Java (tanpa API Android) supaya bisa diuji di JVM.
public class ResumableDownloader {

    public interface ProgressListener {
        void onProgress(long downloaded, long total);
    }

    public interface LogListener {
        void onLog(String s);
    }

    public static final class CancelledException extends IOException {
        public CancelledException() {
            super("Download dibatalkan.");
        }
    }

    // Drive quota exceeded: berhenti jujur, jangan retry loop.
    // Progres segmen tersimpan; start lagi nanti = resume.
    public static final class QuotaException extends IOException {
        public QuotaException() {
            super(SourceResolver.DRIVE_QUOTA_MSG);
        }
    }

    private static final int BUFFER_SIZE = 256 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final int MAX_REDIRECTS = 8;
    // Per segmen: coba terus sampai segini kali gagal beruntun
    // (backoff naik sampai 30 detik) sebelum menyerah. State tetap
    // tersimpan, jadi start berikutnya lanjut lagi.
    private static final int MAX_SEGMENT_ATTEMPTS = 40;
    private static final long PROGRESS_STEP = 512L * 1024;

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36 "
            + "MayaMadiDownloader/1.22";
    private static final String UA_APP =
            "Dalvik/2.1.0 (Linux; U; Android 14) MayaMadiDownloader/1.22";

    private final int connections;
    private java.util.Map<String, String> extraHeaders;
    private LogListener logListener;
    private volatile boolean cancelled = false;
    private final List<HttpURLConnection> active =
            Collections.synchronizedList(new ArrayList<HttpURLConnection>());
    private final AtomicLong downloaded = new AtomicLong(0);
    private final AtomicLong lastReported = new AtomicLong(0);
    private volatile long total = -1;
    // URL aktif; buat Drive bisa diganti di tengah jalan kalau
    // uuid halaman peringatan kedaluwarsa (server balas HTML lagi).
    private volatile String currentUrl;
    // v1.22 watchdog: koneksi tanpa byte >20 detik diputus sendiri,
    // segmen diulang dari byte terakhir (bukan macet selamanya).
    private final java.util.concurrent.ConcurrentHashMap<HttpURLConnection, Long>
            lastByteMs = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean watchdogStop = true;
    private volatile boolean rangeSupported = false;

    public ResumableDownloader(int connections) {
        this.connections = Math.max(1, Math.min(32, connections));
    }

    public void setExtraHeaders(java.util.Map<String, String> headers) {
        this.extraHeaders = headers;
    }

    public void setLogListener(LogListener l) {
        this.logListener = l;
    }

    public void cancel() {
        cancelled = true;
        synchronized (active) {
            for (HttpURLConnection c : active) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public long getTotal() {
        return total;
    }

    private void log(String s) {
        if (logListener != null) {
            logListener.onLog(s);
        }
    }

    // Ukuran segmen: target ~256-1024 segmen, dibatasi 1-16 MB.
    // 11,28 GB -> segmen 16 MB, ~705 segmen, bitmap kecil.
    static long segmentSizeFor(long size) {
        long seg = size / 512;
        if (seg < 1024L * 1024) {
            seg = 1024L * 1024;
        }
        if (seg > 16L * 1024 * 1024) {
            seg = 16L * 1024 * 1024;
        }
        return seg;
    }

    // partFile: file .part tujuan (persisten). stateFile: bitmap.
    // Selesai -> partFile berisi file utuh; pemanggil yang memindah
    // ke folder Download dan menghapus stateFile.
    public void download(String urlStr, File partFile, File stateFile,
                         ProgressListener listener) throws IOException {
        downloaded.set(0);
        lastReported.set(0);
        currentUrl = urlStr;
        startWatchdog();
        try {
        total = probeTotal(urlStr);
        if (cancelled) {
            throw new CancelledException();
        }
        if (total <= 0 || !rangeSupported) {
            // Server tidak kasih ukuran / tidak dukung Range:
            // stream sekuensial, resume append kalau bisa.
            // (Jangan paksa segmen ke server tanpa Range: itu yang
            // bikin loop "Server tidak dukung Range (HTTP 200)".)
            try {
                downloadStream(urlStr, partFile, listener);
            } finally {
                watchdogStop = true;
            }
            return;
        }
        downloadSegmented(urlStr, partFile, stateFile, total, listener);
        } finally {
            watchdogStop = true;
        }
    }

    private void startWatchdog() {
        watchdogStop = false;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!watchdogStop && !cancelled) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    long now = System.currentTimeMillis();
                    for (java.util.Map.Entry<HttpURLConnection, Long> e
                            : lastByteMs.entrySet()) {
                        if (now - e.getValue() > 20000) {
                            log("Koneksi macet (tidak ada data 20 detik), "
                                    + "segmen diulang lewat koneksi baru, "
                                    + "progres aman.");
                            try {
                                e.getKey().disconnect();
                            } catch (Exception ignored) {
                            }
                            lastByteMs.remove(e.getKey());
                        }
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void touch(HttpURLConnection c) {
        if (c != null) {
            lastByteMs.put(c, System.currentTimeMillis());
        }
    }

    private long probeTotal(String urlStr) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            if (cancelled) {
                throw new CancelledException();
            }
            HttpURLConnection c = null;
            try {
                c = open(currentUrl, "bytes=0-0");
                int code = c.getResponseCode();
                if (code == HttpURLConnection.HTTP_PARTIAL) {
                    long t = parseTotal(c.getHeaderField("Content-Range"));
                    if (t > 0) {
                        rangeSupported = true;
                        return t;
                    }
                }
                if (code == HttpURLConnection.HTTP_OK) {
                    if (SourceResolver.isHtml(c)) {
                        // Halaman HTML, bukan file: Drive peringatan
                        // virus-scan / quota. Parse, jangan jadikan
                        // ukuran file (bug 1.18: "download" 2 KB).
                        String body = SourceResolver
                                .readBodyLimited(c, 65536);
                        if (SourceResolver.isDriveQuotaPage(body)) {
                            throw new QuotaException();
                        }
                        String form = SourceResolver
                                .parseDriveWarningForm(body);
                        if (form != null) {
                            currentUrl = form;
                            log("Halaman peringatan Drive dilewati, "
                                    + "ambil link download aslinya.");
                            continue;
                        }
                        throw new IOException(
                                "Server membalas halaman HTML, "
                                + "bukan file-nya.");
                    }
                    rangeSupported = false;
                    long len = c.getContentLengthLong();
                    return len > 0 ? len : -1;
                }
                if (code >= 400 && code != 403 && code != 429) {
                    throw new IOException("HTTP " + code + " dari server.");
                }
                last = new IOException("HTTP " + code + " saat probe.");
            } catch (CancelledException | QuotaException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancelled) {
                    throw new CancelledException();
                }
                last = e;
            } finally {
                if (c != null) {
                    c.disconnect();
                    active.remove(c);
                }
            }
            sleepQuiet(1000L * attempt);
        }
        throw last != null ? last : new IOException("Probe gagal.");
    }

    private void downloadSegmented(final String urlStr, final File partFile,
                                   final File stateFile, final long size,
                                   final ProgressListener listener)
            throws IOException {
        final long segSize = segmentSizeFor(size);
        final int segCount = (int) ((size + segSize - 1) / segSize);
        final BitSet done = loadState(stateFile, size, segSize, segCount);
        boolean resume = done.cardinality() > 0
                && partFile.exists() && partFile.length() == size;
        if (!resume) {
            done.clear();
            try (RandomAccessFile raf =
                         new RandomAccessFile(partFile, "rw")) {
                raf.setLength(size);
            }
        }
        long already = 0;
        for (int i = done.nextSetBit(0); i >= 0; i = done.nextSetBit(i + 1)) {
            already += segmentLength(size, segSize, i);
        }
        downloaded.set(already);
        lastReported.set(already);
        if (already > 0) {
            log("Resume: " + done.cardinality() + "/" + segCount
                    + " segmen sudah ada (" + already + " byte), lanjut "
                    + "dari situ, tidak dari nol.");
            reportProgress(listener, true);
        }
        saveState(stateFile, size, segSize, done);
        if (done.cardinality() >= segCount) {
            reportProgress(listener, true);
            return;
        }

        final AtomicLong nextSeg = new AtomicLong(0);
        final IOException[] error = new IOException[1];
        int workers = (int) Math.min(connections, segCount);
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    RandomAccessFile raf = null;
                    try {
                        raf = new RandomAccessFile(partFile, "rw");
                        byte[] buf = new byte[BUFFER_SIZE];
                        while (!cancelled) {
                            long idxL = nextSeg.getAndIncrement();
                            if (idxL >= segCount) {
                                break;
                            }
                            int idx = (int) idxL;
                            synchronized (done) {
                                if (done.get(idx)) {
                                    continue;
                                }
                            }
                            long start = idx * segSize;
                            long end = Math.min(size - 1,
                                    start + segSize - 1);
                            downloadSegment(urlStr, raf, buf, start, end,
                                    listener);
                            synchronized (done) {
                                done.set(idx);
                                saveState(stateFile, size, segSize, done);
                            }
                        }
                    } catch (IOException e) {
                        synchronized (error) {
                            if (error[0] == null) {
                                error[0] = e;
                            }
                        }
                        if (!(e instanceof CancelledException)) {
                            cancel();
                        }
                    } finally {
                        if (raf != null) {
                            try {
                                raf.close();
                            } catch (IOException ignored) {
                            }
                        }
                    }
                }
            });
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancel();
            }
        }
        if (cancelled && done.cardinality() < segCount) {
            // State sudah tersimpan per segmen; start berikutnya resume.
            throw new CancelledException();
        }
        if (error[0] != null) {
            throw error[0];
        }
        if (done.cardinality() < segCount
                || downloaded.get() != size) {
            throw new IOException("Download belum lengkap: "
                    + downloaded.get() + " dari " + size + " byte. "
                    + "Jalankan lagi link yang sama buat resume.");
        }
        reportProgress(listener, true);
    }

    private static long segmentLength(long size, long segSize, int idx) {
        long start = idx * segSize;
        return Math.min(segSize, size - start);
    }

    // Satu segmen [start..end]; putus di tengah -> Range lanjut dari
    // byte terakhir segmen ini, backoff naik, sampai MAX percobaan.
    private void downloadSegment(String urlStr, RandomAccessFile raf,
                                 byte[] buf, long start, long end,
                                 ProgressListener listener)
            throws IOException {
        long written = 0;
        long want = end - start + 1;
        IOException last = null;
        for (int attempt = 1; attempt <= MAX_SEGMENT_ATTEMPTS
                && written < want; attempt++) {
            if (cancelled) {
                throw new CancelledException();
            }
            HttpURLConnection c = null;
            String usedUrl = currentUrl;
            try {
                c = open(usedUrl,
                        "bytes=" + (start + written) + "-" + end);
                int code = c.getResponseCode();
                if (code == 403 || code == 429) {
                    throw new IOException("Rate-limit server (HTTP "
                            + code + ")");
                }
                if (code == HttpURLConnection.HTTP_OK
                        && SourceResolver.isHtml(c)) {
                    // Link Drive kedaluwarsa / quota di tengah jalan.
                    String body = SourceResolver
                            .readBodyLimited(c, 65536);
                    if (SourceResolver.isDriveQuotaPage(body)) {
                        throw new QuotaException();
                    }
                    String form = SourceResolver
                            .parseDriveWarningForm(body);
                    if (form != null) {
                        refreshUrlIfStale(usedUrl, form);
                        throw new IOException(
                                "Link Drive kedaluwarsa, ambil "
                                + "link baru, lanjut segmen ini.");
                    }
                    throw new IOException(
                            "Server membalas halaman HTML, "
                            + "bukan file-nya.");
                }
                if (code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException("Server tidak dukung Range "
                            + "(HTTP " + code + ")");
                }
                // Pastikan server benar-benar mulai dari byte yang
                // diminta; kalau tidak, data bisa rusak diam-diam.
                long rangeStart = parseRangeStart(
                        c.getHeaderField("Content-Range"));
                if (rangeStart >= 0 && rangeStart != start + written) {
                    throw new IOException("Content-Range server mulai "
                            + "di " + rangeStart + ", diminta "
                            + (start + written));
                }
                InputStream in = c.getInputStream();
                try {
                    raf.seek(start + written);
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelled) {
                            throw new CancelledException();
                        }
                        // Jangan tulis lewat ujung segmen.
                        long remain = want - written;
                        int toWrite = (int) Math.min(n, remain);
                        raf.write(buf, 0, toWrite);
                        touch(c);
                        written += toWrite;
                        downloaded.addAndGet(toWrite);
                        reportProgress(listener, false);
                        if (written >= want) {
                            break;
                        }
                    }
                } finally {
                    in.close();
                }
                if (written < want) {
                    throw new IOException("Koneksi putus di tengah "
                            + "segmen (" + written + "/" + want + ")");
                }
            } catch (CancelledException | QuotaException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancelled) {
                    throw new CancelledException();
                }
                last = e;
                long backoff = Math.min(30000L, 1000L << Math.min(attempt, 5));
                if (attempt == 1 || attempt % 5 == 0) {
                    log("Koneksi putus (" + e.getMessage()
                            + "), coba lagi " + (backoff / 1000)
                            + " detik lagi, lanjut dari byte terakhir.");
                }
                sleepQuiet(backoff);
            } finally {
                if (c != null) {
                    c.disconnect();
                    active.remove(c);
                }
            }
        }
        if (written < want) {
            throw last != null ? last
                    : new IOException("Segmen download tidak lengkap.");
        }
    }

    // Fallback server tanpa Range/ukuran: stream biasa, append
    // resume kalau server membalas 206.
    private void downloadStream(String urlStr, File partFile,
                                ProgressListener listener)
            throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= MAX_SEGMENT_ATTEMPTS; attempt++) {
            if (cancelled) {
                throw new CancelledException();
            }
            long existing = partFile.exists() ? partFile.length() : 0;
            HttpURLConnection c = null;
            String usedUrl = currentUrl;
            try {
                c = open(usedUrl,
                        existing > 0 ? "bytes=" + existing + "-" : null);
                int code = c.getResponseCode();
                if (code == HttpURLConnection.HTTP_OK
                        && SourceResolver.isHtml(c)) {
                    String body = SourceResolver
                            .readBodyLimited(c, 65536);
                    if (SourceResolver.isDriveQuotaPage(body)) {
                        throw new QuotaException();
                    }
                    String form = SourceResolver
                            .parseDriveWarningForm(body);
                    if (form != null) {
                        refreshUrlIfStale(usedUrl, form);
                        continue;
                    }
                    throw new IOException(
                            "Server membalas halaman HTML, "
                            + "bukan file-nya.");
                }
                if (code != HttpURLConnection.HTTP_OK
                        && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException("HTTP " + code);
                }
                boolean append = existing > 0
                        && code == HttpURLConnection.HTTP_PARTIAL;
                if (!append) {
                    existing = 0;
                    downloaded.set(0);
                    lastReported.set(0);
                } else {
                    downloaded.set(existing);
                    log("Resume stream dari " + existing + " byte.");
                }
                long len = c.getContentLengthLong();
                if (len > 0) {
                    total = existing + len;
                }
                InputStream in = c.getInputStream();
                FileOutputStream out =
                        new FileOutputStream(partFile, append);
                try {
                    byte[] buf = new byte[BUFFER_SIZE];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelled) {
                            throw new CancelledException();
                        }
                        out.write(buf, 0, n);
                        touch(c);
                        downloaded.addAndGet(n);
                        reportProgress(listener, false);
                    }
                } finally {
                    out.close();
                    in.close();
                }
                if (total <= 0 || partFile.length() >= total) {
                    reportProgress(listener, true);
                    return;
                }
                throw new IOException("Koneksi putus di tengah ("
                        + partFile.length() + "/" + total + ")");
            } catch (CancelledException | QuotaException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancelled) {
                    throw new CancelledException();
                }
                last = e;
                sleepQuiet(Math.min(30000L,
                        1000L << Math.min(attempt, 5)));
            } finally {
                if (c != null) {
                    c.disconnect();
                    active.remove(c);
                }
            }
        }
        throw last != null ? last : new IOException("Download gagal.");
    }

    // Ganti URL aktif hanya kalau belum diganti worker lain
    // (8 worker Drive bisa kena halaman peringatan bersamaan).
    private synchronized void refreshUrlIfStale(String usedUrl,
                                                  String formUrl) {
        if (usedUrl != null && usedUrl.equals(currentUrl)) {
            currentUrl = formUrl;
            log("Link Drive diperbarui (uuid baru), "
                    + "download lanjut, progres aman.");
        }
    }

    String currentUrlForTest() {
        return currentUrl;
    }

    // ---------- state bitmap ----------

    private BitSet loadState(File stateFile, long size, long segSize,
                             int segCount) {
        BitSet done = new BitSet(segCount);
        if (stateFile == null || !stateFile.exists()) {
            return done;
        }
        try (FileInputStream in = new FileInputStream(stateFile)) {
            Properties p = new Properties();
            p.load(in);
            long s = Long.parseLong(p.getProperty("size", "-1"));
            long ss = Long.parseLong(p.getProperty("segment", "-1"));
            if (s != size || ss != segSize) {
                return done;
            }
            byte[] bytes = fromHex(p.getProperty("done", ""));
            BitSet loaded = BitSet.valueOf(bytes);
            if (loaded.length() <= segCount) {
                done.or(loaded);
            }
        } catch (Exception ignored) {
            // State rusak -> mulai bersih, jangan percaya bitmap.
            done.clear();
        }
        return done;
    }

    private void saveState(File stateFile, long size, long segSize,
                           BitSet done) {
        if (stateFile == null) {
            return;
        }
        try {
            Properties p = new Properties();
            p.setProperty("size", Long.toString(size));
            p.setProperty("segment", Long.toString(segSize));
            p.setProperty("done", toHex(done.toByteArray()));
            File tmp = new File(stateFile.getParentFile(),
                    stateFile.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                p.store(out, "MMD resume state");
                out.getFD().sync();
            }
            if (!tmp.renameTo(stateFile)) {
                try (FileOutputStream out =
                             new FileOutputStream(stateFile)) {
                    p.store(out, "MMD resume state");
                    out.getFD().sync();
                }
                tmp.delete();
            }
        } catch (IOException ignored) {
            // Gagal simpan state bukan alasan membatalkan download;
            // segmen berikutnya akan coba simpan lagi.
        }
    }

    // Hex, bukan java.util.Base64 (baru ada di API 26; minSdk 24).
    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static byte[] fromHex(String hex) {
        if (hex == null || hex.length() % 2 != 0) {
            return new byte[0];
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(
                    hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    // ---------- HTTP ----------

    // Seam buat tes JVM (transport fake); di Android selalu
    // HttpURLConnection asli.
    HttpURLConnection openConnection(URL url) throws IOException {
        return (HttpURLConnection) url.openConnection();
    }

    private HttpURLConnection open(String urlStr, String range)
            throws IOException {
        String cur = urlStr;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection c = openConnection(new URL(cur));
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            String host = SourceResolver.hostOf(cur);
            c.setRequestProperty("User-Agent",
                    host.endsWith("sourceforge.net") ? UA_APP : UA);
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Language",
                    "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7");
            if (extraHeaders != null) {
                for (java.util.Map.Entry<String, String> e
                        : extraHeaders.entrySet()) {
                    c.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (range != null) {
                c.setRequestProperty("Range", range);
            }
            active.add(c);
            touch(c);
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                active.remove(c);
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect tanpa Location");
                }
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            return c;
        }
        throw new IOException("Terlalu banyak redirect.");
    }

    private void reportProgress(ProgressListener listener, boolean force) {
        if (listener == null) {
            return;
        }
        long now = downloaded.get();
        long prev = lastReported.get();
        if (force || now - prev >= PROGRESS_STEP) {
            if (lastReported.compareAndSet(prev, now) || force) {
                listener.onProgress(now, total);
            }
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    static long parseTotal(String contentRange) {
        if (contentRange == null) {
            return -1;
        }
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0) {
            return -1;
        }
        try {
            return Long.parseLong(
                    contentRange.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static long parseRangeStart(String contentRange) {
        // "bytes 123-456/789"
        if (contentRange == null) {
            return -1;
        }
        try {
            String s = contentRange.trim();
            if (s.startsWith("bytes ")) {
                s = s.substring(6);
            }
            int dash = s.indexOf('-');
            if (dash < 0) {
                return -1;
            }
            return Long.parseLong(s.substring(0, dash).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
