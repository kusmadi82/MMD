package com.maya.ytdl;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Deteksi + resolusi sumber selain YouTube (MMD 1.8): Facebook, X,
// halaman web umum (og:video / <video>), link HLS, dan file langsung
// apa pun (zip/apk/pdf/gambar/dll). Tanpa login, tanpa cookie akun:
// video FB/X yang privat / wajib login memang tidak bisa diambil dan
// dilaporkan jujur, tidak pernah minta password/cookie pengguna.
// Murni Java supaya bisa diuji di JVM.
public final class SourceResolver {

    public enum Kind {
        YOUTUBE, FACEBOOK, X, DAILYMOTION, TIKTOK, HLS, DIRECT_VIDEO,
        DIRECT_AUDIO, DIRECT_FILE, WEBPAGE
    }

    public static final class Result {
        public Kind kind;
        public String mediaUrl;   // URL file/stream yang diunduh
        public String title;      // judul halaman kalau ada
        public String fileName;   // nama file tujuan (dengan ekstensi)
        public String mime;
        public long sizeBytes = -1;
        public String note;       // catatan jujur buat log
        // Header ekstra wajib buat unduh media (mis. TikTok:
        // Referer halaman + cookie tamu dari fetch halaman).
        public java.util.Map<String, String> headers;
    }

    public static class ResolveException extends IOException {
        // Diagnostik panjang (mis. daftar percobaan FB): hanya buat
        // kotak log, TIDAK ditampilkan di teks status utama (v1.14).
        public final String detail;

        public ResolveException(String msg) {
            this(msg, null);
        }

        public ResolveException(String msg, String detail) {
            super(msg);
            this.detail = detail;
        }
    }

    private static final String UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    private static final String UA_MOBILE =
            "Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    // UA app buat jalur file langsung. JANGAN pakai UA Chrome palsu di
    // sini: Cloudflare (mis. SourceForge) membalas 403 challenge karena
    // sidik jari TLS tidak cocok dengan UA browser (terbukti 14 Des 2026:
    // UA Chrome/Mozilla -> 403, UA app/Dalvik -> 302 ke mirror).
    static final String UA_APP =
            "Dalvik/2.1.0 (Linux; U; Android 14) MayaMadiDownloader/1.19";

    private SourceResolver() {
    }

    // ---------- deteksi dari URL saja (tanpa jaringan) ----------

    public static Kind detect(String url) {
        String host = hostOf(url);
        String path = pathOf(url).toLowerCase(Locale.US);
        if (host.equals("youtube.com") || host.endsWith(".youtube.com")
                || host.equals("youtu.be") || host.equals("youtube-nocookie.com")
                || host.endsWith(".youtube-nocookie.com")) {
            return Kind.YOUTUBE;
        }
        if (host.equals("facebook.com") || host.endsWith(".facebook.com")
                || host.equals("fb.watch") || host.equals("fb.com")
                || host.endsWith(".fb.com")) {
            return Kind.FACEBOOK;
        }
        if (host.equals("x.com") || host.endsWith(".x.com")
                || host.equals("twitter.com") || host.endsWith(".twitter.com")
                || host.equals("t.co")) {
            return Kind.X;
        }
        if (host.equals("tiktok.com") || host.endsWith(".tiktok.com")) {
            return Kind.TIKTOK;
        }
        if (host.equals("dailymotion.com")
                || host.endsWith(".dailymotion.com")
                || host.equals("dai.ly")) {
            return Kind.DAILYMOTION;
        }
        if (isDriveHost(host)) {
            return Kind.DIRECT_FILE;
        }
        if (path.endsWith(".m3u8")) {
            return Kind.HLS;
        }
        // Ekstensi file dikenal di segmen mana pun, bukan cuma ujung:
        // pola SourceForge ".../file.iso/download" harus jalur file,
        // bukan halaman web (bug 14 Des 2026).
        String segExt = fileExtInPath(path);
        if (segExt != null) {
            if (isVideoExt(segExt)) {
                return Kind.DIRECT_VIDEO;
            }
            if (isAudioExt(segExt)) {
                return Kind.DIRECT_AUDIO;
            }
            return Kind.DIRECT_FILE;
        }
        String ext = extensionOf(path);
        if (isVideoExt(ext)) {
            return Kind.DIRECT_VIDEO;
        }
        if (isAudioExt(ext)) {
            return Kind.DIRECT_AUDIO;
        }
        if (!ext.isEmpty() && !ext.equals("html") && !ext.equals("htm")
                && !ext.equals("php") && !ext.equals("asp")
                && !ext.equals("aspx") && !ext.equals("jsp")) {
            return Kind.DIRECT_FILE;
        }
        return Kind.WEBPAGE;
    }

    public static String kindLabel(Kind k) {
        switch (k) {
            case YOUTUBE: return "YouTube";
            case FACEBOOK: return "Facebook";
            case X: return "X (Twitter)";
            case DAILYMOTION: return "Dailymotion";
            case TIKTOK: return "TikTok";
            case HLS: return "Stream HLS";
            case DIRECT_VIDEO: return "Video langsung";
            case DIRECT_AUDIO: return "Audio langsung";
            case DIRECT_FILE: return "File langsung";
            default: return "Halaman web";
        }
    }

    // ---------- resolusi penuh (jaringan) ----------

    // maxHeight: 1080/720/360 buat pilihan kualitas; 0 = terbaik.
    public static Result resolve(String url, int maxHeight)
            throws IOException {
        Kind kind = detect(url);
        switch (kind) {
            case FACEBOOK:
                return resolveFacebook(url, maxHeight);
            case X:
                return resolveX(url, maxHeight);
            case DAILYMOTION:
                return resolveDailymotion(url, maxHeight);
            case TIKTOK:
                return resolveTikTok(url, maxHeight);
            case HLS: {
                Result r = new Result();
                r.kind = Kind.HLS;
                r.mediaUrl = url;
                r.fileName = baseNameFromUrl(url, "stream") + ".mp4";
                r.mime = "video/mp4";
                return r;
            }
            case DIRECT_VIDEO:
            case DIRECT_AUDIO:
            case DIRECT_FILE:
                return resolveDirect(url, kind);
            case WEBPAGE:
                return resolveWebpage(url, maxHeight);
            default:
                throw new ResolveException("Sumber YouTube ditangani jalur lain.");
        }
    }

    // Probe ringan buat UI: nama + ukuran file langsung (HEAD).
    // Mengembalikan null kalau bukan file langsung / probe gagal.
    public static Result probeDirect(String url) {
        try {
            Kind k = detect(url);
            if (k == Kind.YOUTUBE || k == Kind.FACEBOOK || k == Kind.X
                    || k == Kind.DAILYMOTION || k == Kind.TIKTOK) {
                return null;
            }
            Result r = resolveDirect(url, k == Kind.WEBPAGE
                    ? Kind.DIRECT_FILE : k);
            if (r.mime != null && r.mime.startsWith("text/html")) {
                return null;
            }
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- Dailymotion ----------

    // Metadata player publik (tanpa login): JSON berisi title +
    // qualities; tiap kualitas URL m3u8 (biasanya cuma "auto" =
    // master playlist, pilihan tinggi varian diurus HlsDownloader).
    // Diverifikasi 14 Des 2026 lawan video xc38rjm: metadata 200
    // UA mobile/desktop/app. URL manifest bertanda tangan (sec=)
    // terikat IP peminta metadata — di HP satu IP jadi aman; dari
    // jaringan yang IP-nya berputar manifest membalas 403 E005.
    private static Result resolveDailymotion(String url, int maxHeight)
            throws IOException {
        String id = dailymotionId(url);
        if (id == null) {
            throw new ResolveException(
                    "Link Dailymotion ini tidak ada ID videonya. "
                    + "Salin link dari tombol Share di videonya.");
        }
        String api = "https://www.dailymotion.com/player/metadata/video/"
                + id;
        String json;
        try {
            json = fetchText(api, UA_MOBILE, 2 * 1024 * 1024);
        } catch (IOException e) {
            throw new ResolveException(
                    "Info video Dailymotion tidak bisa diambil ("
                    + e.getMessage() + "). Videonya mungkin privat, "
                    + "dibatasi wilayah, atau sudah dihapus.");
        }
        String err = jsonStringField(json, "message");
        if (json.contains("\"error\"") && err != null && !err.isEmpty()
                && !json.contains("\"qualities\"")) {
            throw new ResolveException(
                    "Dailymotion menolak video ini: " + err);
        }
        if (json.contains("\"private\":true")
                || json.contains("\"is_password_protected\":true")) {
            throw new ResolveException(
                    "Video Dailymotion ini privat / berpassword, "
                    + "tidak bisa diunduh tanpa login.");
        }
        String title = jsonStringField(json, "title");
        // Kualitas numerik kalau ada: terbaik <= pilihan, kalau semua
        // di atas pilihan ambil yang terkecil. "auto" = master.
        String autoUrl = null;
        String bestUrl = null;
        int bestH = -1;
        String smallestUrl = null;
        int smallestH = Integer.MAX_VALUE;
        Matcher qm = Pattern.compile(
                "\"(\\d+|auto)\"\\s*:\\s*\\[\\{[^}]*?\"url\"\\s*:\\s*"
                + "\"([^\"]+)\"").matcher(json);
        while (qm.find()) {
            String key = qm.group(1);
            String qUrl = unescapeJson(qm.group(2));
            if (!qUrl.startsWith("http")) {
                continue;
            }
            if (key.equals("auto")) {
                autoUrl = qUrl;
                continue;
            }
            int h = Integer.parseInt(key);
            if (h < smallestH) {
                smallestH = h;
                smallestUrl = qUrl;
            }
            if ((maxHeight <= 0 || h <= maxHeight) && h > bestH) {
                bestH = h;
                bestUrl = qUrl;
            }
        }
        String media = bestUrl != null ? bestUrl
                : autoUrl != null ? autoUrl : smallestUrl;
        if (media == null) {
            throw new ResolveException(
                    "Video Dailymotion ini tidak menyediakan stream "
                    + "yang bisa diunduh (mungkin dibatasi wilayah / "
                    + "wajib login).");
        }
        Result r = new Result();
        r.kind = Kind.DAILYMOTION;
        r.mediaUrl = media;
        r.title = title;
        r.fileName = sanitizeFileName(
                title != null && !title.isEmpty() ? title
                        : "dailymotion-" + id) + ".mp4";
        r.mime = "video/mp4";
        r.note = "Dailymotion via metadata player ("
                + (bestUrl != null ? "kualitas " + bestH + "p"
                        : autoUrl != null
                                ? "master HLS, varian dipilih sesuai Format"
                                : "kualitas " + smallestH + "p")
                + ")";
        return r;
    }

    private static String dailymotionId(String url) {
        String host = hostOf(url);
        String path = pathOf(url);
        Matcher m;
        if (host.equals("dai.ly")) {
            m = Pattern.compile("^/([A-Za-z0-9]+)").matcher(path);
        } else {
            m = Pattern.compile("/video/([A-Za-z0-9]+)").matcher(path);
        }
        return m.find() ? m.group(1) : null;
    }

    private static String jsonStringField(String json, String field) {
        Matcher m = Pattern.compile(
                "\"" + Pattern.quote(field)
                + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        return m.find() ? unescapeJson(m.group(1)).trim() : null;
    }


    // ---------- TikTok ----------

    // Halaman video publik (tanpa login): HTML berisi JSON rehydration
    // dengan playAddr (stream putar, TANPA watermark) dan downloadAddr
    // (ada watermark TikTok). Diverifikasi 16 Des 2026 lawan video
    // publik @official_nct/7707987665974562068: halaman 200 UA mobile,
    // playAddr terunduh penuh 720x1280 dan frame-nya bersih,
    // downloadAddr frame-nya ber-watermark. URL media CDN membalas
    // 403 kalau tanpa cookie tamu dari fetch halaman + Referer URL
    // halaman videonya; dengan keduanya Range dibalas 206. Cookie di
    // sini cookie tamu yang dikasih server saat fetch halaman publik,
    // BUKAN cookie akun pengguna. Link pendek vt/vm.tiktok.com
    // redirect ke URL kanonis @user/video/ID, diikuti fetch.
    private static Result resolveTikTok(String url, int maxHeight)
            throws IOException {
        FetchedPage page;
        try {
            page = fetchPage(url, UA_MOBILE, 3 * 1024 * 1024);
        } catch (IOException e) {
            throw new ResolveException(
                    "Halaman TikTok tidak bisa diambil ("
                    + e.getMessage() + "). Videonya mungkin privat, "
                    + "dibatasi wilayah, atau sudah dihapus.");
        }
        String html = page.body;
        String play = jsonStringField(html, "playAddr");
        String download = jsonStringField(html, "downloadAddr");
        String media = play != null && play.startsWith("http") ? play
                : download != null && download.startsWith("http")
                        ? download : null;
        if (media == null) {
            throw new ResolveException(
                    "Video TikTok ini tidak menyediakan stream publik "
                    + "(mungkin privat, wajib login, dibatasi wilayah, "
                    + "atau link-nya bukan link video). App tidak minta "
                    + "password/cookie akun.");
        }
        String desc = jsonStringField(html, "desc");
        String author = jsonStringField(html, "uniqueId");
        String title = desc != null && !desc.isEmpty() ? desc
                : author != null ? "TikTok @" + author : "TikTok";
        Result r = new Result();
        r.kind = Kind.TIKTOK;
        r.mediaUrl = media;
        r.title = title;
        r.fileName = sanitizeFileName(title) + ".mp4";
        r.mime = "video/mp4";
        r.headers = new java.util.LinkedHashMap<>();
        r.headers.put("Referer", page.finalUrl);
        r.headers.put("User-Agent", UA_MOBILE);
        if (!page.cookies.isEmpty()) {
            r.headers.put("Cookie", cookieHeader(page.cookies));
        }
        r.note = "TikTok via halaman publik ("
                + (media == play
                        ? "playAddr, tanpa watermark"
                        : "downloadAddr, ber-watermark")
                + ")";
        return r;
    }

    // ---------- Facebook ----------

    // Temuan 14 Des 2026 (link share/v Madi kena HTTP 400 di v1.12,
    // direproduksi dari VM): UA Chrome desktop/mobile membuat
    // facebook.com membalas HTTP 400 (halaman error 1,5-3,6 KB) buat
    // link reel/share, sedangkan UA app/Dalvik dibalas 200 dan HTML-nya
    // berisi playable_url (key JS TANPA tanda kutip) + og:video ke CDN
    // fbcdn. Jadi jalur FB TIDAK boleh mulai dari UA Chrome. Urutan
    // coba: URL asli UA app -> kanonis reel/watch UA app -> URL asli
    // UA app polos (buat mengikuti redirect share/fb.watch sampai ID
    // ketemu) -> m.facebook UA app -> UA desktop terakhir. Tiap
    // percobaan dicatat (status, URL akhir, pola ketemu) buat log.
    private static final String UA_APP_PLAIN = "MayaMadiDownloader/1.19";

    private static final class FbPage {
        int status = -1;
        String finalUrl = "";
        String body = "";
        String error = "";
    }

    private static Result resolveFacebook(String url, int maxHeight)
            throws IOException {
        List<String> diag = new ArrayList<>();
        List<String[]> attempts = new ArrayList<>(); // {url, ua, label}
        java.util.Set<String> seen = new java.util.HashSet<>();
        addFbAttempt(attempts, seen, url, UA_APP, "asli/app");
        String id = extractFbVideoId(url);
        if (id != null) {
            addFbAttempt(attempts, seen,
                    "https://www.facebook.com/reel/" + id + "/",
                    UA_APP, "reel/app");
            addFbAttempt(attempts, seen,
                    "https://www.facebook.com/watch/?v=" + id,
                    UA_APP, "watch/app");
        }
        // Share/fb.watch tanpa ID: UA app polos mengikuti redirect
        // sampai URL kanonis (reel/videos) kelihatan, lalu ID-nya
        // dicoba lagi pakai UA app di bawah.
        addFbAttempt(attempts, seen, url, UA_APP_PLAIN, "asli/app-polos");
        if (id != null) {
            addFbAttempt(attempts, seen,
                    "https://m.facebook.com/reel/" + id + "/",
                    UA_APP, "m-reel/app");
        }
        addFbAttempt(attempts, seen, url, UA_DESKTOP, "asli/desktop");

        String title = null;
        for (int i = 0; i < attempts.size(); i++) {
            String[] a = attempts.get(i);
            FbPage page = fetchFbPage(a[0], a[1]);
            String found = fbPatternsFound(page.body);
            diag.add(a[2] + " HTTP " + page.status
                    + " -> " + shortFbUrl(page.finalUrl)
                    + " (" + page.body.length() + " char"
                    + (found.isEmpty() ? ", pola: -" : ", pola: " + found)
                    + (page.error.isEmpty() ? "" : ", " + page.error)
                    + ")");
            if (title == null) {
                title = fbTitle(page.body);
            }
            // ID baru dari redirect share/fb.watch: antrekan kanonisnya.
            String newId = extractFbVideoId(page.finalUrl);
            if (newId != null && !newId.equals(id)) {
                id = newId;
                List<String[]> extra = new ArrayList<>();
                addFbAttempt(extra, seen,
                        "https://www.facebook.com/reel/" + id + "/",
                        UA_APP, "reel/app");
                addFbAttempt(extra, seen,
                        "https://www.facebook.com/watch/?v=" + id,
                        UA_APP, "watch/app");
                addFbAttempt(extra, seen,
                        "https://m.facebook.com/reel/" + id + "/",
                        UA_APP, "m-reel/app");
                attempts.addAll(i + 1, extra);
            }
            if (page.status < 200 || page.status >= 400
                    || page.body.isEmpty()) {
                continue;
            }
            String[] media = pickFbMedia(page.body, maxHeight);
            if (media != null) {
                Result r = new Result();
                r.kind = Kind.FACEBOOK;
                r.mediaUrl = media[0];
                r.title = title != null ? title : fbTitle(page.body);
                r.fileName = safeBase(r.title, "facebook-video") + ".mp4";
                r.mime = "video/mp4";
                r.note = "Facebook " + media[1] + " via " + media[2]
                        + " [" + a[2] + " HTTP " + page.status + "]\n"
                        + "FB percobaan: " + joinDiag(diag);
                return r;
            }
        }
        // v1.14: status utama ringkas saja; daftar percobaan panjang
        // masuk detail -> kotak log. Bukti 14 Des 21:10 di HP Madi:
        // pesan + diagnostik ditumpahkan ke status sampai memenuhi
        // layar. Halaman reel itu sendiri shell logged-out tanpa
        // media sama sekali (inventarisasi VM: judul "Facebook",
        // tanpa og:video/playable_url, fbcdn cuma static js/css) —
        // bukan manifest DASH yang kelewat parser.
        throw new ResolveException(
                "Video Facebook tidak bisa diunduh tanpa login "
                + "(privat / wajib login / dibatasi wilayah). "
                + "Detail percobaan ada di log di bawah.",
                "FB percobaan: " + joinDiag(diag));
    }

    private static void addFbAttempt(List<String[]> attempts,
                                     java.util.Set<String> seen,
                                     String url, String ua, String label) {
        if (seen.add(url + "\n" + ua)) {
            attempts.add(new String[]{url, ua, label});
        }
    }

    private static String joinDiag(List<String> diag) {
        StringBuilder sb = new StringBuilder();
        for (String d : diag) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(d);
        }
        return sb.toString();
    }

    private static String shortFbUrl(String url) {
        if (url == null || url.isEmpty()) {
            return "-";
        }
        String u = url.replace("https://www.facebook.com", "fb")
                .replace("https://m.facebook.com", "m.fb")
                .replace("https://web.facebook.com", "web.fb");
        int q = u.indexOf('?');
        // Query watch/?v=ID penting; query tracking lain dibuang.
        if (q >= 0 && !u.contains("v=")) {
            u = u.substring(0, q);
        } else if (u.length() > 90) {
            u = u.substring(0, 90) + "...";
        }
        return u;
    }

    // ID video dari reel/videos/watch/video.php/posts; null buat
    // share/v, share/r, fb.watch (ID baru kelihatan sesudah redirect).
    static String extractFbVideoId(String url) {
        if (url == null) {
            return null;
        }
        String[] patterns = {
                "/reel/(\\d+)", "/videos/(?:[^/]+/)?(\\d+)",
                "[?&]v=(\\d+)", "/video\\.php\\?v=(\\d+)",
                "/watch/\\?v=(\\d+)"};
        for (String pat : patterns) {
            Matcher m = Pattern.compile(pat).matcher(url);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    private static String fbPatternsFound(String body) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        String[] keys = {"playable_url_quality_hd", "playable_url",
                "browser_native_hd_url", "browser_native_sd_url",
                "og:video", "hd_src", "sd_src"};
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            if (body.contains(k)) {
                if (sb.length() > 0) {
                    sb.append("+");
                }
                sb.append(k);
            }
        }
        return sb.toString();
    }

    // Pilih media: {url, kualitas, pola}. Key FB bisa berformat JSON
    // ("playable_url":"...") atau JS polos (playable_url:"...").
    private static String[] pickFbMedia(String body, int maxHeight) {
        String[] hdKeys = {"browser_native_hd_url",
                "playable_url_quality_hd", "hd_src", "hdSrc"};
        String[] sdKeys = {"browser_native_sd_url", "playable_url",
                "sd_src", "sdSrc"};
        boolean wantHd = maxHeight == 0 || maxHeight >= 720;
        String[][] order = wantHd
                ? new String[][]{hdKeys, sdKeys}
                : new String[][]{sdKeys, hdKeys};
        String[] quals = wantHd
                ? new String[]{"HD", "SD"} : new String[]{"SD", "HD"};
        for (int i = 0; i < order.length; i++) {
            for (String key : order[i]) {
                String v = fbKeyValue(body, key);
                if (v != null) {
                    return new String[]{v, quals[i], key};
                }
            }
        }
        String[] ogKeys = {"og:video:secure_url", "og:video:url",
                "og:video"};
        for (String key : ogKeys) {
            String v = metaContent(body, key);
            if (v != null && isFbMediaUrl(v)) {
                return new String[]{unescapeUrl(v), "", key};
            }
        }
        // Jalan terakhir: URL mp4 fbcdn tertanam apa adanya.
        Matcher m = Pattern.compile(
                "https:(?:\\\\/\\\\/|//)[^\"'\\\\ ]*fbcdn\\.net[^\"'\\\\ ]*"
                + "\\.mp4[^\"'\\\\ ]*").matcher(body);
        if (m.find()) {
            String v = unescapeUrl(m.group(0).replace("\\/", "/"));
            if (isFbMediaUrl(v)) {
                return new String[]{v, "", "fbcdn-mp4"};
            }
        }
        return null;
    }

    private static boolean isFbMediaUrl(String v) {
        if (v == null) {
            return false;
        }
        String low = v.toLowerCase(Locale.US);
        return low.startsWith("http")
                && (low.contains("fbcdn.net") || low.contains(".mp4"));
    }

    // Nilai string buat key FB, format JSON maupun JS polos, termasuk
    // yang ter-escape ganda (\"key\":\"https:\\/\\/...\").
    private static String fbKeyValue(String body, String key) {
        Pattern p = Pattern.compile(
                "\\\\?\"?" + Pattern.quote(key) + "(?![A-Za-z0-9_])"
                + "\\\\?\"?\\s*[:=]\\s*\\\\?\"((?:[^\"\\\\]|\\\\.)*)\\\\?\"");
        Matcher m = p.matcher(body);
        while (m.find()) {
            String v = unescapeUrl(m.group(1).replace("\\/", "/"));
            if (isFbMediaUrl(v)) {
                return v;
            }
        }
        return null;
    }

    private static String fbTitle(String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        String t = metaContent(body, "og:title");
        if (t == null) {
            Matcher tm = Pattern.compile("(?is)<title[^>]*>(.*?)</title>")
                    .matcher(body);
            if (tm.find()) {
                t = htmlUnescape(tm.group(1).trim());
            }
        }
        if (t == null) {
            return null;
        }
        t = t.replaceAll("\\s*[|\\-]\\s*Facebook\\s*$", "").trim();
        if (t.isEmpty() || t.equalsIgnoreCase("Facebook")
                || t.equalsIgnoreCase("Error")
                || t.equalsIgnoreCase("Error Facebook")) {
            return null;
        }
        return t;
    }

    // Fetch halaman FB: ikuti redirect manual (share/fb.watch),
    // teruskan cookie sederhana, TIDAK melempar buat status >= 400
    // supaya percobaan berikutnya + diagnostik tetap jalan.
    private static FbPage fetchFbPage(String url, String ua) {
        FbPage page = new FbPage();
        String cur = url;
        java.util.Map<String, String> cookies =
                new java.util.LinkedHashMap<>();
        try {
            for (int hop = 0; hop <= 8; hop++) {
                HttpURLConnection c =
                        (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                applyBrowserHeaders(c, ua);
                if (!cookies.isEmpty()) {
                    c.setRequestProperty("Cookie", cookieHeader(cookies));
                }
                int code = c.getResponseCode();
                page.status = code;
                page.finalUrl = cur;
                collectCookies(c, cookies);
                if (code == 301 || code == 302 || code == 303
                        || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    if (loc == null || loc.isEmpty()) {
                        page.error = "redirect tanpa Location";
                        return page;
                    }
                    cur = resolveRelative(cur, loc);
                    page.finalUrl = cur;
                    continue;
                }
                InputStream in = code >= 400
                        ? c.getErrorStream() : c.getInputStream();
                if (in != null) {
                    try (InputStream bodyIn = in) {
                        ByteArrayOutputStream out =
                                new ByteArrayOutputStream();
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = bodyIn.read(buf)) != -1) {
                            out.write(buf, 0, n);
                            if (out.size() >= 4 * 1024 * 1024) {
                                break;
                            }
                        }
                        page.body = out.toString("UTF-8");
                    }
                }
                c.disconnect();
                return page;
            }
            page.error = "terlalu banyak redirect";
        } catch (IOException e) {
            page.error = e.getClass().getSimpleName() + ": "
                    + String.valueOf(e.getMessage());
        }
        return page;
    }

    // ---------- X / Twitter ----------

    private static final Pattern X_STATUS =
            Pattern.compile("/status(?:es)?/(\\d+)");

    private static Result resolveX(String url, int maxHeight)
            throws IOException {
        String finalUrl = url;
        if (hostOf(url).equals("t.co")) {
            finalUrl = followRedirects(url);
        }
        Matcher m = X_STATUS.matcher(finalUrl);
        if (!m.find()) {
            throw new ResolveException(
                    "Link X tidak mengandung ID status video. "
                    + "Tempel link postingan yang ada videonya.");
        }
        String id = m.group(1);
        String user = "i";
        Matcher um = Pattern.compile("x\\.com/([^/]+)/status")
                .matcher(finalUrl);
        if (um.find()) {
            user = um.group(1);
        } else {
            um = Pattern.compile("twitter\\.com/([^/]+)/status")
                    .matcher(finalUrl);
            if (um.find()) {
                user = um.group(1);
            }
        }
        // Tanpa login: syndication resmi X dulu, lalu API publik
        // fxtwitter/vxtwitter sebagai cadangan.
        String[] apis = {
                "https://cdn.syndication.twimg.com/tweet-result?id=" + id
                        + "&lang=en&token=" + syndicationToken(id),
                "https://api.fxtwitter.com/" + user + "/status/" + id,
                "https://api.vxtwitter.com/" + user + "/status/" + id,
                "https://api.fxtwitter.com/status/" + id
        };
        IOException last = null;
        for (String api : apis) {
            try {
                String json = fetchText(api, UA_DESKTOP, 2 * 1024 * 1024);
                Result r = parseXJson(json, maxHeight);
                if (r != null) {
                    return r;
                }
            } catch (IOException e) {
                last = e;
            }
        }
        throw new ResolveException(
                "Video X tidak ketemu lewat API publik. Kemungkinan "
                + "postingan privat / akun terkunci / bukan video — "
                + "tanpa login memang tidak bisa diunduh."
                + (last != null ? " (" + last.getMessage() + ")" : ""));
    }

    // Token syndication: ((id / 1e15) * PI) dalam base36, buang "0"/".".
    private static String syndicationToken(String id) {
        double v = (Double.parseDouble(id) / 1e15) * Math.PI;
        String digits = "0123456789abcdefghijklmnopqrstuvwxyz";
        StringBuilder sb = new StringBuilder();
        sb.append((long) v);
        double frac = v - Math.floor(v);
        if (frac > 0) {
            sb.append('.');
            for (int i = 0; i < 20 && frac > 0; i++) {
                frac *= 36;
                int d = (int) frac;
                sb.append(digits.charAt(d));
                frac -= d;
            }
        }
        return sb.toString().replace("0", "").replace(".", "");
    }

    private static Result parseXJson(String json, int maxHeight) {
        // Kumpulkan semua varian MP4 video.twimg.com + bitrate/ukuran.
        Pattern p = Pattern.compile(
                "\"url\"\\s*:\\s*\"(https://video\\.twimg\\.com/[^\"]+\\.mp4[^\"]*)\"");
        Matcher m = p.matcher(json);
        List<String[]> variants = new ArrayList<>(); // {url, height}
        while (m.find()) {
            String u = unescapeUrl(m.group(1));
            int h = 0;
            Matcher hm = Pattern.compile("/(\\d+)x(\\d+)/").matcher(u);
            if (hm.find()) {
                h = Math.min(Integer.parseInt(hm.group(1)),
                        Integer.parseInt(hm.group(2)));
            }
            variants.add(new String[]{u, String.valueOf(h)});
        }
        if (variants.isEmpty()) {
            return null;
        }
        // Pilih tertinggi yang tidak melebihi maxHeight (kalau ada).
        String[] best = null;
        for (String[] v : variants) {
            int h = Integer.parseInt(v[1]);
            if (maxHeight > 0 && h > maxHeight) {
                continue;
            }
            if (best == null || h > Integer.parseInt(best[1])) {
                best = v;
            }
        }
        if (best == null) {
            best = variants.get(0);
            for (String[] v : variants) {
                if (Integer.parseInt(v[1]) < Integer.parseInt(best[1])) {
                    best = v;
                }
            }
        }
        Result r = new Result();
        r.kind = Kind.X;
        r.mediaUrl = best[0];
        r.title = jsonString(json, "text");
        if (r.title != null) {
            r.title = r.title.replaceAll("https?://\\S+", "").trim();
        }
        if (r.title != null && r.title.length() > 80) {
            r.title = r.title.substring(0, 80);
        }
        r.fileName = safeBase(r.title, "x-video") + ".mp4";
        r.mime = "video/mp4";
        int h = Integer.parseInt(best[1]);
        r.note = "X" + (h > 0 ? " " + h + "p" : "");
        return r;
    }

    // ---------- halaman web umum ----------

    private static Result resolveWebpage(String url, int maxHeight)
            throws IOException {
        // Mungkin URL tanpa ekstensi tapi isinya file: cek header dulu.
        Result direct = null;
        try {
            direct = resolveDirect(url, Kind.DIRECT_FILE);
        } catch (IOException ignored) {
        }
        if (direct != null && direct.mime != null
                && !direct.mime.startsWith("text/html")
                && !direct.mime.startsWith("application/xhtml")) {
            if (direct.mime.contains("mpegurl")
                    || direct.mediaUrl.toLowerCase(Locale.US)
                            .contains(".m3u8")) {
                direct.kind = Kind.HLS;
            } else if (direct.mime.startsWith("video/")) {
                direct.kind = Kind.DIRECT_VIDEO;
            } else if (direct.mime.startsWith("audio/")) {
                direct.kind = Kind.DIRECT_AUDIO;
            }
            return direct;
        }
        String html = fetchText(url, UA_DESKTOP, 3 * 1024 * 1024);
        String title = metaContent(html, "og:title");
        if (title == null) {
            Matcher tm = Pattern.compile("(?is)<title[^>]*>(.*?)</title>")
                    .matcher(html);
            if (tm.find()) {
                title = htmlUnescape(tm.group(1).trim());
            }
        }
        String media = metaContent(html, "og:video:secure_url");
        if (media == null) {
            media = metaContent(html, "og:video:url");
        }
        if (media == null) {
            media = metaContent(html, "og:video");
        }
        if (media == null) {
            media = metaContent(html, "twitter:player:stream");
        }
        if (media == null) {
            Matcher vm = Pattern.compile(
                    "(?is)<(?:video|source)[^>]+src\\s*=\\s*[\"']([^\"']+)[\"']")
                    .matcher(html);
            if (vm.find()) {
                media = vm.group(1);
            }
        }
        if (media == null) {
            // Link .m3u8 / .mp4 tertanam di JSON halaman.
            Matcher jm = Pattern.compile(
                    "(https?://[^\"'\\\\ ]+\\.(?:m3u8|mp4)(?:\\?[^\"'\\\\ ]*)?)")
                    .matcher(html.replace("\\/", "/"));
            if (jm.find()) {
                media = jm.group(1);
            }
        }
        if (media == null) {
            throw new ResolveException(
                    "Di halaman ini tidak ketemu video atau file yang "
                    + "bisa diunduh. Kalau videonya dimuat pakai "
                    + "JavaScript/player khusus, app ini belum bisa "
                    + "mengambilnya.");
        }
        media = resolveRelative(url, htmlUnescape(media.trim()));
        Result r = new Result();
        String low = media.toLowerCase(Locale.US);
        r.kind = low.contains(".m3u8") ? Kind.HLS : Kind.DIRECT_VIDEO;
        r.mediaUrl = media;
        r.title = title;
        String ext = extensionOf(pathOf(media).toLowerCase(Locale.US));
        r.fileName = safeBase(title, "video")
                + "." + (ext.isEmpty() || ext.equals("m3u8") ? "mp4" : ext);
        r.mime = r.kind == Kind.HLS ? "video/mp4" : mimeForExt(ext, "video/mp4");
        r.note = "dari halaman web";
        return r;
    }

    // ---------- Google Drive (MMD 1.18) ----------

    static boolean isDriveHost(String host) {
        return host.equals("drive.google.com")
                || host.equals("drive.usercontent.google.com")
                || host.equals("docs.google.com");
    }

    // Ambil file ID dari semua bentuk link Drive:
    // /file/d/ID/view, /open?id=ID, /uc?id=ID, /download?id=ID.
    public static String driveFileId(String url) {
        if (url == null || !isDriveHost(hostOf(url))) {
            return null;
        }
        Matcher m = Pattern.compile("/file/d/([A-Za-z0-9_-]+)")
                .matcher(url);
        if (m.find()) {
            return m.group(1);
        }
        m = Pattern.compile("[?&]id=([A-Za-z0-9_-]+)").matcher(url);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    // URL dasar download Drive. Buat file besar URL ini membalas
    // halaman peringatan virus-scan (HTML ~2,5 KB), BUKAN file-nya:
    // form "Download anyway" di halaman itu berisi hidden field
    // id/export/authuser/confirm=t/uuid, dan hanya URL hasil form
    // itu (dengan uuid) yang dibalas 206 + Content-Disposition
    // attachment + Content-Range total. confirm=t sendirian tanpa
    // uuid tetap dibalas halaman HTML (bug 1.18, 18 Des 2026:
    // ke-probe jadi file "download" 2 KB lalu loop Range).
    // Hanya file yang dishare publik / siapa saja yang punya link;
    // file privat tetap butuh login dan akan gagal jujur.
    public static String driveDownloadUrl(String url) {
        String id = driveFileId(url);
        if (id == null) {
            return null;
        }
        return "https://drive.usercontent.google.com/download?id="
                + id + "&export=download&authuser=0";
    }

    // Halaman quota Drive: file terlalu sering diunduh, Google
    // menolak sementara (bisa sampai 24 jam). Ini bukan error yang
    // bisa di-retry detik itu juga; laporkan jujur dan berhenti.
    public static boolean isDriveQuotaPage(String html) {
        // Inggris + Indonesia (halaman quota ID = 2079 byte,
        // persis yang ke-probe di HP Madi 18 Des 2026).
        return html != null
                && (html.contains("Quota exceeded")
                    || html.contains("Too many users have viewed"
                            + " or downloaded this file")
                    || html.contains("Kuota melebihi batas")
                    || html.contains("terlalu banyak pengguna yang"
                            + " telah melihat atau mendownload"));
    }

    public static final String DRIVE_QUOTA_MSG =
            "Google Drive lagi quota exceeded buat file ini "
            + "(terlalu banyak yang download). Coba lagi nanti, "
            + "bisa sampai 24 jam. Progres resume aman, "
            + "tidak mulai dari nol.";

    // Parse form "Download anyway" halaman peringatan virus-scan
    // jadi URL download asli (action + semua hidden field, termasuk
    // uuid). Null kalau halaman itu bukan halaman peringatan.
    public static String parseDriveWarningForm(String html) {
        if (html == null) {
            return null;
        }
        Matcher fm = Pattern.compile(
                "(?is)<form[^>]*id=\"download-form\"[^>]*>"
                + "(.*?)</form>").matcher(html);
        String formTag = null;
        String formBody = null;
        if (fm.find()) {
            String whole = fm.group(0);
            formTag = whole.substring(0, whole.indexOf('>') + 1);
            formBody = fm.group(1);
        } else {
            // Fallback: uuid di mana pun di halaman.
            Matcher um = Pattern.compile(
                    "name=\"uuid\"\\s+value=\"([^\"]+)\"")
                    .matcher(html);
            Matcher im = Pattern.compile(
                    "name=\"id\"\\s+value=\"([A-Za-z0-9_-]+)\"")
                    .matcher(html);
            if (um.find() && im.find()) {
                return "https://drive.usercontent.google.com"
                        + "/download?id=" + im.group(1)
                        + "&export=download&authuser=0&confirm=t&uuid="
                        + um.group(1);
            }
            return null;
        }
        String action = attrValue(formTag, "action");
        if (action == null || action.isEmpty()) {
            action = "https://drive.usercontent.google.com/download";
        }
        StringBuilder q = new StringBuilder();
        Matcher im = Pattern.compile("(?is)<input[^>]*>").matcher(formBody);
        while (im.find()) {
            String tag = im.group(0);
            String type = attrValue(tag, "type");
            if (type != null && !type.equalsIgnoreCase("hidden")) {
                continue;
            }
            String name = attrValue(tag, "name");
            String value = attrValue(tag, "value");
            if (name == null || value == null) {
                continue;
            }
            if (q.length() > 0) {
                q.append('&');
            }
            try {
                q.append(java.net.URLEncoder.encode(name, "UTF-8"))
                        .append('=')
                        .append(java.net.URLEncoder.encode(
                                htmlUnescape(value), "UTF-8"));
            } catch (Exception e) {
                q.append(name).append('=').append(value);
            }
        }
        if (q.length() == 0
                || q.toString().indexOf("uuid=") < 0) {
            return null;
        }
        return htmlUnescape(action)
                + (action.contains("?") ? "&" : "?") + q.toString();
    }

    private static String attrValue(String tag, String attr) {
        Matcher m = Pattern.compile(
                "(?i)" + attr + "\\s*=\\s*\"([^\"]*)\"")
                .matcher(tag);
        if (m.find()) {
            return m.group(1);
        }
        m = Pattern.compile(
                "(?i)" + attr + "\\s*=\\s*'([^']*)'").matcher(tag);
        return m.find() ? m.group(1) : null;
    }

    // Nama file dari halaman peringatan (uc-name-size), buat
    // cadangan kalau Content-Disposition tidak ada.
    public static String driveNameFromWarning(String html) {
        if (html == null) {
            return null;
        }
        Matcher m = Pattern.compile(
                "(?is)uc-name-size[^>]*>\\s*<a[^>]*>([^<]+)</a>")
                .matcher(html);
        return m.find() ? sanitizeFileName(htmlUnescape(
                m.group(1).trim())) : null;
    }

    static String readBodyLimited(HttpURLConnection c, int maxBytes)
            throws IOException {
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() >= maxBytes) {
                    break;
                }
            }
            return out.toString("UTF-8");
        }
    }

    static boolean isHtml(HttpURLConnection c) {
        String ct = c.getContentType();
        return ct != null && ct.toLowerCase(Locale.US)
                .startsWith("text/html");
    }

    // ---------- file langsung ----------

    private static Result resolveDirect(String url, Kind kind)
            throws IOException {
        url = rewriteSourceForge(url);
        String drive = driveDownloadUrl(url);
        boolean isDrive = drive != null;
        if (isDrive) {
            url = drive;
        }
        // Drive: HEAD membalas halaman HTML kosong, jadi probe
        // langsung GET 1 byte. File besar: balasan pertama halaman
        // peringatan virus-scan (HTML kecil) -> parse form-nya,
        // ambil URL uuid, probe lagi sampai 206 + attachment +
        // ukuran nyata. Halaman quota -> berhenti jujur, JANGAN
        // mulai download segmen dari halaman HTML.
        HttpURLConnection c = null;
        int code = -1;
        String driveCookie = null;
        String driveName = null;
        if (isDrive) {
            for (int hop = 0; hop <= 3; hop++) {
                c = openFollowing(url, "GET", "bytes=0-0");
                code = c.getResponseCode();
                if (code == 200 && isHtml(c)) {
                    String body = readBodyLimited(c, 65536);
                    c.disconnect();
                    c = null;
                    if (isDriveQuotaPage(body)) {
                        throw new ResolveException(DRIVE_QUOTA_MSG);
                    }
                    String formUrl = parseDriveWarningForm(body);
                    if (formUrl == null) {
                        throw new ResolveException(
                                "Google Drive membalas halaman HTML, "
                                + "bukan file-nya. File mungkin privat "
                                + "atau butuh login.");
                    }
                    String n = driveNameFromWarning(body);
                    if (n != null) {
                        driveName = n;
                    }
                    url = formUrl;
                    continue;
                }
                break;
            }
            if (c == null) {
                throw new ResolveException(
                        "Google Drive tidak kasih file-nya sesudah "
                        + "halaman peringatan dilewati. Coba lagi nanti.");
            }
        } else {
            c = openFollowing(url, "HEAD", null);
            code = c.getResponseCode();
        }
        String headType = c.getContentType();
        if (!isDrive && (code == 405 || code == 403 || code == 501
                || (code == 200 && headType != null
                        && headType.startsWith("text/html")
                        && c.getContentLengthLong() <= 0))) {
            c.disconnect();
            c = openFollowing(url, "GET", "bytes=0-0");
            code = c.getResponseCode();
        }
        try {
            if (code >= 400) {
                throw new ResolveException("Server balas HTTP " + code
                        + " buat link ini.");
            }
            Result r = new Result();
            r.kind = kind;
            // Drive: simpan URL hasil form peringatan (dengan uuid).
            // Kalau uuid kedaluwarsa di tengah download / resume
            // besoknya, ResumableDownloader ambil uuid baru sendiri
            // dari halaman peringatan, progres segmen tidak hilang.
            r.mediaUrl = isDrive ? url : c.getURL().toString();
            if (driveCookie != null) {
                r.headers = new java.util.LinkedHashMap<>();
                r.headers.put("Cookie", driveCookie);
            }
            String ct = c.getContentType();
            r.mime = ct != null ? ct.split(";")[0].trim().toLowerCase(Locale.US)
                    : null;
            long len = c.getContentLengthLong();
            String range = c.getHeaderField("Content-Range");
            if (range != null && range.contains("/")) {
                try {
                    len = Long.parseLong(range.substring(
                            range.lastIndexOf('/') + 1).trim());
                } catch (NumberFormatException ignored) {
                }
            }
            r.sizeBytes = len;
            r.fileName = fileNameFromHeaders(c, r.mediaUrl, r.mime);
            if (driveName != null && (r.fileName == null
                    || !r.fileName.contains("."))) {
                r.fileName = driveName;
            }
            String inPath = fileNameInPath(url);
            if (inPath != null && (r.fileName == null
                    || !r.fileName.contains("."))) {
                r.fileName = inPath;
            }
            r.title = r.fileName;
            r.note = (isDrive ? "Google Drive (resume per segmen). "
                    : "") + "URL akhir: " + r.mediaUrl
                    + (r.sizeBytes > 0
                            ? " (" + r.sizeBytes + " byte)" : "");
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static String fileNameFromHeaders(HttpURLConnection c, String url,
                                              String mime) {
        String disp = c.getHeaderField("Content-Disposition");
        if (disp != null) {
            Matcher m = Pattern.compile(
                    "filename\\*?\\s*=\\s*(?:UTF-8''|\")?([^\";]+)",
                    Pattern.CASE_INSENSITIVE).matcher(disp);
            if (m.find()) {
                String name = m.group(1).trim().replace("\"", "");
                try {
                    name = URLDecoder.decode(name, "UTF-8");
                } catch (Exception ignored) {
                }
                if (!name.isEmpty()) {
                    return sanitizeFileName(name);
                }
            }
        }
        String inPath = fileNameInPath(url);
        if (inPath != null) {
            return inPath;
        }
        String path = pathOf(url);
        String last = path.substring(path.lastIndexOf('/') + 1);
        try {
            last = URLDecoder.decode(last, "UTF-8");
        } catch (Exception ignored) {
        }
        if (last.isEmpty()) {
            last = "download";
        }
        if (!last.contains(".")) {
            String ext = extForMime(mime);
            if (ext != null) {
                last = last + "." + ext;
            }
        }
        return sanitizeFileName(last);
    }

    // ---------- HTTP helper ----------

    static HttpURLConnection openFollowing(String url, String method,
                                           String range) throws IOException {
        String cur = url;
        java.util.Map<String, String> cookies =
                new java.util.LinkedHashMap<>();
        for (int hop = 0; hop <= 8; hop++) {
            HttpURLConnection c =
                    (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            applyBrowserHeaders(c, UA_APP);
            if (!cookies.isEmpty()) {
                c.setRequestProperty("Cookie", cookieHeader(cookies));
            }
            if (range != null) {
                c.setRequestProperty("Range", range);
            }
            int code = c.getResponseCode();
            collectCookies(c, cookies);
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect tanpa Location");
                }
                cur = resolveRelative(cur, loc);
                continue;
            }
            return c;
        }
        throw new IOException("Terlalu banyak redirect");
    }

    private static String followRedirects(String url) throws IOException {
        HttpURLConnection c = openFollowing(url, "GET", "bytes=0-0");
        String finalUrl = c.getURL().toString();
        c.disconnect();
        return finalUrl;
    }

    static String fetchText(String url, String ua, int maxBytes)
            throws IOException {
        try {
            return fetchTextOnce(url, ua, maxBytes);
        } catch (IOException e) {
            // UA browser palsu kena challenge Cloudflare di sebagian
            // situs (403); coba sekali lagi pakai UA app.
            if (!UA_APP.equals(ua) && e.getMessage() != null
                    && e.getMessage().startsWith("HTTP 403")) {
                return fetchTextOnce(url, UA_APP, maxBytes);
            }
            throw e;
        }
    }

    static final class FetchedPage {
        String body = "";
        String finalUrl = "";
        java.util.Map<String, String> cookies =
                new java.util.LinkedHashMap<>();
    }

    private static String fetchTextOnce(String url, String ua, int maxBytes)
            throws IOException {
        return fetchPage(url, ua, maxBytes).body;
    }

    private static FetchedPage fetchPage(String url, String ua, int maxBytes)
            throws IOException {
        String cur = url;
        java.util.Map<String, String> cookies =
                new java.util.LinkedHashMap<>();
        for (int hop = 0; hop <= 8; hop++) {
            HttpURLConnection c =
                    (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            applyBrowserHeaders(c, ua);
            if (!cookies.isEmpty()) {
                c.setRequestProperty("Cookie", cookieHeader(cookies));
            }
            int code = c.getResponseCode();
            collectCookies(c, cookies);
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect tanpa Location");
                }
                cur = resolveRelative(cur, loc);
                continue;
            }
            if (code >= 400) {
                c.disconnect();
                throw new IOException("HTTP " + code + " dari " + hostOf(cur));
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() >= maxBytes) {
                        break;
                    }
                }
                String charset = "UTF-8";
                String ct = c.getContentType();
                if (ct != null) {
                    Matcher cm = Pattern.compile("charset=([\\w-]+)")
                            .matcher(ct);
                    if (cm.find()) {
                        charset = cm.group(1);
                    }
                }
                FetchedPage page = new FetchedPage();
                page.finalUrl = cur;
                page.cookies = cookies;
                try {
                    page.body = out.toString(charset);
                } catch (Exception e) {
                    page.body = out.toString("UTF-8");
                }
                return page;
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("Terlalu banyak redirect");
    }

    // Header wajar seperti browser, kecuali UA diatur pemanggil:
    // jalur file pakai UA app (UA Chrome palsu kena 403 Cloudflare),
    // jalur scrape halaman tetap UA desktop.
    static void applyBrowserHeaders(HttpURLConnection c, String ua) {
        c.setRequestProperty("User-Agent", ua);
        c.setRequestProperty("Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,"
                + "image/avif,image/webp,*/*;q=0.8");
        c.setRequestProperty("Accept-Language",
                "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7");
    }

    private static void collectCookies(HttpURLConnection c,
                                       java.util.Map<String, String> jar) {
        java.util.List<String> setCookies =
                c.getHeaderFields().get("Set-Cookie");
        if (setCookies == null) {
            setCookies = c.getHeaderFields().get("set-cookie");
        }
        if (setCookies == null) {
            return;
        }
        for (String sc : setCookies) {
            if (sc == null) {
                continue;
            }
            String pair = sc.split(";", 2)[0].trim();
            int eq = pair.indexOf('=');
            if (eq > 0) {
                jar.put(pair.substring(0, eq).trim(),
                        pair.substring(eq + 1).trim());
            }
        }
    }

    private static String cookieHeader(java.util.Map<String, String> jar) {
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    // ---------- parsing helper ----------

    private static String firstJsonValue(String text, String[] keys) {
        for (String key : keys) {
            String v = jsonString(text, key);
            if (v != null && v.startsWith("http")) {
                return v;
            }
        }
        return null;
    }

    static String jsonString(String text, String key) {
        Pattern p = Pattern.compile(
                "\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher m = p.matcher(text);
        if (!m.find()) {
            return null;
        }
        return unescapeJson(m.group(1));
    }

    private static String metaContent(String html, String property) {
        Pattern[] patterns = {
                Pattern.compile("(?is)<meta[^>]+(?:property|name)\\s*=\\s*[\"']"
                        + Pattern.quote(property)
                        + "[\"'][^>]+content\\s*=\\s*[\"']([^\"']*)[\"']"),
                Pattern.compile("(?is)<meta[^>]+content\\s*=\\s*[\"']([^\"']*)[\"']"
                        + "[^>]+(?:property|name)\\s*=\\s*[\"']"
                        + Pattern.quote(property) + "[\"']")
        };
        for (Pattern p : patterns) {
            Matcher m = p.matcher(html);
            if (m.find()) {
                String v = htmlUnescape(m.group(1).trim());
                if (!v.isEmpty()) {
                    return v;
                }
            }
        }
        return null;
    }

    static String unescapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case 'u':
                        if (i + 4 < s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(
                                        s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException e) {
                                sb.append('u');
                            }
                        } else {
                            sb.append('u');
                        }
                        break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String unescapeUrl(String s) {
        return htmlUnescape(unescapeJson(s)).trim();
    }

    static String htmlUnescape(String s) {
        if (s == null) {
            return null;
        }
        return s.replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">");
    }

    static String resolveRelative(String base, String rel) {
        try {
            return new URL(new URL(base), rel).toString();
        } catch (Exception e) {
            return rel;
        }
    }

    // ---------- nama file / ekstensi / mime ----------

    // v1.21: Unicode (hanzi dll) DIPERTAHANKAN. Hanya karakter
    // terlarang filesystem + kontrol yang diganti underscore.
    // Regex lama [^a-zA-Z0-9._\- ] menghapus semua hanzi jadi "_".
    static String cleanFileName(String name) {
        if (name == null) {
            return "";
        }
        String s = name.replaceAll("\\s+", " ")
                .replaceAll("[/\\\\:*?\"<>|\\u0000-\\u001F\\u007F]", "_")
                .trim();
        // Titik/spasi di awal bikin file tersembunyi; di akhir
        // ditolak sebagian filesystem/MediaStore.
        s = s.replaceAll("^[. ]+", "").replaceAll("[. ]+$", "");
        return s;
    }

    // Potong per code point (surrogate pair utuh) dengan batas
    // karakter DAN byte UTF-8: 1 hanzi = 3 byte, batas nama file
    // filesystem 255 byte, jadi batas karakter saja tidak cukup.
    static String truncateFileName(String s, int maxChars, int maxBytes) {
        StringBuilder out = new StringBuilder();
        int chars = 0;
        int bytes = 0;
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            int cpBytes = cp < 0x80 ? 1 : cp < 0x800 ? 2
                    : cp < 0x10000 ? 3 : 4;
            if (chars + 1 > maxChars || bytes + cpBytes > maxBytes) {
                break;
            }
            out.appendCodePoint(cp);
            chars++;
            bytes += cpBytes;
            i += Character.charCount(cp);
        }
        return out.toString().replaceAll("[. ]+$", "");
    }

    static String safeBase(String title, String fallback) {
        String s = truncateFileName(cleanFileName(title), 100, 180);
        return s.isEmpty() ? fallback : s;
    }

    static String sanitizeFileName(String name) {
        String s = cleanFileName(name);
        int dot = s.lastIndexOf('.');
        String ext = "";
        String base = s;
        if (dot > 0 && s.length() - dot <= 11) {
            ext = s.substring(dot);
            base = s.substring(0, dot);
        }
        base = truncateFileName(base, 150, 200);
        s = base + ext;
        return s.isEmpty() || s.equals(ext) ? "download" + ext : s;
    }

    private static String baseNameFromUrl(String url, String fallback) {
        String inPath = fileNameInPath(url);
        if (inPath != null) {
            return inPath;
        }
        String path = pathOf(url);
        String last = path.substring(path.lastIndexOf('/') + 1);
        int dot = last.lastIndexOf('.');
        if (dot > 0) {
            last = last.substring(0, dot);
        }
        return safeBase(last, fallback);
    }

    static String hostOf(String url) {
        try {
            String h = new URL(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.US);
        } catch (Exception e) {
            return "";
        }
    }

    static String pathOf(String url) {
        try {
            String p = new URL(url).getPath();
            return p == null ? "" : p;
        } catch (Exception e) {
            return url;
        }
    }

    static String extensionOf(String path) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) {
            return "";
        }
        String ext = path.substring(dot + 1).toLowerCase(Locale.US);
        return ext.length() <= 5 ? ext : "";
    }

    private static final java.util.Set<String> KNOWN_FILE_EXTS =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "iso", "zip", "rar", "7z", "tar", "gz", "tgz", "bz2",
                    "xz", "zst", "apk", "apks", "xapk", "pdf", "exe", "msi",
                    "dmg", "img", "bin", "deb", "rpm", "jar", "epub", "mobi",
                    "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt",
                    "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg",
                    "mp4", "webm", "mkv", "mov", "avi", "3gp", "m4v", "ts",
                    "mp3", "m4a", "aac", "ogg", "opus", "wav", "flac"));

    // Ekstensi file dikenal dari segmen path mana pun (terakhir yang
    // cocok), mis. "/a/file.iso/download" -> "iso". Null kalau tidak ada.
    static String fileExtInPath(String path) {
        String found = null;
        for (String seg : path.split("/")) {
            int dot = seg.lastIndexOf('.');
            if (dot > 0 && dot < seg.length() - 1) {
                String ext = seg.substring(dot + 1).toLowerCase(Locale.US);
                if (KNOWN_FILE_EXTS.contains(ext)) {
                    found = ext;
                }
            }
        }
        return found;
    }

    // Nama file dari segmen path yang berekstensi dikenal, mis.
    // ".../lingmo-os-3.0.5.iso/download" -> "lingmo-os-3.0.5.iso".
    static String fileNameInPath(String url) {
        String path = pathOf(url);
        String found = null;
        for (String seg : path.split("/")) {
            int dot = seg.lastIndexOf('.');
            if (dot > 0 && dot < seg.length() - 1
                    && KNOWN_FILE_EXTS.contains(
                            seg.substring(dot + 1).toLowerCase(Locale.US))) {
                found = seg;
            }
        }
        if (found == null) {
            return null;
        }
        try {
            found = URLDecoder.decode(found, "UTF-8");
        } catch (Exception ignored) {
        }
        return sanitizeFileName(found);
    }

    // Link SourceForge diarahkan langsung ke host mirror resmi,
    // melewati halaman sourceforge.net yang kena challenge Cloudflare:
    // sourceforge.net/projects/<proj>/files/<path>[/download]
    //   -> downloads.sourceforge.net/project/<proj>/<path>
    static String rewriteSourceForge(String url) {
        String host = hostOf(url);
        if (!host.equals("sourceforge.net")
                && !host.endsWith(".sourceforge.net")) {
            return url;
        }
        if (host.startsWith("downloads.")
                || host.endsWith(".dl.sourceforge.net")) {
            return url;
        }
        String path = pathOf(url);
        java.util.regex.Matcher m = Pattern.compile(
                "^/projects/([^/]+)/files/(.+?)(?:/download)?$").matcher(path);
        if (!m.find()) {
            return url;
        }
        String rest = m.group(2);
        if (fileExtInPath("/" + rest) == null) {
            return url;
        }
        return "https://downloads.sourceforge.net/project/"
                + m.group(1) + "/" + rest;
    }

    private static boolean isVideoExt(String ext) {
        return ext.equals("mp4") || ext.equals("webm") || ext.equals("mkv")
                || ext.equals("mov") || ext.equals("avi") || ext.equals("3gp")
                || ext.equals("m4v") || ext.equals("ts");
    }

    private static boolean isAudioExt(String ext) {
        return ext.equals("mp3") || ext.equals("m4a") || ext.equals("aac")
                || ext.equals("ogg") || ext.equals("opus") || ext.equals("wav")
                || ext.equals("flac");
    }

    static String mimeForExt(String ext, String fallback) {
        switch (ext) {
            case "mp4": case "m4v": return "video/mp4";
            case "webm": return "video/webm";
            case "mkv": return "video/x-matroska";
            case "mov": return "video/quicktime";
            case "mp3": return "audio/mpeg";
            case "m4a": return "audio/mp4";
            case "aac": return "audio/aac";
            case "ogg": case "opus": return "audio/ogg";
            case "wav": return "audio/wav";
            case "flac": return "audio/flac";
            case "zip": return "application/zip";
            case "rar": return "application/vnd.rar";
            case "7z": return "application/x-7z-compressed";
            case "apk": return "application/vnd.android.package-archive";
            case "pdf": return "application/pdf";
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            default: return fallback;
        }
    }

    private static String extForMime(String mime) {
        if (mime == null) {
            return null;
        }
        switch (mime) {
            case "video/mp4": return "mp4";
            case "video/webm": return "webm";
            case "audio/mpeg": return "mp3";
            case "audio/mp4": return "m4a";
            case "application/zip": return "zip";
            case "application/vnd.rar": case "application/x-rar-compressed":
                return "rar";
            case "application/x-7z-compressed": return "7z";
            case "application/vnd.android.package-archive": return "apk";
            case "application/pdf": return "pdf";
            case "image/jpeg": return "jpg";
            case "image/png": return "png";
            case "image/gif": return "gif";
            case "image/webp": return "webp";
            case "application/octet-stream": return "bin";
            default: return null;
        }
    }
}
