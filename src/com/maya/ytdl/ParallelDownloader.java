package com.maya.ytdl;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

// Downloader sendiri pengganti DownloadManager: HTTP Range paralel.
// v8 (MMD 1.8) - download dikebut lagi (internet Madi 50-90 Mbps tapi
// download mentok 11 Mbps di v7):
// - 24 koneksi paralel (v7: 12), chunk Range 512 KB (v7: 2 MB).
//   Request makin pendek + makin banyak = throttle per-koneksi
//   googlevideo makin tembus. 403/429 tetap backoff, tidak ngegas.
// - Koneksi HTTP dipakai ulang (keep-alive): chunk selesai tidak
//   disconnect, jadi tidak bayar handshake TLS tiap chunk. Ini
//   penghemat terbesar setelah jumlah koneksi.
// - Buffer 128 KB per worker (24 worker = 3 MB) biar CPU/baterai
//   tetap ringan.
// File dipecah jadi chunk kecil; tiap worker mengambil chunk
//   berikutnya begitu selesai (work-stealing). Request pendek-pendek
//   begini menembus throttle googlevideo yang memperlambat satu
//   request range panjang (cara yang sama dipakai yt-dlp).
// - Buffer 256 KB (v5: 64 KB), tiap worker pegang RandomAccessFile
//   sendiri jadi tidak ada sinkronisasi antar-thread saat menulis.
// - Jalur single-connection pun memakai chunk Range berurutan.
// - 403/429 (rate-limit) dihadapi dengan backoff lebih panjang.
// - STOP: cancel() memutuskan semua koneksi; thread berhenti, file
//   sementara dihapus pemanggil.
// Murni Java (tanpa API Android) supaya bisa diuji di JVM.
public class ParallelDownloader {

    public interface ProgressListener {
        void onProgress(long downloaded, long total);
    }

    public static final class CancelledException extends IOException {
        public CancelledException() {
            super("Download dibatalkan.");
        }
    }

    // Batas wajar: cukup banyak buat menembus throttle per-koneksi,
    // tidak berlebihan sampai memancing rate-limit YouTube.
    public static final int DEFAULT_CONNECTIONS = 24;
    private static final long CHUNK_SIZE = 512L * 1024;
    private static final long MIN_PARALLEL_SIZE = 512L * 1024;
    private static final int BUFFER_SIZE = 128 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 30000;
    private static final int READ_TIMEOUT_MS = 60000;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_ATTEMPTS = 4;
    // Progress dilaporkan paling sering tiap 512 KB biar listener
    // (UI/notifikasi) tidak jadi bottleneck.
    private static final long PROGRESS_STEP = 512L * 1024;

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    // Host di belakang Cloudflare (SourceForge dkk) membalas 403
    // challenge buat UA Chrome palsu; pakai UA app buat host itu.
    private static final String UA_APP =
            "Dalvik/2.1.0 (Linux; U; Android 14) MayaMadiDownloader/1.16";

    private static String uaFor(String urlStr) {
        String h = SourceResolver.hostOf(urlStr);
        if (h.endsWith("sourceforge.net")) {
            return UA_APP;
        }
        return UA;
    }

    private final int connections;
    private volatile boolean cancelled = false;
    private final List<HttpURLConnection> active =
            Collections.synchronizedList(new ArrayList<HttpURLConnection>());
    private final AtomicLong downloaded = new AtomicLong(0);
    private final AtomicLong lastReported = new AtomicLong(0);
    private volatile long total = -1;

    public ParallelDownloader() {
        this(DEFAULT_CONNECTIONS);
    }

    public ParallelDownloader(int connections) {
        this.connections = Math.max(1, Math.min(32, connections));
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
        downloaded.set(0);
        lastReported.set(0);
        total = -1;
        // Probe: minta 1 byte pertama, cek 206 + total dari Content-Range.
        HttpURLConnection probe = open(urlStr, "bytes=0-0");
        try {
            int code = probe.getResponseCode();
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                total = parseTotal(probe.getHeaderField("Content-Range"));
            }
        } finally {
            probe.disconnect();
            active.remove(probe);
        }
        if (cancelled) {
            throw new CancelledException();
        }
        if (total >= MIN_PARALLEL_SIZE) {
            try {
                downloadChunked(urlStr, outFile, total, listener);
                return;
            } catch (IOException e) {
                if (cancelled || e instanceof CancelledException) {
                    throw e;
                }
                // Range gagal di tengah jalan: ulangi single-connection
                // (tetap chunked berurutan kalau total diketahui).
                if (outFile.exists()) {
                    outFile.delete();
                }
                downloaded.set(0);
                lastReported.set(0);
            }
        }
        downloadSingle(urlStr, outFile, listener);
    }

    // Download paralel per chunk: worker mengambil chunk berikutnya dari
    // kursor bersama sampai file habis. Chunk yang koneksinya putus
    // dilanjutkan dari byte terakhir di dalam chunk itu (resume Range),
    // bukan dari awal file.
    private void downloadChunked(final String urlStr, final File outFile,
                                 final long size,
                                 final ProgressListener listener)
            throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw")) {
            raf.setLength(size);
        }
        final long chunkCount = (size + CHUNK_SIZE - 1) / CHUNK_SIZE;
        int workers = (int) Math.min(connections, chunkCount);
        final AtomicLong nextChunk = new AtomicLong(0);
        final IOException[] error = new IOException[1];
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    RandomAccessFile raf = null;
                    try {
                        raf = new RandomAccessFile(outFile, "rw");
                        byte[] buf = new byte[BUFFER_SIZE];
                        while (!cancelled) {
                            long idx = nextChunk.getAndIncrement();
                            if (idx >= chunkCount) {
                                break;
                            }
                            long start = idx * CHUNK_SIZE;
                            long end = Math.min(size - 1,
                                    start + CHUNK_SIZE - 1);
                            downloadChunk(urlStr, raf, buf, start, end,
                                    listener);
                        }
                    } catch (IOException e) {
                        synchronized (error) {
                            if (error[0] == null) {
                                error[0] = e;
                            }
                        }
                        cancel();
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
        if (cancelled) {
            throw new CancelledException();
        }
        if (error[0] != null) {
            throw error[0];
        }
        if (downloaded.get() != size) {
            throw new IOException("Ukuran file tidak lengkap: "
                    + downloaded.get() + " dari " + size);
        }
        reportProgress(listener, true);
    }

    // Satu chunk [start..end] dengan resume di dalam chunk.
    private void downloadChunk(String urlStr, RandomAccessFile raf,
                               byte[] buf, long start, long end,
                               ProgressListener listener) throws IOException {
        long written = 0;
        long want = end - start + 1;
        IOException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS && written < want;
             attempt++) {
            if (cancelled) {
                throw new CancelledException();
            }
            HttpURLConnection c = open(urlStr,
                    "bytes=" + (start + written) + "-" + end);
            try {
                int code = c.getResponseCode();
                if (code == 403 || code == 429) {
                    // Rate-limit: tunggu lebih lama, jangan makin ngegas.
                    throw new RateLimitException(code);
                }
                if (code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException(
                            "Server tidak dukung Range (HTTP " + code + ")");
                }
                InputStream in = c.getInputStream();
                try {
                    raf.seek(start + written);
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelled) {
                            throw new CancelledException();
                        }
                        raf.write(buf, 0, n);
                        written += n;
                        downloaded.addAndGet(n);
                        reportProgress(listener, false);
                    }
                } finally {
                    in.close();
                }
                if (written < want) {
                    throw new IOException("Koneksi putus di tengah chunk ("
                            + written + "/" + want + ")");
                }
            } catch (CancelledException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancelled) {
                    throw new CancelledException();
                }
                last = e;
                sleepQuiet(e instanceof RateLimitException
                        ? 3000L * attempt : 1000L * attempt);
            } finally {
                // Sukses: JANGAN disconnect, koneksi dipakai ulang
                // worker berikutnya (keep-alive, hemat handshake TLS).
                // Gagal/batal: disconnect biar tidak nyangkut.
                if (written < want || cancelled) {
                    c.disconnect();
                }
                active.remove(c);
            }
        }
        if (written < want) {
            throw last != null ? last
                    : new IOException("Chunk download tidak lengkap.");
        }
    }

    private static final class RateLimitException extends IOException {
        RateLimitException(int code) {
            super("Rate-limit dari server (HTTP " + code + ")");
        }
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

    // Satu koneksi. Kalau total diketahui, tetap minta per chunk 512 KB
    // berurutan (request pendek = tidak kena throttle request panjang).
    // Kalau total tidak diketahui, stream biasa dengan resume Range.
    private void downloadSingle(String urlStr, File outFile,
                                ProgressListener listener) throws IOException {
        if (total > 0) {
            try {
                downloadChunkedSingle(urlStr, outFile, total, listener);
                return;
            } catch (IOException e) {
                if (cancelled || e instanceof CancelledException) {
                    throw e;
                }
                if (outFile.exists()) {
                    outFile.delete();
                }
                downloaded.set(0);
                lastReported.set(0);
            }
        }
        IOException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (cancelled) {
                throw new CancelledException();
            }
            long existing = outFile.exists() ? outFile.length() : 0;
            if (total > 0 && existing >= total) {
                return;
            }
            HttpURLConnection c = open(urlStr,
                    existing > 0 ? "bytes=" + existing + "-" : null);
            try {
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
                        reportProgress(listener, false);
                    }
                } finally {
                    out.close();
                    in.close();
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
                sleepQuiet(e instanceof RateLimitException
                        ? 3000L * attempt : 1000L * attempt);
            } finally {
                c.disconnect();
                active.remove(c);
            }
        }
        throw last != null ? last : new IOException("Download gagal.");
    }

    // Chunked tapi satu thread: request 512 KB bergantian sampai habis.
    private void downloadChunkedSingle(String urlStr, File outFile, long size,
                                       ProgressListener listener)
            throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw")) {
            raf.setLength(size);
            byte[] buf = new byte[BUFFER_SIZE];
            for (long start = 0; start < size; start += CHUNK_SIZE) {
                if (cancelled) {
                    throw new CancelledException();
                }
                long end = Math.min(size - 1, start + CHUNK_SIZE - 1);
                downloadChunk(urlStr, raf, buf, start, end, listener);
            }
        }
        if (downloaded.get() != size) {
            throw new IOException("Ukuran file tidak lengkap: "
                    + downloaded.get() + " dari " + size);
        }
        reportProgress(listener, true);
    }

    // Buka koneksi dengan follow redirect manual supaya header Range
    // tetap terkirim ke host akhir (googlevideo sering 302 dulu).
    private HttpURLConnection open(String urlStr, String range) throws IOException {
        String cur = urlStr;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection c =
                    (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setRequestProperty("User-Agent", uaFor(cur));
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Language",
                    "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7");
            if (range != null) {
                c.setRequestProperty("Range", range);
            }
            active.add(c);
            int code = c.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                active.remove(c);
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect tanpa Location (HTTP " + code + ")");
                }
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            return c;
        }
        throw new IOException("Terlalu banyak redirect.");
    }

    private static long parseTotal(String contentRange) {
        // Format: "bytes 0-0/788525884"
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
}
