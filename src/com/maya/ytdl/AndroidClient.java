package com.maya.ytdl;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper;

// Fallback progresif: kalau extractor (WEB + VisionOS) tidak mengembalikan
// stream gabungan video+suara, minta langsung ke Innertube dengan client
// ANDROID. YouTube kadang tidak menyertakan format progresif di respons
// (kira-kira 2 dari 3 percobaan kosong), jadi diulang sampai 4x.
// API key di bawah adalah kunci publik Innertube yang dipakai yt-dlp /
// NewPipe (bukan kunci pribadi), jadi aman ditanam di aplikasi.
public final class AndroidClient {

    private static final String API_KEY =
            "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8";
    private static final String CLIENT_VERSION = "20.10.38";
    private static final int MAX_TRIES = 4;

    public static final class Progressive {
        public final String url;
        public final int itag;
        public final int height;
        public final String mimeType;

        public Progressive(String url, int itag, int height, String mimeType) {
            this.url = url;
            this.itag = itag;
            this.height = height;
            this.mimeType = mimeType;
        }
    }

    private AndroidClient() {
    }

    // Cari stream progresif (video+suara, itag 18/22) untuk satu video.
    // Kembalikan yang resolusinya tertinggi tapi <= maxHeight, atau null.
    public static Progressive fetchProgressive(String videoId, int maxHeight) {
        for (int attempt = 1; attempt <= MAX_TRIES; attempt++) {
            try {
                Progressive p = fetchOnce(videoId, maxHeight);
                if (p != null) {
                    return p;
                }
            } catch (Exception e) {
                // Coba lagi; kegagalan satu percobaan bukan vonis.
            }
            try {
                Thread.sleep(800L * attempt);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static Progressive fetchOnce(String videoId, int maxHeight)
            throws Exception {
        String body = "{"
                + "\"context\":{\"client\":{"
                + "\"clientName\":\"ANDROID\","
                + "\"clientVersion\":\"" + CLIENT_VERSION + "\","
                + "\"androidSdkVersion\":30,"
                + "\"deviceMake\":\"Google\","
                + "\"deviceModel\":\"Pixel 7\","
                + "\"osName\":\"Android\","
                + "\"osVersion\":\"14\","
                + "\"hl\":\"en\",\"gl\":\"US\"}},"
                + "\"videoId\":\"" + videoId + "\","
                + "\"playbackContext\":{\"contentPlaybackContext\":{"
                + "\"vis\":0,\"splay\":false,\"autoCaptionsDefaultOn\":false,"
                + "\"autonavState\":1,\"html5Preference\":13}},"
                + "\"racyCheckOk\":true,\"contentCheckOk\":true}";
        // getJsonPostResponse menerima NAMA endpoint ("player"), bukan URL
        // lengkap; query params dikirim sebagai List<String>.
        List<String> query = new ArrayList<>();
        query.add("key=" + API_KEY);
        query.add("prettyPrint=false");
        JsonObject resp = YoutubeParsingHelper.getJsonPostResponse(
                "player", query,
                body.getBytes(StandardCharsets.UTF_8),
                new Localization("en", "US"));
        JsonObject sd = resp.getObject("streamingData");
        if (sd == null) {
            return null;
        }
        JsonArray formats = sd.getArray("formats");
        if (formats == null) {
            return null;
        }
        Progressive best = null;
        Progressive bestAny = null;
        for (Object o : formats) {
            JsonObject f = (JsonObject) o;
            String url = f.getString("url");
            if (url == null || url.isEmpty()) {
                continue; // butuh URL langsung; yang cipher dilewati
            }
            int h = f.getInt("height");
            Progressive p = new Progressive(url, f.getInt("itag"), h,
                    f.getString("mimeType"));
            if (bestAny == null || h > bestAny.height) {
                bestAny = p;
            }
            if (h <= maxHeight && (best == null || h > best.height)) {
                best = p;
            }
        }
        return best != null ? best : bestAny;
    }
}
