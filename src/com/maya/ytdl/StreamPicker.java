package com.maya.ytdl;

import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.util.List;

// Logika pilih stream (murni Java, tanpa API Android) — dipisah dari
// MainActivity supaya bisa dites langsung di JVM (V4Test).
public final class StreamPicker {

    private StreamPicker() {
    }

    public static String suffixOf(MediaFormat f) {
        if (f == null) {
            return "mp4";
        }
        String s = f.getSuffix();
        return s == null || s.isEmpty() ? "mp4" : s;
    }

    public static String mimeOf(MediaFormat f, String fallback) {
        if (f != null && f.getMimeType() != null && !f.getMimeType().isEmpty()) {
            return f.getMimeType();
        }
        return fallback;
    }

    // Pilih stream video progresif (video+audio gabungan) tertinggi <= maxH.
    // Kalau tidak ada yang <= maxH, ambil progresif tertinggi apa pun.
    public static VideoStream pickVideo(List<VideoStream> list, int maxH) {
        VideoStream bestProg = null;
        VideoStream bestProgAny = null;
        for (VideoStream s : list) {
            if (s.isVideoOnly()) {
                continue;
            }
            if (bestProgAny == null || s.getHeight() > bestProgAny.getHeight()) {
                bestProgAny = s;
            }
            if (s.getHeight() <= maxH && (bestProg == null
                    || s.getHeight() > bestProg.getHeight())) {
                bestProg = s;
            }
        }
        return bestProg != null ? bestProg : bestProgAny;
    }

    // Itag AVC (H.264) di container MP4 — satu-satunya codec video yang
    // bisa digabung MediaMuxer ke MP4. VP9 adanya di WebM (242-248, dst),
    // AV1 di MP4 itu itag 394-401. Cek mime tidak bisa dipakai: NewPipe
    // mengembalikan mime "video/mp4" untuk AVC, VP9-MP4, maupun AV1.
    private static final int[] AVC_ITAGS = {160, 133, 134, 135, 136, 137, 298, 299};

    private static boolean isAvcItag(int itag) {
        for (int t : AVC_ITAGS) {
            if (t == itag) {
                return true;
            }
        }
        return false;
    }

    // Pilih video-only MP4 (avc1) tertinggi <= maxH buat digabung.
    // MediaMuxer hanya bisa gabung MP4 avc1 + AAC, jadi VP9/AV1 dilewati.
    // Untuk 1080p ini mengambil itag 137 (AVC 1080p) atau 299 (AVC 1080p60).
    public static VideoStream pickVideoOnlyMp4(List<VideoStream> list, int maxH) {
        VideoStream bestAvc = null;
        VideoStream bestAvcAny = null;
        VideoStream bestMp4 = null;
        VideoStream bestAny = null;
        for (VideoStream s : list) {
            if (!s.isVideoOnly()) {
                continue;
            }
            boolean isAvc = isAvcItag(s.getItag());
            boolean isMp4 = "mp4".equals(suffixOf(s.getFormat()));
            if (s.getHeight() <= maxH
                    && (bestAny == null || s.getHeight() > bestAny.getHeight())) {
                bestAny = s;
            }
            if (isMp4 && s.getHeight() <= maxH
                    && (bestMp4 == null || s.getHeight() > bestMp4.getHeight())) {
                bestMp4 = s;
            }
            if (isAvc) {
                if (bestAvcAny == null || s.getHeight() > bestAvcAny.getHeight()) {
                    bestAvcAny = s;
                }
                if (s.getHeight() <= maxH
                        && (bestAvc == null || s.getHeight() > bestAvc.getHeight())) {
                    bestAvc = s;
                }
            }
        }
        if (bestAvc != null) {
            return bestAvc;
        }
        if (bestAvcAny != null) {
            return bestAvcAny;
        }
        if (bestMp4 != null) {
            return bestMp4;
        }
        return bestAny;
    }

    public static AudioStream pickAudio(List<AudioStream> list, boolean preferM4a) {
        AudioStream best = null;
        AudioStream bestM4a = null;
        for (AudioStream s : list) {
            if (best == null || s.getAverageBitrate() > best.getAverageBitrate()) {
                best = s;
            }
            String suf = suffixOf(s.getFormat());
            if ("m4a".equals(suf) && (bestM4a == null
                    || s.getAverageBitrate() > bestM4a.getAverageBitrate())) {
                bestM4a = s;
            }
        }
        if (preferM4a && bestM4a != null) {
            return bestM4a;
        }
        return best;
    }

    // Audio M4A (mp4a) bitrate tertinggi, buat digabung dengan video MP4.
    public static AudioStream pickAudioM4a(List<AudioStream> list) {
        AudioStream best = null;
        for (AudioStream s : list) {
            if (!"m4a".equals(suffixOf(s.getFormat()))) {
                continue;
            }
            if (best == null || s.getAverageBitrate() > best.getAverageBitrate()) {
                best = s;
            }
        }
        return best != null ? best : pickAudio(list, true);
    }
}
