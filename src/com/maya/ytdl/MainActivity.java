package com.maya.ytdl;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

// MayaMadi Downloader (MMD) 1.15 — Activity cuma UI. Download jalan
// di DownloadService (foreground service), jadi app diminimalkan /
// digeser dari recent tidak membatalkan download lagi. Paste link ->
// app deteksi otomatis sumbernya (YouTube/FB/X/web/HLS/file): video
// muncul pilihan kualitas, file langsung tampil nama+ukuran tanpa
// pilihan kualitas. Progres % + MB/s + ETA tetap di UI + notifikasi.
// v1.15: download selesai sukses / STOP diklik -> form clear (Link
// kosong, deteksi + Format + progress reset), log + status hasil
// tetap tampil. Gagal/error form tidak di-clear biar bisa retry.
public class MainActivity extends Activity {

    private EditText inputUrl;
    private Spinner spinnerFormat;
    private Button btnDownload;
    private Button btnStop;
    private ProgressBar progressBar;
    private TextView textStatus;
    private TextView textLog;
    private ScrollView scrollLog;
    private TextView textInfo;
    private TextView labelFormat;
    private final Handler detectHandler = new Handler(Looper.getMainLooper());
    private Runnable detectRunnable;
    private int detectToken = 0;
    // Sesudah form di-clear (selesai/STOP) progress bar dipaksa 0,
    // walau DownloadService masih sempat mengirim update progres
    // terakhir selagi proses berhenti. Dimatikan lagi saat download
    // berikutnya dimulai.
    private boolean progressReset = false;

    private final DownloadState.Listener stateListener =
            new DownloadState.Listener() {
                @Override
                public void onStateChanged() {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            refreshUi();
                        }
                    });
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        inputUrl = findViewById(R.id.input_url);
        spinnerFormat = findViewById(R.id.spinner_format);
        btnDownload = findViewById(R.id.btn_download);
        btnStop = findViewById(R.id.btn_stop);
        progressBar = findViewById(R.id.progress_bar);
        textStatus = findViewById(R.id.text_status);
        textLog = findViewById(R.id.text_log);
        textInfo = findViewById(R.id.text_info);
        labelFormat = findViewById(R.id.label_format);
        scrollLog = findViewById(R.id.scroll_log);

        ArrayAdapter<CharSequence> adapter = ArrayAdapter.createFromResource(
                this, R.array.formats, android.R.layout.simple_spinner_item);
        adapter.setDropDownViewResource(
                android.R.layout.simple_spinner_dropdown_item);
        spinnerFormat.setAdapter(adapter);

        inputUrl.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                scheduleDetect(s.toString().trim());
            }
        });

        findViewById(R.id.btn_paste).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager)
                        getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip()) {
                    ClipData clip = cm.getPrimaryClip();
                    if (clip != null && clip.getItemCount() > 0) {
                        CharSequence t = clip.getItemAt(0).getText();
                        if (t != null) {
                            inputUrl.setText(t.toString());
                        }
                    }
                }
            }
        });

        btnDownload.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startDownload();
            }
        });

        btnStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent stop = new Intent(MainActivity.this,
                        DownloadService.class);
                stop.setAction(DownloadService.ACTION_STOP);
                startService(stop);
                // v1.15: STOP diklik -> form langsung clear, tidak
                // nunggu proses download benar-benar berhenti. Log
                // tetap; status berubah jadi "Download dihentikan."
                // begitu service selesai membatalkan.
                clearForm();
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        DownloadState.setListener(stateListener);
        refreshUi();
    }

    @Override
    protected void onStop() {
        DownloadState.setListener(null);
        super.onStop();
    }

    // PENTING: onDestroy TIDAK membatalkan download lagi (itu bug v4).
    // Download milik DownloadService; Activity ditutup pun jalan terus.

    // v1.15: kosongkan form sesudah download selesai sukses / STOP.
    // Log JANGAN dihapus (bukti hasil tetap tampil) dan status hasil
    // tidak disentuh — status tetap "Selesai! ..." / "Download
    // dihentikan." sampai link baru ditempel.
    private void clearForm() {
        // Batalkan deteksi yang masih antre / probe yang masih jalan,
        // biar hasil deteksi link lama tidak muncul lagi sesudah clear.
        detectToken++;
        if (detectRunnable != null) {
            detectHandler.removeCallbacks(detectRunnable);
            detectRunnable = null;
        }
        progressReset = true;
        if (inputUrl.getText().length() > 0) {
            // Memicu TextWatcher -> scheduleDetect("") -> teks deteksi
            // sembunyi + pilihan Format tampil lagi.
            inputUrl.setText("");
        }
        textInfo.setText("");
        textInfo.setVisibility(View.GONE);
        spinnerFormat.setSelection(0);
        setFormatVisible(true);
        progressBar.setProgress(0);
    }

    private void refreshUi() {
        // Permintaan clear dari DownloadService (sukses / dihentikan,
        // termasuk STOP dari notifikasi selagi app diminimalkan).
        // Hanya clear kalau kolom Link masih berisi URL job yang
        // barusan berakhir atau sudah kosong — link baru yang
        // ditempel selagi download jalan jangan ikut terhapus.
        String clearUrl = DownloadState.consumeFormClear();
        if (clearUrl != null) {
            String current = inputUrl.getText().toString().trim();
            if (current.isEmpty() || current.equals(clearUrl.trim())) {
                clearForm();
            }
        }
        textStatus.setText(DownloadState.status);
        progressBar.setProgress(
                progressReset ? 0 : DownloadState.progress);
        String log = DownloadState.logText();
        if (!log.equals(textLog.getText().toString())) {
            textLog.setText(log);
            // Auto-scroll ke baris terakhir. v1.9 pakai
            // textLog.scrollTo(0, getLineTop(lineCount)) = geser
            // sejauh tinggi SELURUH teks, jadi teksnya lewat dari
            // area tampil dan kotak log kelihatan kosong.
            scrollLog.post(new Runnable() {
                @Override
                public void run() {
                    scrollLog.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
        btnDownload.setEnabled(!DownloadState.running);
        btnStop.setEnabled(DownloadState.running);
    }

    // Deteksi sumber dari link yang ditempel (debounce 600 ms).
    // Video (YT/FB/X/web/HLS): pilihan kualitas tampil.
    // File langsung: nama + ukuran tampil, pilihan kualitas sembunyi.
    private void scheduleDetect(final String url) {
        if (detectRunnable != null) {
            detectHandler.removeCallbacks(detectRunnable);
        }
        final int token = ++detectToken;
        if (url.isEmpty() || !url.startsWith("http")) {
            textInfo.setVisibility(View.GONE);
            setFormatVisible(true);
            return;
        }
        detectRunnable = new Runnable() {
            @Override
            public void run() {
                detect(url, token);
            }
        };
        detectHandler.postDelayed(detectRunnable, 600);
    }

    private void setFormatVisible(boolean visible) {
        int vis = visible ? View.VISIBLE : View.GONE;
        labelFormat.setVisibility(vis);
        spinnerFormat.setVisibility(vis);
    }

    private void detect(final String url, final int token) {
        final SourceResolver.Kind kind = SourceResolver.detect(url);
        if (kind == SourceResolver.Kind.YOUTUBE
                || kind == SourceResolver.Kind.FACEBOOK
                || kind == SourceResolver.Kind.X
                || kind == SourceResolver.Kind.HLS) {
            textInfo.setText("Terdeteksi: "
                    + SourceResolver.kindLabel(kind)
                    + " — pilih kualitas, klik DOWNLOAD.");
            textInfo.setVisibility(View.VISIBLE);
            setFormatVisible(true);
            return;
        }
        // File langsung / halaman web: probe header di background.
        textInfo.setText("Mendeteksi link...");
        textInfo.setVisibility(View.VISIBLE);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final SourceResolver.Result r =
                        SourceResolver.probeDirect(url);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (token != detectToken) {
                            return;
                        }
                        if (r != null) {
                            String info = "File: " + r.fileName;
                            if (r.sizeBytes > 0) {
                                info += " (" + formatSizeUi(r.sizeBytes) + ")";
                            }
                            info += " — klik DOWNLOAD.";
                            textInfo.setText(info);
                            setFormatVisible(false);
                        } else if (kind == SourceResolver.Kind.DIRECT_FILE
                                || kind == SourceResolver.Kind.DIRECT_VIDEO
                                || kind == SourceResolver.Kind.DIRECT_AUDIO) {
                            String name = SourceResolver.fileNameInPath(url);
                            textInfo.setText("File: "
                                    + (name != null ? name
                                            : SourceResolver.kindLabel(kind))
                                    + " — klik DOWNLOAD.");
                            setFormatVisible(false);
                        } else {
                            textInfo.setText("Terdeteksi: halaman web"
                                    + " — videonya dicari otomatis,"
                                    + " pilih kualitas, klik DOWNLOAD.");
                            setFormatVisible(true);
                        }
                        textInfo.setVisibility(View.VISIBLE);
                    }
                });
            }
        }).start();
    }

    private static String formatSizeUi(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.2f GB",
                    bytes / 1073741824.0).replace('.', ',');
        }
        if (bytes >= 1024L * 1024) {
            return String.format(java.util.Locale.US, "%.1f MB",
                    bytes / 1048576.0).replace('.', ',');
        }
        if (bytes >= 1024) {
            return String.format(java.util.Locale.US, "%.0f KB",
                    bytes / 1024.0);
        }
        return bytes + " B";
    }

    private void startDownload() {
        final String url = inputUrl.getText().toString().trim();
        if (url.isEmpty()) {
            Toast.makeText(this, "Tempel dulu link-nya.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        // Android 13+: izin notifikasi biar progres/STOP kelihatan.
        // Download tetap jalan walau izin ditolak.
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        progressReset = false;
        Intent start = new Intent(this, DownloadService.class);
        start.setAction(DownloadService.ACTION_START);
        start.putExtra(DownloadService.EXTRA_URL, url);
        start.putExtra(DownloadService.EXTRA_FMT,
                spinnerFormat.getSelectedItemPosition());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(start);
        } else {
            startService(start);
        }
        Toast.makeText(this,
                "Download jalan. App boleh diminimalkan, tidak batal.",
                Toast.LENGTH_SHORT).show();
    }
}
