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
import android.widget.Switch;
import android.widget.CompoundButton;
import android.widget.TextView;
import android.widget.Toast;

// MayaMadi Downloader (MMD) 1.18 — Activity cuma UI. Download jalan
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
    private Button btnSubtitleOnly;
    private Switch switchSubtitle;
    private Spinner spinnerSubtitleLang;
    private Button btnFolder;
    private String folderUri;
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
        btnSubtitleOnly = findViewById(R.id.btn_subtitle_only);
        switchSubtitle = findViewById(R.id.switch_subtitle);
        // v1.20: pilihan ON/OFF subtitle otomatis disimpan,
        // default ON (Madi yang minta fitur ini).
        final android.content.SharedPreferences prefs =
                getSharedPreferences("mmd", MODE_PRIVATE);
        switchSubtitle.setChecked(
                prefs.getBoolean("subtitle_otomatis", true));
        switchSubtitle.setOnCheckedChangeListener(
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b,
                                                 boolean checked) {
                        prefs.edit().putBoolean(
                                "subtitle_otomatis", checked).apply();
                    }
                });
        // v1.23: pilihan bahasa subtitle ID / Auto to ID (default)
        // / Malay / EN, disimpan.
        spinnerSubtitleLang = findViewById(R.id.spinner_subtitle_lang);
        ArrayAdapter<CharSequence> subAdapter =
                ArrayAdapter.createFromResource(this,
                        R.array.subtitle_langs,
                        android.R.layout.simple_spinner_item);
        subAdapter.setDropDownViewResource(
                android.R.layout.simple_spinner_dropdown_item);
        spinnerSubtitleLang.setAdapter(subAdapter);
        spinnerSubtitleLang.setSelection(
                prefs.getInt("subtitle_bahasa", 1));
        spinnerSubtitleLang.setOnItemSelectedListener(
                new android.widget.AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(
                            android.widget.AdapterView<?> parent,
                            View view, int position, long id) {
                        prefs.edit().putInt(
                                "subtitle_bahasa", position).apply();
                    }

                    @Override
                    public void onNothingSelected(
                            android.widget.AdapterView<?> parent) {
                    }
                });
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

        // v1.24 (Madi): hanya subtitle .srt, video tidak
        // didownload ulang.
        btnSubtitleOnly.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startDownload(spinnerFormat.getSelectedItemPosition(),
                        true);
            }
        });


        // v1.20: pilihan folder tujuan (SAF). Default Download.
        btnFolder = findViewById(R.id.btn_folder);
        folderUri = prefs.getString("folder_uri", null);
        refreshFolderLabel();
        btnFolder.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent pick = new Intent(
                        Intent.ACTION_OPEN_DOCUMENT_TREE);
                pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try {
                    startActivityForResult(pick, 42);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this,
                            "Pemilih folder tidak tersedia di HP ini.",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
        findViewById(R.id.btn_folder_reset)
                .setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        folderUri = null;
                        prefs.edit().remove("folder_uri")
                                .remove("folder_name").apply();
                        refreshFolderLabel();
                        Toast.makeText(MainActivity.this,
                                "Folder balik ke otomatis (Video/Music/Download).",
                                Toast.LENGTH_SHORT).show();
                    }
                });

        handleIncomingIntent(getIntent());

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
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 42 || resultCode != RESULT_OK
                || data == null || data.getData() == null) {
            return;
        }
        android.net.Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        folderUri = uri.toString();
        String name = folderDisplayName(uri);
        getSharedPreferences("mmd", MODE_PRIVATE).edit()
                .putString("folder_uri", folderUri)
                .putString("folder_name", name).apply();
        refreshFolderLabel();
        Toast.makeText(this, "Folder tujuan: " + name,
                Toast.LENGTH_SHORT).show();
    }

    private String folderDisplayName(android.net.Uri uri) {
        try {
            String docId = android.provider.DocumentsContract
                    .getTreeDocumentId(uri);
            String[] parts = docId.split(":");
            String tail = parts.length > 1 ? parts[1] : docId;
            if (tail == null || tail.isEmpty()) {
                return "Penyimpanan internal";
            }
            int slash = tail.lastIndexOf('/');
            return slash >= 0 ? tail.substring(slash + 1) : tail;
        } catch (Exception e) {
            return "Folder pilihan";
        }
    }

    private void refreshFolderLabel() {
        if (btnFolder == null) {
            return;
        }
        if (folderUri == null) {
            btnFolder.setText("Otomatis (Video/Music/Download)");
        } else {
            String name = getSharedPreferences("mmd", MODE_PRIVATE)
                    .getString("folder_name", "Folder pilihan");
            btnFolder.setText(name);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    // MMD 1.18 integrasi Chrome: Share -> MMD (ACTION_SEND teks),
    // Open with link Drive (ACTION_VIEW), teks terpilih
    // (PROCESS_TEXT). Link yang masuk langsung diisi + download
    // jalan sendiri, jadi dari Chrome cukup Share -> MMD.
    // Android tidak mengizinkan mengganti downloader bawaan Chrome
    // secara native; intent/share ini jalur maksimalnya.
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String url = extractUrl(intent);
        if (url == null) {
            return;
        }
        inputUrl.setText(url);
        if (!DownloadState.running) {
            startDownload();
        } else {
            Toast.makeText(this,
                    "Download lain lagi jalan, link ini antre di form.",
                    Toast.LENGTH_LONG).show();
        }
    }

    static String extractUrl(Intent intent) {
        String action = intent.getAction();
        String candidate = null;
        if (Intent.ACTION_VIEW.equals(action)
                && intent.getData() != null) {
            candidate = intent.getData().toString();
        } else if (Intent.ACTION_SEND.equals(action)
                || Intent.ACTION_PROCESS_TEXT.equals(action)) {
            CharSequence t = intent.getCharSequenceExtra(
                    Intent.ACTION_PROCESS_TEXT.equals(action)
                            ? Intent.EXTRA_PROCESS_TEXT
                            : Intent.EXTRA_TEXT);
            if (t != null) {
                candidate = t.toString();
            }
        }
        if (candidate == null) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("https?://[^\\s<>\"']+")
                .matcher(candidate);
        if (!m.find()) {
            return null;
        }
        String url = m.group();
        // Buang tanda baca ekor dari teks share.
        while (!url.isEmpty() && ").,;!".indexOf(
                url.charAt(url.length() - 1)) >= 0) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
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
                || kind == SourceResolver.Kind.DAILYMOTION
                || kind == SourceResolver.Kind.TIKTOK
                || kind == SourceResolver.Kind.HLS) {
            textInfo.setText("Terdeteksi: "
                    + SourceResolver.kindLabel(kind)
                    + (kind == SourceResolver.Kind.YOUTUBE
                            ? " — pilih kualitas, klik DOWNLOAD. "
                                    + "Subtitle otomatis ikut kalau "
                                    + "toggle-nya ON."
                            : " — pilih kualitas, klik DOWNLOAD."));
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
        startDownload(spinnerFormat.getSelectedItemPosition(), false);
    }

    private void startDownload(final int fmt,
                               final boolean subtitleOnly) {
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
        start.putExtra(DownloadService.EXTRA_FMT, fmt);
        start.putExtra(DownloadService.EXTRA_SUBTITLE,
                switchSubtitle.isChecked());
        start.putExtra(DownloadService.EXTRA_SUBTITLE_LANG,
                spinnerSubtitleLang.getSelectedItemPosition());
        start.putExtra(DownloadService.EXTRA_SUBTITLE_ONLY,
                subtitleOnly);
        if (folderUri != null) {
            start.putExtra(DownloadService.EXTRA_FOLDER, folderUri);
        }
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
