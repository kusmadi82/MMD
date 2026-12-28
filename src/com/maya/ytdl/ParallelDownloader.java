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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

// Downloader sendiri pengganti DownloadManager: HTTP Range paralel.
// 24 koneksi, chunk Range 512 KB, keep-alive (v1.8, kecepatan penuh).
//
// v1.22 (stabilitas, laporan Madi 28 Des 2026: download 1,18 GB
// berhenti di 0% / 5,0 MB): penyebab macet di versi lama:
// - Read timeout 60 detik dan TIDAK ada watchdog: koneksi yang
//   ditahan server / netes sangat lambat menahan worker selamanya
//   (timeout baca reset tiap ada byte masuk), progres kelihatan
//   berhenti tapi tidak pernah error.
// - Satu chunk gagal 4x -> worker error -> cancel() SEMUA worker
//   -> fallback single-connection menghapus file dan mulai dari
//   nol. Satu potongan sial menggagalkan 1 GB download.
// Perbaikan v1.22:
// - Watchdog per koneksi: tidak ada byte >20 detik, atau netes
//   <~4 KB/s selama >60 detik, koneksi ITU saja diputus dan
//   potongannya diulang lewat koneksi baru dari byte terakhir.
// - Retry per potongan sampai 12 kegagalan BERUNTUN (progres
//   me-reset hitungan), backoff naik maks 30 detik; 403/429
//   backoff lebih panjang dan batas lebih kecil.
// - Worker gagal tidak lagi membatalkan worker lain. Potongan
//   yang belum selesai diulang dalam pass berikutnya dengan
//   koneksi dikurangi (24 -> 8 -> 2), bukan dihapus dari nol.
// - Bitmap potongan selesai disimpan ke state file (kalau
//   diberikan): STOP/gagal/app mati, DOWNLOAD lagi link+format
//   yang sama = lanjut dari potongan yang sudah turun.
// - Probe ukuran di-retry; Content-Range divalidasi; tulis tidak
//   pernah lewat ujung potongan.
// Murni Java (tanpa API Android) supaya bisa diuji di JVM.
public class ParallelDownloader {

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

    public static final int DEFAULT_CONNECTIONS = 24;
    private static final long CHUNK_SIZE = 512L * 1024;
    private static final long MIN_PARALLEL_SIZE = 512L * 1024;
    private static final int BUFFER_SIZE = 128 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final long PROGRESS_STEP = 512L * 1024;

    // Batas stabilitas (bisa dikecilkan buat tes JVM).
    int connectTimeoutMs = 15000;
    int readTimeoutMs = 20000;
    long stallTimeoutMs = 20000;
    long slowWindowMs = 60000;
    long slowMinBytes = 256L * 1024;
    int maxConsecutiveFailures = 12;
    int maxRateLimitFailures = 8;

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    private static final String UA_APP =
            "Dalvik/2.1.0 (Linux; U; Android 14) MayaMadiDownloader/1.22";

    private static String uaFor(String urlStr) {
        String h = SourceResolver.hostOf(urlStr);
        if (h.endsWith("sourceforge.net")) {
            return UA_APP;
        }
        return UA;
    }

    private final int connections;
    private java.util.Map<String, String> extraHeaders;
    private LogListener logListener;
    private volatile boolean cancelled = false;
    private final List<HttpURLConnection> active =
            Collections.synchronizedList(new ArrayList<HttpURLConnection>());
    private final AtomicLong downloaded = new AtomicLong(0);
    private final AtomicLong lastReported = new AtomicLong(0);
    private volatile long total = -1;
    private volatile boolean rangeSupported = false;

    // Keadaan tiap koneksi aktif buat watchdog.
    private static final class ConnState {
        final long startMs = System.currentTimeMillis();
        volatile long lastByteMs = startMs;
        final AtomicLong bytes = new AtomicLong(0);
        volatile boolean watchdogAborted = false;
    }

    private final ConcurrentHashMap<HttpURLConnection, ConnState> connStates =
            new ConcurrentHashMap<>();
    private volatile boolean watchdogStop = true;
    private final AtomicInteger retryLogCount = new AtomicInteger(0);
    private volatile long lastWatchdogLogMs = 0;

    public ParallelDownloader() {
        this(DEFAULT_CONNECTIONS);
    }

    public ParallelDownloader(int connections) {
        this.connections = Math.max(1, Math.min(32, connections));
    }

    public void setExtraHeaders(java.util.Map<String, String> headers) {
        this.extraHeaders = headers;
    }

    public void setLogListener(LogListener l) {
        this.logListener = l;
    }

    private void log(String s) {
        if (logListener != null) {
            logListener.onLog(s);
        }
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

    public void download(String urlStr, File outFile, ProgressListener listener)
            throws IOException {
        download(urlStr, outFile, listener, null);
    }

    // stateFile (boleh null): bitmap potongan selesai buat resume
    // antar-run. outFile adalah file .part persisten kalau stateFile
    // diberikan; pemanggil menghapus stateFile sesudah sukses.
    public void download(String urlStr, File outFile,
                         ProgressListener listener, File stateFile)
            throws IOException {
        downloaded.set(0);
        lastReported.set(0);
        total = -1;
        rangeSupported = false;
        startWatchdog();
        try {
            probe(urlStr);
            if (cancelled) {
                throw new CancelledException();
            }
            if (rangeSupported && total >= MIN_PARALLEL_SIZE) {
                downloadChunked(urlStr, outFile, total, listener, stateFile);
                return;
            }
            downloadSingle(urlStr, outFile, listener);
        } finally {
            watchdogStop = true;
        }
    }

    // Probe 1 byte pertama, di-retry: dulu probe gagal sekali =
    // download langsung gagal sebelum mulai.
    private void probe(String urlStr) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            if (cancelled) {
                throw new CancelledException();
            }
            HttpURLConnection c = null;
            try {
                c = open(urlStr, "bytes=0-0");
                int code = c.getResponseCode();
                if (code == HttpURLConnection.HTTP_PARTIAL) {
                    long t = parseTotal(c.getHeaderField("Content-Range"));
                    if (t > 0) {
                        total = t;
                        rangeSupported = true;
                        return;
                    }
                    throw new IOException("Content-Range tidak terbaca.");
                }
                if (code == HttpURLConnection.HTTP_OK) {
                    rangeSupported = false;
                    long len = c.getContentLengthLong();
                    total = len > 0 ? len : -1;
                    return;
                }
                if (code == 403 || code == 429) {
                    throw new RateLimitException(code);
                }
                if (code >= 400 && code < 500) {
                    throw new IOException("HTTP " + code + " dari server.");
                }
                last = new IOException("HTTP " + code + " saat probe.");
            } catch (CancelledException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancelled) {
                    throw new CancelledException();
                }
                // 4xx permanen jangan di-retry sia-sia.
                if (e.getMessage() != null
                        && e.getMessage().startsWith("HTTP 4")
                        && !(e instanceof RateLimitException)) {
                    throw e;
                }
                last = e;
            } finally {
                if (c != null) {
                    c.disconnect();
                    unregister(c);
                }
            }
            if (attempt < 5) {
                logRetry("Probe gagal (" + last.getMessage()
                        + "), coba lagi...");
                sleepCancellable(backoffMs(attempt,
                        last instanceof RateLimitException));
            }
        }
        throw last != null ? last : new IOException("Probe gagal.");
    }

    // ---------- watchdog ----------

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
                    for (java.util.Map.Entry<HttpURLConnection, ConnState> e
                            : connStates.entrySet()) {
                        ConnState s = e.getValue();
                        long idle = now - s.lastByteMs;
                        long age = now - s.startMs;
                        boolean stalled = idle > stallTimeoutMs;
                        boolean drip = age > slowWindowMs
                                && s.bytes.get() < slowMinBytes
                                && idle > 5000;
                        if (stalled || drip) {
                            s.watchdogAborted = true;
                            long nowMs = System.currentTimeMillis();
                            if (nowMs - lastWatchdogLogMs > 10000) {
                                lastWatchdogLogMs = nowMs;
                                log("Koneksi macet ("
                                        + (stalled
                                                ? "tidak ada data "
                                                        + (idle / 1000)
                                                        + " detik"
                                                : "netes terlalu lambat")
                                        + "), potongan diulang lewat "
                                        + "koneksi baru, progres aman.");
                            }
                            try {
                                e.getKey().disconnect();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private ConnState register(HttpURLConnection c) {
        ConnState s = new ConnState();
        connStates.put(c, s);
        active.add(c);
        return s;
    }

    private void unregister(HttpURLConnection c) {
        connStates.remove(c);
        active.remove(c);
    }

    private void touch(HttpURLConnection c, int n) {
        ConnState s = connStates.get(c);
        if (s != null) {
            s.lastByteMs = System.currentTimeMillis();
            s.bytes.addAndGet(n);
        }
    }

    // ---------- chunked paralel + resume ----------

    private void downloadChunked(final String urlStr, final File outFile,
                                 final long size,
                                 final ProgressListener listener,
                                 final File stateFile)
            throws IOException {
        final int chunkCount = (int) ((size + CHUNK_SIZE - 1) / CHUNK_SIZE);
        final BitSet done = loadState(stateFile, size, chunkCount);
        boolean resume = done.cardinality() > 0
                && outFile.exists() && outFile.length() == size;
        if (!resume) {
            done.clear();
            try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw")) {
                raf.setLength(size);
            }
        }
        long already = 0;
        for (int i = done.nextSetBit(0); i >= 0; i = done.nextSetBit(i + 1)) {
            already += chunkLength(size, i);
        }
        downloaded.set(already);
        lastReported.set(already);
        if (already > 0) {
            log("Resume: " + done.cardinality() + "/" + chunkCount
                    + " potongan sudah turun, lanjut dari situ, "
                    + "tidak dari nol.");
            reportProgress(listener, true);
        }
        saveState(stateFile, size, done);
        if (done.cardinality() >= chunkCount) {
            reportProgress(listener, true);
            return;
        }
        // Byte parsial per potongan dalam run ini (biar pass ulang
        // lanjut dari byte terakhir, bukan hitung dobel).
        final long[] partial = new long[chunkCount];
        IOException lastError = null;
        // Pass 1 kecepatan penuh; pass berikutnya koneksi dikurangi
        // (server yang membatasi koneksi biasanya lolos di sini).
        int[] passWorkers = {connections, 8, 2};
        for (int pass = 0; pass < passWorkers.length; pass++) {
            if (cancelled) {
                throw new CancelledException();
            }
            if (done.cardinality() >= chunkCount) {
                break;
            }
            if (pass > 0) {
                log("Potongan tersisa diulang (pass " + (pass + 1)
                        + ", " + passWorkers[pass] + " koneksi), "
                        + "progres yang sudah turun aman.");
                sleepCancellable(3000L * pass);
            }
            lastError = runWorkers(urlStr, outFile, size, chunkCount,
                    done, partial, stateFile, listener,
                    Math.min(passWorkers[pass], connections));
            if (cancelled) {
                throw new CancelledException();
            }
        }
        if (done.cardinality() < chunkCount) {
            String msg = lastError != null ? lastError.getMessage()
                    : "potongan belum lengkap";
            throw new IOException("Download belum selesai (" + msg + "). "
                    + "Progres tersimpan, tekan DOWNLOAD lagi buat "
                    + "lanjut dari potongan yang sudah turun.");
        }
        if (downloaded.get() != size) {
            throw new IOException("Ukuran file tidak lengkap: "
                    + downloaded.get() + " dari " + size);
        }
        reportProgress(listener, true);
    }

    private IOException runWorkers(final String urlStr, final File outFile,
                                   final long size, final int chunkCount,
                                   final BitSet done, final long[] partial,
                                   final File stateFile,
                                   final ProgressListener listener,
                                   int workerCount) {
        int workers = Math.max(1, Math.min(workerCount, chunkCount));
        final AtomicLong nextChunk = new AtomicLong(0);
        final IOException[] error = new IOException[1];
        final java.util.concurrent.atomic.AtomicBoolean failed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    RandomAccessFile raf = null;
                    try {
                        raf = new RandomAccessFile(outFile, "rw");
                        byte[] buf = new byte[BUFFER_SIZE];
                        while (!cancelled && !failed.get()) {
                            long idxL = nextChunk.getAndIncrement();
                            if (idxL >= chunkCount) {
                                break;
                            }
                            int idx = (int) idxL;
                            synchronized (done) {
                                if (done.get(idx)) {
                                    continue;
                                }
                            }
                            long start = idx * CHUNK_SIZE;
                            long end = Math.min(size - 1,
                                    start + CHUNK_SIZE - 1);
                            downloadChunk(urlStr, raf, buf, start, end,
                                    partial, idx, listener);
                            synchronized (done) {
                                done.set(idx);
                                saveState(stateFile, size, done);
                            }
                        }
                    } catch (IOException e) {
                        synchronized (error) {
                            if (error[0] == null) {
                                error[0] = e;
                            }
                        }
                        // v1.22: JANGAN cancel() semua worker.
                        // Worker lain menyelesaikan potongannya;
                        // sisa potongan diulang pass berikutnya.
                        failed.set(true);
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
        return error[0];
    }

    private static long chunkLength(long size, int idx) {
        long start = idx * CHUNK_SIZE;
        return Math.min(CHUNK_SIZE, size - start);
    }

    // Satu potongan [start..end]; putus/macet -> lanjut dari byte
    // terakhir potongan ini lewat koneksi baru. Hanya menyerah
    // sesudah kegagalan beruntun melewati batas (progres me-reset).
    private void downloadChunk(String urlStr, RandomAccessFile raf,
                               byte[] buf, long start, long end,
                               long[] partial, int idx,
                               ProgressListener listener) throws IOException {
        long want = end - start + 1;
        long written = partial[idx];
        int consecutiveFailures = 0;
        int rateLimitFailures = 0;
        IOException last = null;
        while (written < want) {
            if (cancelled) {
                partial[idx] = written;
                throw new CancelledException();
            }
            HttpURLConnection c = null;
            long writtenBeforeAttempt = written;
            try {
                c = open(urlStr, "bytes=" + (start + written) + "-" + end);
                int code = c.getResponseCode();
                if (code == 403 || code == 429) {
                    throw new RateLimitException(code);
                }
                if (code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException(
                            "Server tidak dukung Range (HTTP " + code + ")");
                }
                long rangeStart = parseRangeStart(
                        c.getHeaderField("Content-Range"));
                if (rangeStart >= 0 && rangeStart != start + written) {
                    throw new IOException("Content-Range server mulai di "
                            + rangeStart + ", diminta " + (start + written));
                }
                InputStream in = c.getInputStream();
                try {
                    raf.seek(start + written);
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelled) {
                            partial[idx] = written;
                            throw new CancelledException();
                        }
                        long remain = want - written;
                        int toWrite = (int) Math.min(n, remain);
                        raf.write(buf, 0, toWrite);
                        written += toWrite;
                        partial[idx] = written;
                        downloaded.addAndGet(toWrite);
                        touch(c, toWrite);
                        reportProgress(listener, false);
                        if (written >= want) {
                            break;
                        }
                    }
                } finally {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
                if (written < want) {
                    throw new IOException("Koneksi putus di tengah potongan ("
                            + written + "/" + want + ")");
                }
            } catch (CancelledException ce) {
                partial[idx] = written;
                throw ce;
            } catch (IOException e) {
                partial[idx] = written;
                if (cancelled) {
                    throw new CancelledException();
                }
                last = e;
                boolean rate = e instanceof RateLimitException;
                if (written > writtenBeforeAttempt) {
                    // Ada progres: hitungan kegagalan beruntun reset.
                    consecutiveFailures = 0;
                    rateLimitFailures = 0;
                }
                consecutiveFailures++;
                if (rate) {
                    rateLimitFailures++;
                }
                if (consecutiveFailures > maxConsecutiveFailures
                        || rateLimitFailures > maxRateLimitFailures) {
                    throw last;
                }
                long backoff = backoffMs(consecutiveFailures, rate);
                logRetry("Potongan gagal (" + e.getMessage()
                        + "), coba lagi " + (backoff / 1000)
                        + " detik lagi dari byte terakhir.");
                sleepCancellable(backoff);
            } finally {
                if (c != null) {
                    // Sukses: jangan disconnect (keep-alive).
                    // Gagal/macet/batal: putus biar tidak nyangkut.
                    if (written < want || cancelled) {
                        c.disconnect();
                    }
                    unregister(c);
                }
            }
        }
        partial[idx] = written;
    }

    private static final class RateLimitException extends IOException {
        RateLimitException(int code) {
            super("Rate-limit dari server (HTTP " + code + ")");
        }
    }

    private long backoffMs(int failures, boolean rateLimit) {
        long base = rateLimit ? 5000L : 1000L;
        long ms = base << Math.min(Math.max(0, failures - 1), 5);
        return Math.min(30000L, ms);
    }

    private void logRetry(String s) {
        int n = retryLogCount.incrementAndGet();
        if (n == 1 || n % 5 == 0) {
            log(s);
        }
    }

    private void sleepCancellable(long ms) throws CancelledException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (cancelled) {
                throw new CancelledException();
            }
            try {
                Thread.sleep(Math.min(250L,
                        end - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (cancelled) {
                    throw new CancelledException();
                }
            }
        }
    }

    // ---------- single stream (server tanpa Range) ----------

    private void downloadSingle(String urlStr, File outFile,
                                ProgressListener listener) throws IOException {
        IOException last = null;
        int consecutiveFailures = 0;
        while (true) {
            if (cancelled) {
                throw new CancelledException();
            }
            long existing = outFile.exists() ? outFile.length() : 0;
            if (total > 0 && existing >= total) {
                downloaded.set(total);
                reportProgress(listener, true);
                return;
            }
            HttpURLConnection c = null;
            long downloadedBefore = downloaded.get();
            try {
                c = open(urlStr, existing > 0 ? "bytes=" + existing + "-" : null);
                int code = c.getResponseCode();
                if (code == 403 || code == 429) {
                    throw new RateLimitException(code);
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
                    long len = c.getContentLengthLong();
                    if (len > 0) {
                        total = len;
                    }
                } else {
                    downloaded.set(existing);
                    lastReported.set(existing);
                }
                InputStream in = c.getInputStream();
                FileOutputStream out = new FileOutputStream(outFile, append);
                try {
                    byte[] buf = new byte[BUFFER_SIZE];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelled) {
                            throw new CancelledException();
                        }
                        out.write(buf, 0, n);
                        downloaded.addAndGet(n);
                        touch(c, n);
                        reportProgress(listener, false);
                    }
                } finally {
                    out.close();
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
                if (total <= 0 || outFile.length() >= total) {
                    if (cancelled) {
                        throw new CancelledException();
                    }
                    reportProgress(listener, true);
                    return;
                }
                throw new IOException("Koneksi putus di tengah ("
                        + outFile.length() + "/" + total + ")");
            } catch (CancelledException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancelled) {
                    throw new CancelledException();
                }
                last = e;
                boolean rate = e instanceof RateLimitException;
                if (downloaded.get() > downloadedBefore) {
                    consecutiveFailures = 0;
                }
                consecutiveFailures++;
                if (consecutiveFailures > maxConsecutiveFailures) {
                    throw last;
                }
                long backoff = backoffMs(consecutiveFailures, rate);
                logRetry("Koneksi putus (" + e.getMessage()
                        + "), coba lagi " + (backoff / 1000)
                        + " detik lagi, lanjut dari byte terakhir.");
                sleepCancellable(backoff);
            } finally {
                if (c != null) {
                    c.disconnect();
                    unregister(c);
                }
            }
        }
    }

    // ---------- state bitmap resume ----------

    private BitSet loadState(File stateFile, long size, int chunkCount) {
        BitSet done = new BitSet(chunkCount);
        if (stateFile == null || !stateFile.exists()) {
            return done;
        }
        try (FileInputStream in = new FileInputStream(stateFile)) {
            Properties p = new Properties();
            p.load(in);
            long s = Long.parseLong(p.getProperty("size", "-1"));
            long cs = Long.parseLong(p.getProperty("chunk", "-1"));
            if (s != size || cs != CHUNK_SIZE) {
                return done;
            }
            BitSet loaded = BitSet.valueOf(fromHex(p.getProperty("done", "")));
            if (loaded.length() <= chunkCount) {
                done.or(loaded);
            }
        } catch (Exception ignored) {
            done.clear();
        }
        return done;
    }

    private void saveState(File stateFile, long size, BitSet done) {
        if (stateFile == null) {
            return;
        }
        try {
            Properties p = new Properties();
            p.setProperty("size", Long.toString(size));
            p.setProperty("chunk", Long.toString(CHUNK_SIZE));
            p.setProperty("done", toHex(done.toByteArray()));
            File tmp = new File(stateFile.getParentFile(),
                    stateFile.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                p.store(out, "MMD resume state");
                out.getFD().sync();
            }
            if (!tmp.renameTo(stateFile)) {
                try (FileOutputStream out = new FileOutputStream(stateFile)) {
                    p.store(out, "MMD resume state");
                    out.getFD().sync();
                }
                tmp.delete();
            }
        } catch (IOException ignored) {
            // Gagal simpan state bukan alasan membatalkan download.
        }
    }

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
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    // ---------- HTTP ----------

    // Seam buat tes JVM (transport fake); di Android selalu asli.
    HttpURLConnection openConnection(URL url) throws IOException {
        return (HttpURLConnection) url.openConnection();
    }

    private HttpURLConnection open(String urlStr, String range)
            throws IOException {
        String cur = urlStr;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection c = openConnection(new URL(cur));
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(connectTimeoutMs);
            c.setReadTimeout(readTimeoutMs);
            c.setRequestProperty("User-Agent", uaFor(cur));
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
            register(c);
            int code;
            try {
                code = c.getResponseCode();
            } catch (IOException e) {
                c.disconnect();
                unregister(c);
                throw e;
            }
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                unregister(c);
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect tanpa Location (HTTP "
                            + code + ")");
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

    static long parseTotal(String contentRange) {
        if (contentRange == null) {
            return -1;
        }
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0) {
            return -1;
        }
        try {
            return Long.parseLong(contentRange.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static long parseRangeStart(String contentRange) {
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
