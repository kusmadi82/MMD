package com.maya.ytdl;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

// Pengunduh HLS (.m3u8) publik tanpa DRM (MMD 1.8): pilih varian
// sesuai kualitas, unduh segmen paralel (8 koneksi), dekripsi
// AES-128 standar kalau ada, gabung berurutan (TS jadi .ts, fMP4
// init+segmen jadi .mp4). Stream DRM (Widevine/FairPlay/SAMPLE-AES)
// dilaporkan jujur tidak bisa. Murni Java, bisa diuji di JVM.
public final class HlsDownloader {

    public interface Progress {
        // bytesTotalEstimate: perkiraan dari rata-rata segmen selesai.
        void onProgress(long bytesDone, long bytesTotalEstimate,
                        int segmentsDone, int segmentsTotal);

        boolean isCancelled();
    }

    public static final class Result {
        public boolean fmp4;
        public int segments;
        public long bytes;
        public String note;
    }

    private static final int SEGMENT_THREADS = 8;
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";

    private HlsDownloader() {
    }

    private static final class Segment {
        String url;
        long rangeStart = -1;
        long rangeLength = -1;
        long sequence;
        String keyUrl;
        byte[] iv;
    }

    public static Result download(String playlistUrl, int maxHeight,
                                  File outFile, File tmpDir,
                                  Progress progress) throws IOException {
        String text = SourceResolver.fetchText(playlistUrl, UA, 4 * 1024 * 1024);
        if (!text.contains("#EXTM3U")) {
            throw new IOException("Link .m3u8 ini bukan playlist HLS valid.");
        }
        String note = "";
        String audioPlaylistUrl = null;
        // Master playlist: pilih varian.
        if (text.contains("#EXT-X-STREAM-INF")) {
            String[] variant = pickVariant(text, playlistUrl, maxHeight);
            if (variant == null) {
                throw new IOException("Tidak ada varian stream di playlist.");
            }
            note = "varian dipilih dari master playlist";
            // Audio rendition terpisah (mis. sebagian Dailymotion):
            // varian video tanpa codec audio + grup AUDIO ber-URI.
            if (variant[1] != null
                    && (variant[2] == null
                            || !variant[2].contains("mp4a"))) {
                audioPlaylistUrl = audioRenditionUrl(
                        text, playlistUrl, variant[1]);
            }
            playlistUrl = variant[0];
            text = SourceResolver.fetchText(playlistUrl, UA, 4 * 1024 * 1024);
        }
        List<Segment> segments = new ArrayList<>();
        String initUrl = null;
        long mediaSequence = 0;
        String curKeyUrl = null;
        byte[] curIv = null;
        boolean live = !text.contains("#EXT-X-ENDLIST");
        long nextRangeStart = -1;
        long pendingRangeLength = -1;
        long pendingRangeStart = -1;
        for (String rawLine : text.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = parseLong(line.substring(22), 0);
            } else if (line.startsWith("#EXT-X-MAP:")) {
                String uri = attr(line, "URI");
                if (uri != null) {
                    initUrl = SourceResolver.resolveRelative(playlistUrl, uri);
                }
            } else if (line.startsWith("#EXT-X-KEY:")) {
                String method = attr(line, "METHOD");
                String keyFormat = attr(line, "KEYFORMAT");
                if (method != null && !method.equalsIgnoreCase("NONE")) {
                    if (!method.equalsIgnoreCase("AES-128")
                            || (keyFormat != null
                                    && !keyFormat.equalsIgnoreCase("identity"))) {
                        throw new IOException(
                                "Stream ini terenkripsi DRM (" + method
                                + (keyFormat != null ? "/" + keyFormat : "")
                                + "), tidak bisa diunduh.");
                    }
                    String uri = attr(line, "URI");
                    curKeyUrl = uri == null ? null
                            : SourceResolver.resolveRelative(playlistUrl, uri);
                    String ivHex = attr(line, "IV");
                    curIv = ivHex == null ? null : parseIv(ivHex);
                } else {
                    curKeyUrl = null;
                    curIv = null;
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                String v = line.substring(17).trim();
                String[] parts = v.split("@");
                pendingRangeLength = parseLong(parts[0], -1);
                pendingRangeStart = parts.length > 1
                        ? parseLong(parts[1], -1) : nextRangeStart;
            } else if (!line.startsWith("#")) {
                Segment s = new Segment();
                s.url = SourceResolver.resolveRelative(playlistUrl, line);
                s.sequence = mediaSequence + segments.size();
                s.keyUrl = curKeyUrl;
                s.iv = curIv;
                if (pendingRangeLength > 0) {
                    s.rangeLength = pendingRangeLength;
                    s.rangeStart = Math.max(0, pendingRangeStart);
                    nextRangeStart = s.rangeStart + s.rangeLength;
                    pendingRangeLength = -1;
                    pendingRangeStart = -1;
                }
                segments.add(s);
            }
        }
        if (segments.isEmpty()) {
            throw new IOException("Playlist HLS tidak punya segmen.");
        }
        if (live) {
            note = (note.isEmpty() ? "" : note + "; ")
                    + "stream live, diambil segmen yang tersedia saat ini";
        }

        // Unduh segmen paralel ke file sementara, lalu gabung berurutan.
        final File[] segFiles = new File[segments.size()];
        final AtomicInteger nextIdx = new AtomicInteger(0);
        final AtomicInteger doneCount = new AtomicInteger(0);
        final AtomicLong doneBytes = new AtomicLong(0);
        final IOException[] error = new IOException[1];
        final byte[][] keyCache = new byte[1][];
        final String[] keyCacheUrl = new String[1];

        int workers = Math.min(SEGMENT_THREADS, segments.size());
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[128 * 1024];
                    while (true) {
                        if (progress != null && progress.isCancelled()) {
                            return;
                        }
                        int idx = nextIdx.getAndIncrement();
                        if (idx >= segments.size()) {
                            return;
                        }
                        try {
                            Segment s = segments.get(idx);
                            byte[] data = fetchSegment(s, buf);
                            if (s.keyUrl != null) {
                                byte[] key;
                                synchronized (keyCache) {
                                    if (keyCache[0] == null
                                            || !s.keyUrl.equals(keyCacheUrl[0])) {
                                        keyCache[0] = fetchBytes(s.keyUrl);
                                        keyCacheUrl[0] = s.keyUrl;
                                    }
                                    key = keyCache[0];
                                }
                                data = decryptAes128(data, key,
                                        s.iv != null ? s.iv
                                                : ivFromSequence(s.sequence));
                            }
                            File f = new File(tmpDir, "hls_seg_" + idx);
                            try (FileOutputStream fos = new FileOutputStream(f)) {
                                fos.write(data);
                            }
                            segFiles[idx] = f;
                            long db = doneBytes.addAndGet(data.length);
                            int dc = doneCount.incrementAndGet();
                            if (progress != null) {
                                long est = dc > 0
                                        ? db * segments.size() / dc : db;
                                progress.onProgress(db, Math.max(est, db),
                                        dc, segments.size());
                            }
                        } catch (IOException e) {
                            synchronized (error) {
                                if (error[0] == null) {
                                    error[0] = e;
                                }
                            }
                            return;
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
            }
        }
        try {
            if (progress != null && progress.isCancelled()) {
                throw new ParallelDownloader.CancelledException();
            }
            if (error[0] != null) {
                throw error[0];
            }
            // Audio terpisah: video ditulis ke file sementara dulu,
            // lalu digabung muxer sendiri sesudah audio diunduh.
            File videoTarget = audioPlaylistUrl != null
                    ? File.createTempFile("hls_video", ".bin", tmpDir)
                    : outFile;
            long total = 0;
            try (FileOutputStream out = new FileOutputStream(videoTarget)) {
                if (initUrl != null) {
                    byte[] init = fetchBytes(initUrl);
                    out.write(init);
                    total += init.length;
                }
                byte[] buf = new byte[256 * 1024];
                for (File f : segFiles) {
                    if (f == null) {
                        throw new IOException("Segmen hilang saat gabung HLS.");
                    }
                    try (FileInputStream in = new FileInputStream(f)) {
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                            total += n;
                        }
                    }
                }
            }
            Result r = new Result();
            r.fmp4 = initUrl != null;
            r.segments = segments.size();
            r.bytes = total;
            if (audioPlaylistUrl != null) {
                File audioTmp = File.createTempFile(
                        "hls_audio", ".bin", tmpDir);
                try {
                    Result ar = download(audioPlaylistUrl, 0, audioTmp,
                            tmpDir, progress);
                    Mp4Muxer.mux(videoTarget, audioTmp, outFile, null);
                    r.fmp4 = true;
                    r.bytes = outFile.length();
                    r.segments += ar.segments;
                    note = (note.isEmpty() ? "" : note + "; ")
                            + "audio rendition terpisah digabung";
                } catch (IOException e) {
                    if (progress != null && progress.isCancelled()) {
                        throw e;
                    }
                    // Gabung gagal: simpan video apa adanya, jujur di log.
                    copyFile(videoTarget, outFile);
                    r.bytes = outFile.length();
                    note = (note.isEmpty() ? "" : note + "; ")
                            + "audio terpisah gagal digabung ("
                            + e.getMessage() + "), video tanpa suara";
                } finally {
                    audioTmp.delete();
                    videoTarget.delete();
                }
            }
            r.note = note;
            return r;
        } finally {
            for (File f : segFiles) {
                if (f != null && f.exists()) {
                    f.delete();
                }
            }
        }
    }

    private static String[] pickVariant(String master, String baseUrl,
                                      int maxHeight) {
        String[] lines = master.split("\n");
        String[] best = null;
        int bestHeight = -1;
        long bestBandwidth = -1;
        String[] fallback = null;
        long fallbackBandwidth = Long.MAX_VALUE;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF")) {
                continue;
            }
            String uri = null;
            for (int j = i + 1; j < lines.length; j++) {
                String l = lines[j].trim();
                if (!l.isEmpty() && !l.startsWith("#")) {
                    uri = l;
                    break;
                }
            }
            if (uri == null) {
                continue;
            }
            int height = 0;
            Matcher rm = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)")
                    .matcher(line);
            if (rm.find()) {
                height = Math.min(Integer.parseInt(rm.group(1)),
                        Integer.parseInt(rm.group(2)));
            }
            long bandwidth = 0;
            Matcher bm = Pattern.compile("BANDWIDTH=(\\d+)").matcher(line);
            if (bm.find()) {
                bandwidth = Long.parseLong(bm.group(1));
            }
            String abs = SourceResolver.resolveRelative(baseUrl, uri);
            String[] cand = {abs, attr(line, "AUDIO"),
                    attr(line, "CODECS")};
            if (maxHeight <= 0 || height == 0 || height <= maxHeight) {
                if (height > bestHeight
                        || (height == bestHeight && bandwidth > bestBandwidth)) {
                    bestHeight = height;
                    bestBandwidth = bandwidth;
                    best = cand;
                }
            }
            if (bandwidth > 0 && bandwidth < fallbackBandwidth) {
                fallbackBandwidth = bandwidth;
                fallback = cand;
            }
        }
        return best != null ? best : fallback;
    }

    private static String audioRenditionUrl(String master, String baseUrl,
                                            String groupId) {
        for (String rawLine : master.split("\n")) {
            String line = rawLine.trim();
            if (!line.startsWith("#EXT-X-MEDIA:")) {
                continue;
            }
            if (!"AUDIO".equalsIgnoreCase(attr(line, "TYPE"))) {
                continue;
            }
            if (!groupId.equals(attr(line, "GROUP-ID"))) {
                continue;
            }
            String uri = attr(line, "URI");
            if (uri != null && !uri.isEmpty()) {
                return SourceResolver.resolveRelative(baseUrl, uri);
            }
        }
        return null;
    }

    private static void copyFile(File from, File to) throws IOException {
        try (FileInputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    private static byte[] fetchSegment(Segment s, byte[] buf)
            throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 4; attempt++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(s.url).openConnection();
                c.setConnectTimeout(20000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", UA);
                if (s.rangeLength > 0) {
                    c.setRequestProperty("Range", "bytes=" + s.rangeStart
                            + "-" + (s.rangeStart + s.rangeLength - 1));
                }
                int code = c.getResponseCode();
                if (code == 403 || code == 429) {
                    throw new IOException("Rate-limit HTTP " + code);
                }
                if (code >= 400) {
                    throw new IOException("Segmen HTTP " + code);
                }
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    return out.toByteArray();
                }
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(1000L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                if (c != null) {
                    c.disconnect();
                }
            }
        }
        throw last != null ? last : new IOException("Segmen gagal diunduh.");
    }

    private static byte[] fetchBytes(String url) throws IOException {
        HttpURLConnection c =
                (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", UA);
        try {
            if (c.getResponseCode() >= 400) {
                throw new IOException("HTTP " + c.getResponseCode()
                        + " buat " + url);
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    private static byte[] decryptAes128(byte[] data, byte[] key, byte[] iv)
            throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE,
                    new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return cipher.doFinal(data);
        } catch (Exception e) {
            throw new IOException("Dekripsi segmen AES-128 gagal: "
                    + e.getMessage());
        }
    }

    private static byte[] ivFromSequence(long sequence) {
        byte[] iv = new byte[16];
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) (sequence & 0xFF);
            sequence >>>= 8;
        }
        return iv;
    }

    private static byte[] parseIv(String hex) {
        String h = hex.trim().toLowerCase(Locale.US);
        if (h.startsWith("0x")) {
            h = h.substring(2);
        }
        byte[] iv = new byte[16];
        int start = Math.max(0, h.length() - 32);
        String tail = h.substring(start);
        if (tail.length() % 2 == 1) {
            tail = "0" + tail;
        }
        int offset = 16 - tail.length() / 2;
        for (int i = 0; i < tail.length(); i += 2) {
            iv[offset + i / 2] = (byte) Integer.parseInt(
                    tail.substring(i, i + 2), 16);
        }
        return iv;
    }

    private static String attr(String line, String name) {
        Matcher m = Pattern.compile(name + "=\"([^\"]*)\"").matcher(line);
        if (m.find()) {
            return m.group(1);
        }
        m = Pattern.compile(name + "=([^,]+)").matcher(line);
        return m.find() ? m.group(1).trim() : null;
    }

    private static long parseLong(String s, long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }
}
