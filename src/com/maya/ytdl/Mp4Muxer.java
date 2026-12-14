package com.maya.ytdl;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

// Muxer MP4 murni Java (v8): gabung video-only AVC + audio AAC jadi satu
// MP4 TANPA MediaMuxer/MediaExtractor. Kenapa: di HP Madi v7 gabungnya
// cuma 3 MB/s (~5 menit buat file 960 MB) karena 580 ribu panggilan
// writeSampleData/readSampleData per sample lewat JNI + nulis lewat
// MediaStore FUSE. Di sini sample tidak pernah disentuh satu-satu:
// tabel sample (stsz/stsc/stco/stts/ctts/stss) dibaca dari file sumber,
// trak di-clone apa adanya (stsd/stts/ctts/stss/stsz/elst utuh, jadi
// sinkronisasi A/V persis sumber), cuma stsc + co64 yang ditulis ulang
// buat layout chunk baru, lalu byte sample disalin per run kontigu
// pakai FileChannel.transferTo (sendfile). Hasil: ftyp + moov di depan
// (faststart) + mdat, chunk interleaved per blok 30 detik.
//
// Murni java.io/java.nio, tanpa dependensi Android, jadi bisa diuji
// di JVM biasa lawan file MP4 sungguhan.
//
// Kalau struktur sumber di luar dugaan (codec bukan avc1/mp4a, tabel
// tidak konsisten, dll) muxer ini melempar MuxException dan pemanggil
// fallback ke jalur MediaMuxer v7. Tidak ada hasil bisu/rusak diam-diam.
public final class Mp4Muxer {

    public interface Progress {
        void onProgress(long doneBytes, long totalBytes);

        boolean isCancelled();
    }

    public static class MuxException extends IOException {
        public MuxException(String msg) {
            super(msg);
        }
    }

    public static final class Result {
        public long bytesCopied;
        public int videoSamples;
        public int audioSamples;
        public int chunks;
        public double durationSec;
        // Statistik jalur salin (v1.9, buat diagnosis kecepatan):
        public long transferToCalls;
        public long manualBytes;
        public int smallTransferFallbacks;
        public int copyThreads;
        // v1.11: sumber fragmented MP4 (googlevideo DASH)?
        public boolean videoFragmented;
        public boolean audioFragmented;
    }

    private static final int BLOCK_SECONDS = 30;

    private Mp4Muxer() {
    }

    // ---------- struktur box di dalam byte[] (moov) ----------

    private static final class Box {
        final String type;
        final int start;       // awal box (termasuk header)
        final int header;      // ukuran header (8 atau 16)
        final int size;        // ukuran total box

        Box(String type, int start, int header, int size) {
            this.type = type;
            this.start = start;
            this.header = header;
            this.size = size;
        }

        int contentStart() {
            return start + header;
        }

        int end() {
            return start + size;
        }
    }

    private static List<Box> children(byte[] b, int from, int to)
            throws MuxException {
        List<Box> out = new ArrayList<>();
        int p = from;
        while (p + 8 <= to) {
            long size = u32(b, p);
            String type = typeAt(b, p + 4);
            int header = 8;
            if (size == 1) {
                if (p + 16 > to) {
                    throw new MuxException("box largesize terpotong: " + type);
                }
                size = u64(b, p + 8);
                header = 16;
            } else if (size == 0) {
                size = to - p;
            }
            if (size < header || p + size > to) {
                throw new MuxException("box rusak: " + type + " size=" + size);
            }
            out.add(new Box(type, p, header, (int) size));
            p += (int) size;
        }
        return out;
    }

    private static Box find(List<Box> boxes, String type) {
        for (Box b : boxes) {
            if (b.type.equals(type)) {
                return b;
            }
        }
        return null;
    }

    private static long u32(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }

    private static long u64(byte[] b, int off) {
        return (u32(b, off) << 32) | u32(b, off + 4);
    }

    private static int i32(byte[] b, int off) {
        return (int) u32(b, off);
    }

    private static String typeAt(byte[] b, int off) {
        return new String(b, off, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private static void put32(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void put64(byte[] b, int off, long v) {
        put32(b, off, v >>> 32);
        put32(b, off + 4, v);
    }

    // ---------- track sumber ----------

    private static final class Track {
        File file;
        FileChannel ch;
        byte[] moov;            // moov sumber utuh
        int moovHeader;
        Box trak;               // posisi trak di dalam moov
        Box mvhd;               // posisi mvhd di dalam moov
        long movieTimescale;
        long timescale;         // mdhd
        long duration;          // mdhd, satuan timescale track
        String codec;
        int[] sampleSizes;
        long[] sampleOffsets;   // offset absolut di file sumber
        long[] decodeTimes;     // satuan timescale track
        long totalBytes;
        // v1.11 fragmented MP4 (fMP4/DASH googlevideo): tabel sample
        // di moov kosong (stsz sample_count=0), sample sebenarnya ada
        // di moof/traf/trun. Field di bawah diisi parseFragments().
        long trackId;
        String handler;
        boolean fragmented;
        long[] sampleDurations; // satuan timescale track
        long[] ctoOffsets;      // composition offset, null kalau semua 0
        boolean[] syncSamples;  // null kalau semua sync
    }

    private static Track parseTrack(File file, String wantHandler,
                                    String wantCodec) throws IOException {
        Track t = new Track();
        t.file = file;
        FileInputStream fis = new FileInputStream(file);
        t.ch = fis.getChannel();
        long fileLen = t.ch.size();
        // Cari moov di top-level (bisa di depan atau belakang file).
        Box moovBox = null;
        long pos = 0;
        ByteBuffer hdr = ByteBuffer.allocate(16);
        while (pos + 8 <= fileLen) {
            hdr.clear();
            hdr.limit(8);
            readFullyAt(t.ch, hdr, pos);
            long size = hdr.getInt(0) & 0xFFFFFFFFL;
            String type = typeAt(hdr.array(), 4);
            int header = 8;
            if (size == 1) {
                hdr.clear();
                hdr.limit(16);
                readFullyAt(t.ch, hdr, pos);
                size = hdr.getLong(8);
                header = 16;
            } else if (size == 0) {
                size = fileLen - pos;
            }
            if (size < header || pos + size > fileLen) {
                throw new MuxException("box top-level rusak: " + type);
            }
            if (type.equals("moov")) {
                moovBox = new Box(type, (int) pos, header, (int) size);
                break;
            }
            pos += size;
        }
        if (moovBox == null) {
            throw new MuxException("moov tidak ketemu di " + file.getName());
        }
        if (moovBox.size > 64 * 1024 * 1024) {
            throw new MuxException("moov kegedean: " + moovBox.size);
        }
        t.moovHeader = moovBox.header;
        t.moov = new byte[moovBox.size];
        readFullyAt(t.ch, ByteBuffer.wrap(t.moov), moovBox.start);

        List<Box> moovChildren = children(t.moov, moovBox.header, moovBox.size);
        t.mvhd = find(moovChildren, "mvhd");
        if (t.mvhd == null) {
            throw new MuxException("mvhd tidak ada");
        }
        int mv = t.mvhd.contentStart();
        int mvVersion = t.moov[mv] & 0xFF;
        t.movieTimescale = u32(t.moov,
                mv + (mvVersion == 1 ? 20 : 12));
        if (t.movieTimescale <= 0) {
            throw new MuxException("movie timescale tidak valid");
        }

        // Pilih trak dengan handler yang dicari (vide/soun).
        Box chosen = null;
        Box chosenMdia = null;
        for (Box c : moovChildren) {
            if (!c.type.equals("trak")) {
                continue;
            }
            Box mdia = find(children(t.moov, c.contentStart(), c.end()), "mdia");
            if (mdia == null) {
                continue;
            }
            Box hdlr = find(children(t.moov, mdia.contentStart(), mdia.end()),
                    "hdlr");
            if (hdlr == null) {
                continue;
            }
            // hdlr: version/flags(4) pre_defined(4) handler_type(4)
            String handler = typeAt(t.moov, hdlr.contentStart() + 8);
            if (handler.equals(wantHandler)) {
                chosen = c;
                chosenMdia = mdia;
                t.handler = handler;
                break;
            }
        }
        if (chosen == null) {
            throw new MuxException("track " + wantHandler + " tidak ada");
        }
        t.trak = chosen;
        // track_ID dari tkhd (buat mencocokkan traf di file fragmented).
        Box tkhdBox = find(children(t.moov, chosen.contentStart(),
                chosen.end()), "tkhd");
        if (tkhdBox != null) {
            int tc = tkhdBox.contentStart();
            int tkVersion = t.moov[tc] & 0xFF;
            t.trackId = u32(t.moov, tc + (tkVersion == 1 ? 20 : 12));
        }

        List<Box> mdiaChildren = children(t.moov,
                chosenMdia.contentStart(), chosenMdia.end());
        Box mdhd = find(mdiaChildren, "mdhd");
        Box minf = find(mdiaChildren, "minf");
        if (mdhd == null || minf == null) {
            throw new MuxException("mdhd/minf tidak ada");
        }
        int md = mdhd.contentStart();
        int mdVersion = t.moov[md] & 0xFF;
        if (mdVersion == 1) {
            t.timescale = u32(t.moov, md + 20);
            t.duration = u64(t.moov, md + 24);
        } else {
            t.timescale = u32(t.moov, md + 12);
            t.duration = u32(t.moov, md + 16);
        }
        if (t.timescale <= 0) {
            throw new MuxException("track timescale tidak valid");
        }

        Box stbl = find(children(t.moov, minf.contentStart(), minf.end()),
                "stbl");
        if (stbl == null) {
            throw new MuxException("stbl tidak ada");
        }
        List<Box> st = children(t.moov, stbl.contentStart(), stbl.end());
        Box stsd = find(st, "stsd");
        Box stts = find(st, "stts");
        Box stsc = find(st, "stsc");
        Box stsz = find(st, "stsz");
        Box stz2 = find(st, "stz2");
        Box stco = find(st, "stco");
        Box co64 = find(st, "co64");
        if (stsd == null) {
            throw new MuxException("stsd tidak ada di track "
                    + wantHandler + " " + file.getName());
        }
        // stsd: version/flags(4) entry_count(4) lalu entry pertama.
        long entryCount = u32(t.moov, stsd.contentStart() + 4);
        if (entryCount < 1) {
            throw new MuxException("stsd kosong");
        }
        t.codec = typeAt(t.moov, stsd.contentStart() + 8 + 4);
        if (!t.codec.equals(wantCodec)) {
            throw new MuxException("codec " + t.codec
                    + " bukan " + wantCodec);
        }

        // stsz: version/flags(4) sample_size(4) sample_count(4) [sizes...]
        // stz2: version/flags(4) reserved(3) field_size(1) sample_count(4)
        //       [sizes terkemas 4/8/16 bit]
        // File fragmented (googlevideo DASH): stsz sample_count=0 dan
        // tabel lain kosong; sample ada di moof/traf/trun.
        long sampleCount = -1;
        if (stsz != null) {
            sampleCount = u32(t.moov, stsz.contentStart() + 8);
        } else if (stz2 != null) {
            sampleCount = u32(t.moov, stz2.contentStart() + 8);
        }
        if (sampleCount == 0 || (stsz == null && stz2 == null)) {
            parseFragments(t, fileLen);
            return t;
        }
        if (stts == null || stsc == null || (stco == null && co64 == null)) {
            throw new MuxException("tabel sample tidak lengkap di track "
                    + wantHandler + " " + file.getName());
        }
        if (sampleCount < 0 || sampleCount > 20_000_000) {
            throw new MuxException("sample_count aneh: " + sampleCount
                    + " di track " + wantHandler + " " + file.getName());
        }
        int n = (int) sampleCount;
        t.sampleSizes = new int[n];
        if (stsz != null) {
            long uniformSize = u32(t.moov, stsz.contentStart() + 4);
            for (int i = 0; i < n; i++) {
                long sz = uniformSize != 0 ? uniformSize
                        : u32(t.moov, stsz.contentStart() + 12 + i * 4);
                if (sz <= 0 || sz > 64 * 1024 * 1024) {
                    throw new MuxException("ukuran sample aneh: " + sz
                            + " di track " + wantHandler);
                }
                t.sampleSizes[i] = (int) sz;
                t.totalBytes += sz;
            }
        } else {
            int fieldSize = t.moov[stz2.contentStart() + 7] & 0xFF;
            int base = stz2.contentStart() + 12;
            for (int i = 0; i < n; i++) {
                long sz;
                if (fieldSize == 4) {
                    int b = t.moov[base + i / 2] & 0xFF;
                    sz = (i % 2 == 0) ? (b >>> 4) : (b & 0xF);
                } else if (fieldSize == 8) {
                    sz = t.moov[base + i] & 0xFF;
                } else if (fieldSize == 16) {
                    sz = ((t.moov[base + i * 2] & 0xFF) << 8)
                            | (t.moov[base + i * 2 + 1] & 0xFF);
                } else {
                    throw new MuxException("stz2 field_size aneh: "
                            + fieldSize + " di track " + wantHandler);
                }
                if (sz <= 0 || sz > 64 * 1024 * 1024) {
                    throw new MuxException("ukuran sample stz2 aneh: " + sz
                            + " di track " + wantHandler);
                }
                t.sampleSizes[i] = (int) sz;
                t.totalBytes += sz;
            }
        }

        // Offset tiap sample dari stsc + stco/co64.
        Box chunkBox = stco != null ? stco : co64;
        boolean is64 = stco == null;
        long chunkCount = u32(t.moov, chunkBox.contentStart() + 4);
        if (chunkCount <= 0 || chunkCount > 20_000_000) {
            throw new MuxException("chunk_count aneh: " + chunkCount);
        }
        long[] chunkOffsets = new long[(int) chunkCount];
        for (int i = 0; i < chunkCount; i++) {
            chunkOffsets[i] = is64
                    ? u64(t.moov, chunkBox.contentStart() + 8 + i * 8)
                    : u32(t.moov, chunkBox.contentStart() + 8 + i * 4);
        }
        long stscCount = u32(t.moov, stsc.contentStart() + 4);
        if (stscCount <= 0 || stscCount > 1_000_000) {
            throw new MuxException("stsc entry aneh: " + stscCount);
        }
        t.sampleOffsets = new long[n];
        int sampleIdx = 0;
        for (int chunk = 1; chunk <= chunkCount; chunk++) {
            // samples_per_chunk dari entry stsc terakhir yang first_chunk <= chunk
            long perChunk = -1;
            for (int e = 0; e < stscCount; e++) {
                int off = stsc.contentStart() + 8 + e * 12;
                long firstChunk = u32(t.moov, off);
                if (firstChunk <= chunk) {
                    perChunk = u32(t.moov, off + 4);
                } else {
                    break;
                }
            }
            if (perChunk <= 0) {
                throw new MuxException("stsc tidak menutupi chunk " + chunk);
            }
            long off = chunkOffsets[chunk - 1];
            for (long s = 0; s < perChunk && sampleIdx < n; s++) {
                t.sampleOffsets[sampleIdx] = off;
                off += t.sampleSizes[sampleIdx];
                sampleIdx++;
            }
        }
        if (sampleIdx != n) {
            throw new MuxException("sample dari chunk=" + sampleIdx
                    + " != stsz=" + n);
        }
        for (int i = 0; i < n; i++) {
            if (t.sampleOffsets[i] < 0
                    || t.sampleOffsets[i] + t.sampleSizes[i] > fileLen) {
                throw new MuxException("sample di luar file: " + i);
            }
        }

        // Decode time tiap sample dari stts.
        long sttsCount = u32(t.moov, stts.contentStart() + 4);
        t.decodeTimes = new long[n];
        int idx = 0;
        long time = 0;
        for (int e = 0; e < sttsCount; e++) {
            int off = stts.contentStart() + 8 + e * 8;
            long count = u32(t.moov, off);
            long delta = u32(t.moov, off + 4);
            for (long s = 0; s < count && idx < n; s++) {
                t.decodeTimes[idx++] = time;
                time += delta;
            }
        }
        if (idx != n) {
            throw new MuxException("stts total=" + idx + " != stsz=" + n);
        }
        if (t.duration <= 0) {
            t.duration = time;
        }
        return t;
    }

    // ---------- fragmented MP4 (fMP4 / DASH googlevideo) ----------
    //
    // Stream adaptif YouTube (itag 137/140 dst) adalah fragmented MP4:
    // moov cuma berisi stsd + tabel kosong (stsz sample_count=0,
    // stco/stts kosong) + mvex/trex, sedangkan sample sebenarnya
    // tersebar di rangkaian moof (mfhd + traf: tfhd/tfdt/trun) + mdat.
    // Di sini semua fragmen dibaca dan tabel sample dibangun ulang
    // (ukuran, offset absolut, decode time, durasi, cto, sync),
    // lalu writeStbl() mensintesis stts/ctts/stss/stsz dari data itu
    // supaya hasil gabungan MP4 biasa (bukan fragmented lagi).

    private static void parseFragments(Track t, long fileLen)
            throws IOException {
        t.fragmented = true;
        // Default dari mvex/trex buat track ini.
        long trexDuration = 0;
        long trexSize = 0;
        long trexFlags = 0;
        List<Box> moovChildren = children(t.moov,
                t.moovHeader, t.moov.length);
        Box mvex = find(moovChildren, "mvex");
        if (mvex != null) {
            for (Box c : children(t.moov, mvex.contentStart(), mvex.end())) {
                if (!c.type.equals("trex")) {
                    continue;
                }
                int p = c.contentStart() + 4; // lewati version/flags
                long id = u32(t.moov, p);
                if (id == t.trackId) {
                    trexDuration = u32(t.moov, p + 8);
                    trexSize = u32(t.moov, p + 12);
                    trexFlags = u32(t.moov, p + 16);
                }
            }
        }

        List<Integer> sizes = new ArrayList<>();
        List<Long> offsets = new ArrayList<>();
        List<Long> decodeTimes = new ArrayList<>();
        List<Long> durations = new ArrayList<>();
        List<Long> ctos = new ArrayList<>();
        List<Boolean> syncs = new ArrayList<>();
        boolean anyCto = false;
        boolean anyNonSync = false;

        long pos = 0;
        long prevTrafDataEnd = -1;
        ByteBuffer hdr = ByteBuffer.allocate(16);
        while (pos + 8 <= fileLen) {
            hdr.clear();
            hdr.limit(8);
            readFullyAt(t.ch, hdr, pos);
            long size = hdr.getInt(0) & 0xFFFFFFFFL;
            String type = typeAt(hdr.array(), 4);
            int header = 8;
            if (size == 1) {
                hdr.clear();
                hdr.limit(16);
                readFullyAt(t.ch, hdr, pos);
                size = hdr.getLong(8);
                header = 16;
            } else if (size == 0) {
                size = fileLen - pos;
            }
            if (size < header || pos + size > fileLen) {
                throw new MuxException("box top-level rusak: " + type
                        + " di track " + t.handler + " "
                        + t.file.getName());
            }
            if (type.equals("moof")) {
                if (size > 64 * 1024 * 1024) {
                    throw new MuxException("moof kegedean: " + size);
                }
                byte[] moof = new byte[(int) size];
                readFullyAt(t.ch, ByteBuffer.wrap(moof), pos);
                prevTrafDataEnd = parseMoof(t, moof, pos, header,
                        trexDuration, trexSize, trexFlags,
                        prevTrafDataEnd, sizes, offsets, decodeTimes,
                        durations, ctos, syncs);
            }
            pos += size;
        }
        int n = sizes.size();
        if (n == 0) {
            throw new MuxException("tidak ada sample fragmen (moof/trun) "
                    + "di track " + t.handler + " " + t.file.getName());
        }
        if (n > 20_000_000) {
            throw new MuxException("sample fragmen kebanyakan: " + n
                    + " di track " + t.handler);
        }
        t.sampleSizes = new int[n];
        t.sampleOffsets = new long[n];
        t.decodeTimes = new long[n];
        t.sampleDurations = new long[n];
        long[] ctoArr = new long[n];
        boolean[] syncArr = new boolean[n];
        long endTime = 0;
        for (int i = 0; i < n; i++) {
            t.sampleSizes[i] = sizes.get(i);
            t.sampleOffsets[i] = offsets.get(i);
            t.decodeTimes[i] = decodeTimes.get(i);
            t.sampleDurations[i] = durations.get(i);
            ctoArr[i] = ctos.get(i);
            syncArr[i] = syncs.get(i);
            if (ctoArr[i] != 0) {
                anyCto = true;
            }
            if (!syncArr[i]) {
                anyNonSync = true;
            }
            t.totalBytes += t.sampleSizes[i];
            endTime = Math.max(endTime,
                    t.decodeTimes[i] + t.sampleDurations[i]);
            if (t.sampleOffsets[i] < 0
                    || t.sampleOffsets[i] + t.sampleSizes[i] > fileLen) {
                throw new MuxException("sample fragmen di luar file: " + i
                        + " di track " + t.handler);
            }
        }
        t.ctoOffsets = anyCto ? ctoArr : null;
        t.syncSamples = anyNonSync ? syncArr : null;
        if (t.duration <= 0 || endTime > t.duration) {
            t.duration = endTime;
        }
    }

    // Parse satu moof; kembalikan akhir data traf terakhir (buat
    // base offset implisit fragmen berikutnya).
    private static long parseMoof(Track t, byte[] moof, long moofPos,
            int moofHeader, long trexDuration, long trexSize,
            long trexFlags, long prevTrafDataEnd,
            List<Integer> sizes, List<Long> offsets,
            List<Long> decodeTimes, List<Long> durations,
            List<Long> ctos, List<Boolean> syncs) throws MuxException {
        long dataEnd = prevTrafDataEnd;
        for (Box traf : children(moof, moofHeader, moof.length)) {
            if (!traf.type.equals("traf")) {
                continue;
            }
            List<Box> kids = children(moof, traf.contentStart(), traf.end());
            Box tfhd = find(kids, "tfhd");
            if (tfhd == null) {
                continue;
            }
            int p = tfhd.contentStart();
            int tfhdFlags = (int) u32(moof, p) & 0xFFFFFF;
            p += 4;
            long trackId = u32(moof, p);
            p += 4;
            if (trackId != t.trackId) {
                continue;
            }
            long baseOffset = -1;
            long defDuration = trexDuration;
            long defSize = trexSize;
            long defFlags = trexFlags;
            if ((tfhdFlags & 0x000001) != 0) { // base-data-offset
                baseOffset = u64(moof, p);
                p += 8;
            }
            if ((tfhdFlags & 0x000002) != 0) { // sample-description-index
                p += 4;
            }
            if ((tfhdFlags & 0x000008) != 0) { // default-sample-duration
                defDuration = u32(moof, p);
                p += 4;
            }
            if ((tfhdFlags & 0x000010) != 0) { // default-sample-size
                defSize = u32(moof, p);
                p += 4;
            }
            if ((tfhdFlags & 0x000020) != 0) { // default-sample-flags
                defFlags = u32(moof, p);
                p += 4;
            }
            boolean defaultBaseIsMoof = (tfhdFlags & 0x020000) != 0;
            if (baseOffset < 0) {
                baseOffset = defaultBaseIsMoof ? moofPos
                        : (dataEnd >= 0 ? dataEnd : moofPos);
            }
            long decodeTime = decodeTimes.isEmpty() ? 0
                    : decodeTimes.get(decodeTimes.size() - 1)
                            + durations.get(durations.size() - 1);
            Box tfdt = find(kids, "tfdt");
            if (tfdt != null) {
                int tp = tfdt.contentStart();
                int tfdtVersion = moof[tp] & 0xFF;
                decodeTime = tfdtVersion == 1
                        ? u64(moof, tp + 4) : u32(moof, tp + 4);
            }
            long cursor = -1; // posisi data sample berikutnya
            for (Box trun : kids) {
                if (!trun.type.equals("trun")) {
                    continue;
                }
                int tp = trun.contentStart();
                int trunVersion = moof[tp] & 0xFF;
                int trunFlags = (int) u32(moof, tp) & 0xFFFFFF;
                tp += 4;
                long sampleCount = u32(moof, tp);
                tp += 4;
                long dataOffset = -1;
                long firstFlags = -1;
                if ((trunFlags & 0x000001) != 0) {
                    dataOffset = i32(moof, tp);
                    tp += 4;
                }
                if ((trunFlags & 0x000004) != 0) {
                    firstFlags = u32(moof, tp);
                    tp += 4;
                }
                boolean hasDuration = (trunFlags & 0x000100) != 0;
                boolean hasSize = (trunFlags & 0x000200) != 0;
                boolean hasFlags = (trunFlags & 0x000400) != 0;
                boolean hasCto = (trunFlags & 0x000800) != 0;
                if (cursor < 0) {
                    cursor = dataOffset >= 0
                            ? baseOffset + dataOffset : baseOffset;
                } else if (dataOffset >= 0) {
                    cursor = baseOffset + dataOffset;
                }
                for (long i = 0; i < sampleCount; i++) {
                    long dur = defDuration;
                    long sz = defSize;
                    long flags = (i == 0 && firstFlags >= 0)
                            ? firstFlags : defFlags;
                    long cto = 0;
                    if (hasDuration) {
                        dur = u32(moof, tp);
                        tp += 4;
                    }
                    if (hasSize) {
                        sz = u32(moof, tp);
                        tp += 4;
                    }
                    if (hasFlags) {
                        flags = u32(moof, tp);
                        tp += 4;
                    }
                    if (hasCto) {
                        cto = trunVersion == 1 ? i32(moof, tp)
                                : u32(moof, tp);
                        tp += 4;
                    }
                    if (sz <= 0 || sz > 64 * 1024 * 1024) {
                        throw new MuxException("ukuran sample fragmen "
                                + "aneh: " + sz + " di track " + t.handler);
                    }
                    if (dur <= 0) {
                        throw new MuxException("durasi sample fragmen "
                                + "aneh: " + dur + " di track " + t.handler);
                    }
                    sizes.add((int) sz);
                    offsets.add(cursor);
                    decodeTimes.add(decodeTime);
                    durations.add(dur);
                    ctos.add(cto);
                    // sample_is_non_sync_sample = bit 16 flag sample.
                    syncs.add((flags & 0x00010000) == 0);
                    cursor += sz;
                    decodeTime += dur;
                }
            }
            dataEnd = cursor >= 0 ? cursor : dataEnd;
        }
        return dataEnd;
    }

    private static void readFullyAt(FileChannel ch, ByteBuffer buf, long pos)
            throws IOException {
        while (buf.hasRemaining()) {
            int r = ch.read(buf, pos);
            if (r < 0) {
                throw new MuxException("EOF tidak terduga");
            }
            pos += r;
        }
    }

    // ---------- rencana chunk ----------

    private static final class Chunk {
        final Track track;
        final int firstSample;
        final int sampleCount;
        long byteSize;
        long outOffset; // diisi saat layout final

        Chunk(Track track, int firstSample, int sampleCount) {
            this.track = track;
            this.firstSample = firstSample;
            this.sampleCount = sampleCount;
            for (int i = 0; i < sampleCount; i++) {
                byteSize += track.sampleSizes[firstSample + i];
            }
        }
    }

    private static List<Chunk> planChunks(Track video, Track audio) {
        List<Chunk> chunks = new ArrayList<>();
        int vi = 0;
        int ai = 0;
        int vn = video.sampleSizes.length;
        int an = audio.sampleSizes.length;
        double windowEnd = BLOCK_SECONDS;
        while (vi < vn || ai < an) {
            int took = 0;
            if (vi < vn) {
                int start = vi;
                long limit = (long) (windowEnd * video.timescale);
                while (vi < vn && video.decodeTimes[vi] < limit) {
                    vi++;
                }
                if (vi == start && (ai >= an
                        || video.decodeTimes[vi] / (double) video.timescale
                                <= audio.decodeTimes[ai]
                                        / (double) audio.timescale)) {
                    vi++; // pastikan maju
                }
                if (vi > start) {
                    chunks.add(new Chunk(video, start, vi - start));
                    took++;
                }
            }
            if (ai < an) {
                int start = ai;
                long limit = (long) (windowEnd * audio.timescale);
                while (ai < an && audio.decodeTimes[ai] < limit) {
                    ai++;
                }
                if (ai == start && (vi >= vn
                        || audio.decodeTimes[ai] / (double) audio.timescale
                                <= video.decodeTimes[vi]
                                        / (double) video.timescale)) {
                    ai++;
                }
                if (ai > start) {
                    chunks.add(new Chunk(audio, start, ai - start));
                    took++;
                }
            }
            if (took == 0) {
                // Kedua track berikutnya di luar jendela: lompat.
                double next = Double.MAX_VALUE;
                if (vi < vn) {
                    next = Math.min(next, video.decodeTimes[vi]
                            / (double) video.timescale);
                }
                if (ai < an) {
                    next = Math.min(next, audio.decodeTimes[ai]
                            / (double) audio.timescale);
                }
                windowEnd = next + BLOCK_SECONDS;
            } else {
                windowEnd += BLOCK_SECONDS;
            }
        }
        return chunks;
    }

    // ---------- bangun moov ----------

    // Tulis box header (size + type) ke out; kembalikan posisi header
    // di aliran supaya size bisa di-patch belakangan.
    private static int writeBoxHeader(ByteArrayOutputStream out, String type)
            throws IOException {
        int pos = out.size();
        out.write(new byte[4]);
        out.write(type.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        return pos;
    }

    private static void patchBoxSize(byte[] b, int headerPos, int totalSize) {
        put32(b, headerPos, totalSize);
    }

    // Clone trak sumber, ganti stsc + stco/co64 dengan layout chunk baru,
    // patch tkhd (track id + durasi), skala elst kalau movie timescale
    // beda. Posisi entri co64 di moov akhir dicatat buat patch offset.
    private static void writeTrak(ByteArrayOutputStream out, Track t,
                                  List<Chunk> myChunks, int trackId,
                                  long movieTimescale,
                                  List<int[]> co64PatchPositions)
            throws IOException {
        int trakHeaderPos = writeBoxHeader(out, "trak");
        List<Box> trakChildren = children(t.moov,
                t.trak.contentStart(), t.trak.end());
        for (Box c : trakChildren) {
            if (c.type.equals("tkhd")) {
                byte[] tkhd = slice(t.moov, c);
                int content = c.header;
                int version = tkhd[content] & 0xFF;
                long durMovie = Math.round(t.duration
                        * (double) movieTimescale / t.timescale);
                if (version == 1) {
                    put32(tkhd, content + 20, trackId);
                    put64(tkhd, content + 28, durMovie);
                } else {
                    put32(tkhd, content + 12, trackId);
                    put32(tkhd, content + 20, durMovie);
                }
                out.write(tkhd);
            } else if (c.type.equals("edts")) {
                byte[] edts = slice(t.moov, c);
                if (t.movieTimescale != movieTimescale) {
                    scaleElst(edts, c.header,
                            (double) movieTimescale / t.movieTimescale);
                }
                out.write(edts);
            } else if (c.type.equals("mdia")) {
                writeMdia(out, t, c, myChunks, co64PatchPositions);
            } else {
                out.write(t.moov, c.start, c.size);
            }
        }
        // size di-patch di array akhir oleh pemanggil lewat penanda:
        co64PatchPositions.add(new int[]{trakHeaderPos, -1, out.size()});
    }

    private static void scaleElst(byte[] edts, int edtsHeader, double ratio)
            throws MuxException {
        List<Box> kids = children(edts, edtsHeader, edts.length);
        Box elst = find(kids, "elst");
        if (elst == null) {
            return;
        }
        int content = elst.contentStart();
        int version = edts[content] & 0xFF;
        long count = u32(edts, content + 4);
        int p = content + 8;
        for (long i = 0; i < count; i++) {
            if (version == 1) {
                long seg = u64(edts, p);
                put64(edts, p, Math.round(seg * ratio));
                p += 20;
            } else {
                long seg = u32(edts, p);
                put32(edts, p, Math.round(seg * ratio));
                p += 12;
            }
        }
    }

    private static void writeMdia(ByteArrayOutputStream out, Track t, Box mdia,
                                  List<Chunk> myChunks,
                                  List<int[]> patchPositions)
            throws IOException {
        int headerPos = writeBoxHeader(out, "mdia");
        for (Box c : children(t.moov, mdia.contentStart(), mdia.end())) {
            if (c.type.equals("minf")) {
                writeMinf(out, t, c, myChunks, patchPositions);
            } else if (c.type.equals("mdhd") && t.fragmented) {
                byte[] mdhd = slice(t.moov, c);
                int content = c.header;
                int version = mdhd[content] & 0xFF;
                if (version == 1) {
                    put64(mdhd, content + 24, t.duration);
                } else {
                    put32(mdhd, content + 16, t.duration);
                }
                out.write(mdhd);
            } else {
                out.write(t.moov, c.start, c.size);
            }
        }
        patchPositions.add(new int[]{headerPos, -1, out.size()});
    }

    private static void writeMinf(ByteArrayOutputStream out, Track t, Box minf,
                                  List<Chunk> myChunks,
                                  List<int[]> patchPositions)
            throws IOException {
        int headerPos = writeBoxHeader(out, "minf");
        for (Box c : children(t.moov, minf.contentStart(), minf.end())) {
            if (c.type.equals("stbl")) {
                writeStbl(out, t, c, myChunks, patchPositions);
            } else {
                out.write(t.moov, c.start, c.size);
            }
        }
        patchPositions.add(new int[]{headerPos, -1, out.size()});
    }

    private static void writeStbl(ByteArrayOutputStream out, Track t, Box stbl,
                                  List<Chunk> myChunks,
                                  List<int[]> patchPositions)
            throws IOException {
        int headerPos = writeBoxHeader(out, "stbl");
        boolean wroteStsc = false;
        boolean wroteCo64 = false;
        for (Box c : children(t.moov, stbl.contentStart(), stbl.end())) {
            if (c.type.equals("stsc")) {
                writeStsc(out, myChunks);
                wroteStsc = true;
            } else if (c.type.equals("stco") || c.type.equals("co64")) {
                writeCo64(out, myChunks, patchPositions);
                wroteCo64 = true;
            } else if (t.fragmented && (c.type.equals("stts")
                    || c.type.equals("ctts") || c.type.equals("stss")
                    || c.type.equals("stsz") || c.type.equals("stz2")
                    || c.type.equals("sdtp"))) {
                // Tabel sumber kosong (fragmented): jangan clone,
                // sintesis dari data fragmen di bawah.
                continue;
            } else {
                // stsd/stts/ctts/stss/stsz/sdtp/... utuh dari sumber.
                out.write(t.moov, c.start, c.size);
            }
        }
        if (t.fragmented) {
            writeSynthesizedTables(out, t);
        }
        if (!wroteStsc) {
            writeStsc(out, myChunks);
        }
        if (!wroteCo64) {
            writeCo64(out, myChunks, patchPositions);
        }
        patchPositions.add(new int[]{headerPos, -1, out.size()});
    }


    // Sintesis stts/ctts/stss/stsz dari data fragmen (track fMP4
    // tabel moov-nya kosong). Entry digabung run-length.
    private static void writeSynthesizedTables(ByteArrayOutputStream out,
                                               Track t) throws IOException {
        int n = t.sampleSizes.length;
        // stts
        List<long[]> stts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            long d = t.sampleDurations[i];
            if (!stts.isEmpty() && stts.get(stts.size() - 1)[1] == d) {
                stts.get(stts.size() - 1)[0]++;
            } else {
                stts.add(new long[]{1, d});
            }
        }
        ByteBuffer b = ByteBuffer.allocate(8 + 4 + 4 + stts.size() * 8);
        b.putInt(b.capacity());
        b.put("stts".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        b.putInt(0);
        b.putInt(stts.size());
        for (long[] e : stts) {
            b.putInt((int) e[0]);
            b.putInt((int) e[1]);
        }
        out.write(b.array());
        // ctts (versi 1 kalau ada offset negatif, selain itu 0)
        if (t.ctoOffsets != null) {
            boolean negative = false;
            for (long c : t.ctoOffsets) {
                if (c < 0) {
                    negative = true;
                    break;
                }
            }
            List<long[]> ctts = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                long c = t.ctoOffsets[i];
                if (!ctts.isEmpty() && ctts.get(ctts.size() - 1)[1] == c) {
                    ctts.get(ctts.size() - 1)[0]++;
                } else {
                    ctts.add(new long[]{1, c});
                }
            }
            b = ByteBuffer.allocate(8 + 4 + 4 + ctts.size() * 8);
            b.putInt(b.capacity());
            b.put("ctts".getBytes(
                    java.nio.charset.StandardCharsets.ISO_8859_1));
            b.putInt(negative ? 0x01000000 : 0);
            b.putInt(ctts.size());
            for (long[] e : ctts) {
                b.putInt((int) e[0]);
                b.putInt((int) e[1]);
            }
            out.write(b.array());
        }
        // stss (hanya kalau tidak semua sync)
        if (t.syncSamples != null) {
            int syncCount = 0;
            for (boolean sy : t.syncSamples) {
                if (sy) {
                    syncCount++;
                }
            }
            b = ByteBuffer.allocate(8 + 4 + 4 + syncCount * 4);
            b.putInt(b.capacity());
            b.put("stss".getBytes(
                    java.nio.charset.StandardCharsets.ISO_8859_1));
            b.putInt(0);
            b.putInt(syncCount);
            for (int i = 0; i < n; i++) {
                if (t.syncSamples[i]) {
                    b.putInt(i + 1);
                }
            }
            out.write(b.array());
        }
        // stsz
        b = ByteBuffer.allocate(8 + 4 + 4 + 4 + n * 4);
        b.putInt(b.capacity());
        b.put("stsz".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        b.putInt(0);
        b.putInt(0); // sample_size tidak seragam
        b.putInt(n);
        for (int sz : t.sampleSizes) {
            b.putInt(sz);
        }
        out.write(b.array());
    }

    private static void writeStsc(ByteArrayOutputStream out,
                                  List<Chunk> myChunks) throws IOException {
        // Satu entry per chunk (first_chunk, samples_per_chunk, desc=1),
        // digabung kalau samples_per_chunk berurutan sama.
        List<int[]> entries = new ArrayList<>();
        for (int i = 0; i < myChunks.size(); i++) {
            int per = myChunks.get(i).sampleCount;
            if (!entries.isEmpty()
                    && entries.get(entries.size() - 1)[1] == per) {
                continue;
            }
            entries.add(new int[]{i + 1, per});
        }
        ByteBuffer b = ByteBuffer.allocate(8 + 4 + 4 + entries.size() * 12);
        b.putInt(8 + 4 + 4 + entries.size() * 12);
        b.put("stsc".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        b.putInt(0); // version/flags
        b.putInt(entries.size());
        for (int[] e : entries) {
            b.putInt(e[0]);
            b.putInt(e[1]);
            b.putInt(1);
        }
        out.write(b.array());
    }

    private static void writeCo64(ByteArrayOutputStream out,
                                  List<Chunk> myChunks,
                                  List<int[]> patchPositions)
            throws IOException {
        int headerPos = writeBoxHeader(out, "co64");
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + myChunks.size() * 8);
        b.putInt(0); // version/flags
        b.putInt(myChunks.size());
        int entriesPos = out.size() + 8;
        out.write(b.array());
        // Offset absolut di-patch setelah ukuran moov diketahui.
        // Penanda: {posisi entri pertama, indeks chunk pertama track ini
        // di daftar global tidak diketahui di sini} -> simpan referensi
        // chunk lewat daftar terpisah yang diisi pemanggil.
        patchPositions.add(new int[]{headerPos, -2, out.size()});
        co64EntryPositions.add(new Object[]{entriesPos, myChunks});
    }

    // Diisi selama writeTrak; dibaca saat patch offset akhir.
    private static List<Object[]> co64EntryPositions;

    private static byte[] slice(byte[] b, Box box) {
        byte[] out = new byte[box.size];
        System.arraycopy(b, box.start, out, 0, box.size);
        return out;
    }

    // ---------- mux utama ----------

    public static synchronized Result mux(File videoFile, File audioFile,
                             File outFile, Progress progress)
            throws IOException {
        Track video = parseTrack(videoFile, "vide", "avc1");
        Track audio = parseTrack(audioFile, "soun", "mp4a");
        try {
            return muxTracks(video, audio, outFile, progress);
        } finally {
            closeQuietly(video.ch);
            closeQuietly(audio.ch);
        }
    }

    private static Result muxTracks(Track video, Track audio,
                                    File outFile, Progress progress)
            throws IOException {
        List<Chunk> chunks = planChunks(video, audio);
        List<Chunk> videoChunks = new ArrayList<>();
        List<Chunk> audioChunks = new ArrayList<>();
        for (Chunk c : chunks) {
            (c.track == video ? videoChunks : audioChunks).add(c);
        }
        long totalBytes = video.totalBytes + audio.totalBytes;
        long movieTimescale = video.movieTimescale;
        double durationSec = Math.max(
                video.duration / (double) video.timescale,
                audio.duration / (double) audio.timescale);

        // ftyp
        byte[] ftyp = buildFtyp();

        // moov (offset co64 di-patch setelah ukurannya ketahuan; co64
        // ukurannya tetap, jadi patch tidak mengubah ukuran moov).
        co64EntryPositions = new ArrayList<>();
        List<int[]> patchPositions = new ArrayList<>();
        ByteArrayOutputStream moovOut = new ByteArrayOutputStream();
        int moovHeaderPos = writeBoxHeader(moovOut, "moov");
        // mvhd clone dari video, patch durasi + next_track_ID.
        byte[] mvhd = slice(video.moov, video.mvhd);
        int mvContent = video.mvhd.header;
        int mvVersion = mvhd[mvContent] & 0xFF;
        long movieDuration = Math.round(durationSec * movieTimescale);
        if (mvVersion == 1) {
            put64(mvhd, mvContent + 24, movieDuration);
        } else {
            put32(mvhd, mvContent + 16, movieDuration);
        }
        put32(mvhd, mvhd.length - 4, 3); // next_track_ID
        moovOut.write(mvhd);
        writeTrak(moovOut, video, videoChunks, 1, movieTimescale,
                patchPositions);
        writeTrak(moovOut, audio, audioChunks, 2, movieTimescale,
                patchPositions);
        byte[] moov = moovOut.toByteArray();
        patchBoxSize(moov, moovHeaderPos, moov.length);
        for (int[] p : patchPositions) {
            // p = {headerPos, -1/-2, endPos}
            patchBoxSize(moov, p[0], p[2] - p[0]);
        }

        // mdat header (64-bit kalau payload >= 4 GB).
        boolean mdat64 = totalBytes + 8 >= 0xFFFFFFFFL;
        int mdatHeader = mdat64 ? 16 : 8;
        long mdatStart = (long) ftyp.length + moov.length + mdatHeader;

        // Offset absolut tiap chunk di file hasil.
        long cursor = mdatStart;
        for (Chunk c : chunks) {
            c.outOffset = cursor;
            cursor += c.byteSize;
        }
        for (Object[] e : co64EntryPositions) {
            int entriesPos = (Integer) e[0];
            @SuppressWarnings("unchecked")
            List<Chunk> myChunks = (List<Chunk>) e[1];
            for (int i = 0; i < myChunks.size(); i++) {
                put64(moov, entriesPos + i * 8, myChunks.get(i).outOffset);
            }
        }
        co64EntryPositions = null;

        // Tulis ftyp + moov + mdat header, lalu salin sample.
        // v1.10: file hasil di-preallocate (setLength) dan sample
        // disalin PARALEL 4 thread ke offset masing-masing (tulis
        // posisional), bukan satu thread transferTo berurutan.
        // Di HP Madi salin satu thread cuma 3 MB/s; storage HP
        // modern sanggup jauh di atas itu kalau antreannya dalam.
        // Tanpa fsync (force) di akhir: file langsung dipindah
        // tahap berikutnya, durabilitas tidak dibutuhkan di sini
        // dan fsync file 1 GB bisa makan waktu lama di eMMC/UFS.
        long fileSize = cursor;
        RandomAccessFile raf = new RandomAccessFile(outFile, "rw");
        try {
            raf.setLength(fileSize);
            FileChannel out = raf.getChannel();
            writeFullyAt(out, ByteBuffer.wrap(ftyp), 0);
            writeFullyAt(out, ByteBuffer.wrap(moov), ftyp.length);
            ByteBuffer mdatHdr = ByteBuffer.allocate(mdatHeader);
            if (mdat64) {
                mdatHdr.putInt(1);
                mdatHdr.put("mdat".getBytes(
                        java.nio.charset.StandardCharsets.ISO_8859_1));
                mdatHdr.putLong(totalBytes + 16);
            } else {
                mdatHdr.putInt((int) (totalBytes + 8));
                mdatHdr.put("mdat".getBytes(
                        java.nio.charset.StandardCharsets.ISO_8859_1));
            }
            mdatHdr.flip();
            writeFullyAt(out, mdatHdr, (long) ftyp.length + moov.length);
        } finally {
            raf.close();
        }

        CopyStats stats = new CopyStats();
        long copied = copyChunksParallel(chunks, outFile, totalBytes,
                progress, stats);

        Result r = new Result();
        r.bytesCopied = copied;
        r.transferToCalls = stats.transferToCalls;
        r.manualBytes = stats.manualBytes;
        r.smallTransferFallbacks = stats.smallTransferFallbacks;
        r.copyThreads = stats.threads;
        r.videoFragmented = video.fragmented;
        r.audioFragmented = audio.fragmented;
        r.videoSamples = video.sampleSizes.length;
        r.audioSamples = audio.sampleSizes.length;
        r.chunks = chunks.size();
        r.durationSec = durationSec;
        return r;
    }

    private static byte[] buildFtyp() {
        String[] brands = {"isom", "iso2", "avc1", "mp41"};
        ByteBuffer b = ByteBuffer.allocate(8 + 4 + 4 + brands.length * 4);
        b.putInt(b.capacity());
        b.put("ftyp".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        b.put("isom".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        b.putInt(512);
        for (String brand : brands) {
            b.put(brand.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        return b.array();
    }

    private static final class CopyStats {
        long transferToCalls;
        long manualBytes;
        int smallTransferFallbacks;
        int threads;
    }

    private static final int COPY_THREADS = 4;

    // Salin semua chunk paralel: tiap thread ambil chunk berikutnya
    // dari antrean bersama, buka channel sumber + tujuan sendiri,
    // tulis posisional ke outOffset chunk-nya. Progres dilaporkan
    // dari total byte yang sudah tertulis (atomik).
    private static long copyChunksParallel(final List<Chunk> chunks,
            final File outFile, final long totalBytes,
            final Progress progress, final CopyStats stats)
            throws IOException {
        final java.util.concurrent.atomic.AtomicInteger next =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicLong copied =
                new java.util.concurrent.atomic.AtomicLong(0);
        final java.util.concurrent.atomic.AtomicReference<IOException> err =
                new java.util.concurrent.atomic.AtomicReference<>();
        int threads = Math.min(COPY_THREADS, Math.max(1, chunks.size()));
        stats.threads = threads;
        Thread[] pool = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            pool[i] = new Thread(new Runnable() {
                @Override
                public void run() {
                    RandomAccessFile raf = null;
                    try {
                        raf = new RandomAccessFile(outFile, "rw");
                        FileChannel out = raf.getChannel();
                        ByteBuffer buf = ByteBuffer.allocateDirect(
                                4 * 1024 * 1024);
                        int idx;
                        while (err.get() == null
                                && (idx = next.getAndIncrement())
                                        < chunks.size()) {
                            if (progress != null
                                    && progress.isCancelled()) {
                                err.compareAndSet(null,
                                        new MuxException("dibatalkan"));
                                break;
                            }
                            Chunk c = chunks.get(idx);
                            FileInputStream in = sourceStream(c.track);
                            long n = copyChunkPositional(c,
                                    in.getChannel(), out, buf,
                                    copied, totalBytes, progress);
                            synchronized (stats) {
                                stats.manualBytes += n;
                            }
                        }
                    } catch (IOException e) {
                        err.compareAndSet(null, e);
                    } finally {
                        closeQuietly(raf);
                        closeStreams();
                    }
                }

                // Stream sumber per thread, di-cache per file.
                private final java.util.Map<File, FileInputStream> streams =
                        new java.util.HashMap<>();

                private FileInputStream sourceStream(Track t)
                        throws IOException {
                    FileInputStream in = streams.get(t.file);
                    if (in == null) {
                        in = new FileInputStream(t.file);
                        streams.put(t.file, in);
                    }
                    return in;
                }

                private void closeStreams() {
                    for (FileInputStream in : streams.values()) {
                        try {
                            in.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            });
            pool[i].start();
        }
        for (Thread t : pool) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new MuxException("dibatalkan");
            }
        }
        if (err.get() != null) {
            throw err.get();
        }
        return copied.get();
    }

    // Salin sample satu chunk ke offset tujuannya. Sample yang
    // kontigu di sumber digabung jadi satu run; run disalin manual
    // buffer 4 MB baca/tulis posisional (thread-safe, tanpa
    // mengubah posisi channel bersama).
    private static long copyChunkPositional(Chunk c, FileChannel src,
            FileChannel out, ByteBuffer buf,
            java.util.concurrent.atomic.AtomicLong copiedTotal,
            long totalBytes, Progress progress) throws IOException {
        Track t = c.track;
        long outPos = c.outOffset;
        long copied = 0;
        int i = c.firstSample;
        int end = c.firstSample + c.sampleCount;
        while (i < end) {
            long runStart = t.sampleOffsets[i];
            long runEnd = runStart + t.sampleSizes[i];
            i++;
            while (i < end && t.sampleOffsets[i] == runEnd) {
                runEnd += t.sampleSizes[i];
                i++;
            }
            long pos = runStart;
            long remaining = runEnd - runStart;
            while (remaining > 0) {
                buf.clear();
                buf.limit((int) Math.min(buf.capacity(), remaining));
                int r = src.read(buf, pos);
                if (r < 0) {
                    throw new MuxException("EOF saat salin sample");
                }
                buf.flip();
                long wp = outPos;
                while (buf.hasRemaining()) {
                    wp += out.write(buf, wp);
                }
                pos += r;
                outPos += r;
                remaining -= r;
                copied += r;
                long agg = copiedTotal.addAndGet(r);
                if (progress != null) {
                    progress.onProgress(agg, totalBytes);
                }
            }
        }
        return copied;
    }

    private static void writeFullyAt(FileChannel out, ByteBuffer buf,
                                     long pos) throws IOException {
        while (buf.hasRemaining()) {
            pos += out.write(buf, pos);
        }
    }

    private static void closeQuietly(RandomAccessFile raf) {
        try {
            if (raf != null) {
                raf.close();
            }
        } catch (Exception ignored) {
        }
    }

    private static void closeQuietly(FileChannel ch) {
        try {
            if (ch != null) {
                ch.close();
            }
        } catch (Exception ignored) {
        }
    }
}
