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
            "MMD v1.10 siap. Log proses tampil di sini.\n");
    private static Listener listener;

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
