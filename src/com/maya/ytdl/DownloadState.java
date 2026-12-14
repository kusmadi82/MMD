package com.maya.ytdl;

// State download bersama antara DownloadService (pemilik proses) dan
// MainActivity (cuma menampilkan). Activity boleh diminimalkan/ditutup;
// state tetap hidup di sini selama proses app hidup, dan Activity yang
// dibuka lagi langsung menampilkan status terakhir.
public final class DownloadState {

    public interface Listener {
        void onStateChanged();
    }

    public static volatile boolean running = false;
    public static volatile int progress = 0;
    public static volatile String status =
            "Siap. Tempel link YouTube, pilih format, klik DOWNLOAD.";

    private static final StringBuilder logBuf = new StringBuilder(
            "MMD v1.16 siap. Log proses tampil di sini.\n");
    private static Listener listener;

    // v1.15: permintaan clear form dari DownloadService sesudah job
    // selesai sukses / dihentikan (STOP). Isinya URL job yang barusan
    // berakhir; MainActivity hanya mengosongkan form kalau kolom Link
    // masih berisi URL itu (atau sudah kosong), supaya link BARU yang
    // ditempel pengguna selagi download jalan tidak ikut terhapus.
    // Gagal/error TIDAK meminta clear — link tetap biar bisa di-retry.
    private static String formClearUrl;

    private DownloadState() {
    }

    public static synchronized void setListener(Listener l) {
        listener = l;
    }

    public static synchronized String logText() {
        return logBuf.toString();
    }

    public static synchronized void clearLog() {
        logBuf.setLength(0);
    }

    public static void appendLog(String s) {
        synchronized (DownloadState.class) {
            logBuf.append(s).append("\n");
            // Batasi ukuran log biar tidak membengkak di download panjang.
            if (logBuf.length() > 20000) {
                logBuf.delete(0, logBuf.length() - 20000);
            }
        }
        notifyListener();
    }

    public static void setStatus(String s) {
        status = s;
        notifyListener();
    }

    public static void setProgress(int pct) {
        progress = pct;
        notifyListener();
    }

    public static void setRunning(boolean r) {
        running = r;
        notifyListener();
    }

    public static synchronized void requestFormClear(String url) {
        formClearUrl = url;
    }

    // Ambil + kosongkan permintaan clear (sekali pakai). Null kalau
    // tidak ada permintaan. Dipanggil MainActivity di refreshUi, jadi
    // clear tetap kejadian walau Activity lagi diminimalkan saat
    // download selesai / di-STOP dari notifikasi.
    public static synchronized String consumeFormClear() {
        String url = formClearUrl;
        formClearUrl = null;
        return url;
    }

    private static void notifyListener() {
        Listener l;
        synchronized (DownloadState.class) {
            l = listener;
        }
        if (l != null) {
            l.onStateChanged();
        }
    }
}
