package com.sparkle.kirarafantasia.offline;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * First-launch setup screen for the KiraFan offline APK.
 *
 * 1. Copies embedded key.d -> /data/data/<pkg>/files/key.d
 *    and embedded o.d  -> <external files dir>/o.d
 * 2. Downloads the public asset mirror files unchanged into
 *    <external files dir>/a.b2 (from Android/...) and
 *    <external files dir>/c.r  (from CRI/...)
 * 3. Starts the Unity activity once every file is in place.
 */
public class SetupActivity extends Activity {

    private static final String TAG = "KirafanSetup";

    // SITE_URL, MIRROR_HOST and MIRROR_PREFIX come from OfflineConfig,
    // which scripts/build.py generates from .env at build time.
    private static final String ANDROID_KEY_PREFIX = OfflineConfig.MIRROR_PREFIX + "Android/";
    private static final String CRI_KEY_PREFIX = OfflineConfig.MIRROR_PREFIX + "CRI/";

    private static final String UNITY_ACTIVITY = "com.google.firebase.MessagingUnityPlayerActivity";

    private static final String ASSET_KEY_D = "offline/key.d";
    private static final String ASSET_O_D = "offline/o.d";
    private static final String ASSET_MANIFEST = "offline/offline_assets.tsv";

    private static final int MIRROR_PORT = 443;
    private static final int DOWNLOAD_THREADS = 16;
    private static final int BUFFER_SIZE = 128 * 1024;
    private static final long STALL_ABORT_MS = 300000L;
    private static final int MAX_FREE_SPACE_MARGIN = 256 * 1024 * 1024;
    private static final int MODE_WAIT = 0;
    private static final int MODE_DOWNLOAD = 1;
    private static final int MODE_REPREPARE = 2;

    private static final class Entry {
        final String key;
        final long size;
        final String relPath;

        Entry(String key, long size, String relPath) {
            this.key = key;
            this.size = size;
            this.relPath = relPath;
        }
    }

    private final List<Entry> entries = new ArrayList<Entry>();
    private final List<Entry> pending = new ArrayList<Entry>();

    private File extDir;
    private long totalBytes;
    private long presentBytes;
    private long missingBytes;
    private long partialBytes;
    private long freeBytes;
    private int totalFiles;
    private int presentFiles;
    private int missingFiles;

    private TextView statusView;
    private TextView detailView;
    private ProgressBar progressBar;
    private Button actionButton;
    private Handler handler;

    private volatile boolean busy = false;
    private volatile boolean downloading = false;
    private int actionMode = MODE_WAIT;
    private boolean meteredConfirmed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        handler = new Handler(Looper.getMainLooper());
        buildUi();
        beginPrepare();
    }

    @Override
    public void onBackPressed() {
        if (downloading) {
            Toast.makeText(this, "ダウンロードをバックグラウンドで続けます", Toast.LENGTH_SHORT).show();
            moveTaskToBack(true);
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (handler != null && isFinishing()) {
            handler.removeCallbacksAndMessages(null);
        }
        super.onDestroy();
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(dp(24), dp(32), dp(24), dp(24));

        TextView title = new TextView(this);
        title.setText("きらファン オフライン セットアップ");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTextColor(0xFF111111);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setText("準備を開始しています...");
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        statusView.setTextColor(0xFF1A1A1A);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp1.topMargin = dp(20);
        root.addView(statusView, lp1);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = dp(12);
        root.addView(progressBar, lp2);

        detailView = new TextView(this);
        detailView.setText("");
        detailView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        detailView.setTextColor(0xFF333333);
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = dp(12);
        root.addView(detailView, lp3);

        TextView infoView = new TextView(this);
        infoView.setText("ダウンロード元: " + OfflineConfig.SITE_URL + "\n"
                + "・全ファイルを端末内にそのまま保存します。\n"
                + "・Wi-Fi接続での作業を推奨します。\n"
                + "・ダウンロード中はアプリを閉じないでください。\n"
                + "・中断しても続きから再開できます。\n"
                + "・配置済みのファイルは自動でスキップします。");
        infoView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        infoView.setTextColor(0xFF666666);
        LinearLayout.LayoutParams lp4 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp4.topMargin = dp(16);
        root.addView(infoView, lp4);

        actionButton = new Button(this);
        actionButton.setText("確認中...");
        actionButton.setEnabled(false);
        actionButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                onActionClicked();
            }
        });
        LinearLayout.LayoutParams lp5 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp5.topMargin = dp(20);
        root.addView(actionButton, lp5);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.setFillViewport(true);
        scroll.addView(root);
        setContentView(scroll);
    }

    private void beginPrepare() {
        if (busy) {
            return;
        }
        busy = true;
        actionMode = MODE_WAIT;
        actionButton.setEnabled(false);
        actionButton.setText("確認中...");
        new Thread(new Runnable() {
            public void run() {
                prepareWork();
            }
        }, "prepare").start();
    }

    private void prepareWork() {
        try {
            extDir = getExternalFilesDir(null);
            if (extDir == null) {
                throw new IOException("外部ストレージを取得できません");
            }
            if (!extDir.isDirectory() && !extDir.mkdirs()) {
                throw new IOException("保存先フォルダを作成できません: " + extDir);
            }

            setStatus("key.d / o.d を配置しています...");
            File keyDst = new File(getFilesDir(), "key.d");
            copyAssetIfDifferent(ASSET_KEY_D, keyDst);
            Log.i(TAG, "key.d ready: " + keyDst.getAbsolutePath() + " (" + keyDst.length() + " bytes)");

            File odDst = new File(extDir, "o.d");
            copyAssetIfDifferent(ASSET_O_D, odDst);
            Log.i(TAG, "o.d ready: " + odDst.getAbsolutePath() + " (" + odDst.length() + " bytes)");

            setStatus("ファイル一覧を読み込んでいます...");
            loadManifest();
            scanFiles();

            freeBytes = new StatFs(extDir.getAbsolutePath()).getAvailableBytes();
            Log.i(TAG, "scan: total=" + totalFiles + " present=" + presentFiles
                    + " missing=" + missingFiles + " totalBytes=" + totalBytes
                    + " missingBytes=" + missingBytes + " partialBytes=" + partialBytes
                    + " free=" + freeBytes);

            if (missingFiles == 0) {
                runOnUiThread(new Runnable() {
                    public void run() {
                        progressBar.setProgress(1000);
                        statusView.setText("準備完了。ゲームを起動します...");
                        detailView.setText("全 " + totalFiles + " ファイル ("
                                + formatSize(totalBytes) + ") が配置済みです。");
                        actionButton.setEnabled(false);
                    }
                });
                busy = false;
                handler.postDelayed(new Runnable() {
                    public void run() {
                        launchGame();
                    }
                }, 800);
                return;
            }

            final long needBytes = Math.max(0, missingBytes - partialBytes);
            final boolean enough = (needBytes + MAX_FREE_SPACE_MARGIN) <= freeBytes;
            runOnUiThread(new Runnable() {
                public void run() {
                    int pct = (int) Math.min(1000, presentBytes * 1000 / Math.max(1, totalBytes));
                    progressBar.setProgress(pct);
                    statusView.setText("アセットのダウンロードが必要です");
                    String d = "配置済み: " + presentFiles + " / " + totalFiles + " ファイル\n"
                            + "不足: " + missingFiles + " ファイル (約 " + formatSize(needBytes) + ")\n"
                            + "空き容量: " + formatSize(freeBytes);
                    if (!enough) {
                        d += "\n空き容量が足りません。約 "
                                + formatSize(needBytes + MAX_FREE_SPACE_MARGIN) + " 必要です。";
                    }
                    detailView.setText(d);
                    if (enough) {
                        actionMode = MODE_DOWNLOAD;
                        actionButton.setText("ダウンロード開始（約 " + formatSize(needBytes) + "）");
                        actionButton.setEnabled(true);
                    } else {
                        actionMode = MODE_REPREPARE;
                        actionButton.setText("再確認");
                        actionButton.setEnabled(true);
                    }
                }
            });
            busy = false;
        } catch (Exception e) {
            Log.e(TAG, "prepare failed", e);
            busy = false;
            showError("準備に失敗しました: " + e.getMessage());
        }
    }

    private void loadManifest() throws IOException {
        entries.clear();
        totalFiles = 0;
        totalBytes = 0;
        AssetManager assets = getAssets();
        InputStream in = assets.open(ASSET_MANIFEST);
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.length() == 0) {
                        continue;
                    }
                    int tab = line.indexOf('\t');
                    if (tab <= 0) {
                        continue;
                    }
                    long size = Long.parseLong(line.substring(0, tab));
                    String key = line.substring(tab + 1);
                    String rel;
                    if (key.startsWith(ANDROID_KEY_PREFIX)) {
                        rel = "a.b2/" + key.substring(ANDROID_KEY_PREFIX.length());
                    } else if (key.startsWith(CRI_KEY_PREFIX)) {
                        rel = "c.r/" + key.substring(CRI_KEY_PREFIX.length());
                    } else {
                        continue;
                    }
                    entries.add(new Entry(key, size, rel));
                    totalFiles++;
                    totalBytes += size;
                }
            } finally {
                reader.close();
            }
        } finally {
            in.close();
        }
        if (entries.isEmpty()) {
            throw new IOException("アセット一覧が空です");
        }
        Log.i(TAG, "manifest entries: " + totalFiles + " (" + totalBytes + " bytes)");
    }

    private void scanFiles() {
        pending.clear();
        presentFiles = 0;
        presentBytes = 0;
        missingFiles = 0;
        missingBytes = 0;
        partialBytes = 0;
        final int total = entries.size();
        for (int i = 0; i < total; i++) {
            Entry e = entries.get(i);
            File target = new File(extDir, e.relPath);
            if (target.isFile() && target.length() == e.size) {
                presentFiles++;
                presentBytes += e.size;
            } else {
                pending.add(e);
                missingFiles++;
                missingBytes += e.size;
                File part = new File(extDir, e.relPath + ".part");
                if (part.isFile()) {
                    long len = part.length();
                    if (len > 0 && len < e.size) {
                        partialBytes += len;
                    } else if (len > e.size) {
                        part.delete();
                    }
                }
            }
            if ((i + 1) % 2000 == 0) {
                final int done = i + 1;
                final int pct = done * 1000 / Math.max(1, total);
                runOnUiThread(new Runnable() {
                    public void run() {
                        progressBar.setProgress(pct);
                        statusView.setText("ファイルを確認しています... " + done + " / " + total);
                    }
                });
            }
        }
    }

    private void onActionClicked() {
        if (busy || downloading) {
            return;
        }
        if (actionMode == MODE_REPREPARE || entries.isEmpty()) {
            beginPrepare();
            return;
        }
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
        if (ni == null || !ni.isConnected()) {
            showError("ネットワークに接続されていません。Wi-Fiまたはモバイル通信を有効にしてください。");
            return;
        }
        long need = Math.max(0, missingBytes - partialBytes);
        long needWithMargin = need + MAX_FREE_SPACE_MARGIN;
        if (freeBytes < needWithMargin) {
            freeBytes = new StatFs(extDir.getAbsolutePath()).getAvailableBytes();
            if (freeBytes < needWithMargin) {
                showError("空き容量が足りません。\n必要: " + formatSize(needWithMargin)
                        + "\n空き: " + formatSize(freeBytes));
                return;
            }
        }
        boolean metered = false;
        try {
            metered = cm.isActiveNetworkMetered();
        } catch (Throwable ignored) {
        }
        if (metered && !meteredConfirmed) {
            new AlertDialog.Builder(this)
                    .setTitle("モバイル通信でダウンロードします")
                    .setMessage("約 " + formatSize(need)
                            + " のファイルをダウンロードします。\nWi-Fi接続での作業を推奨します。続けますか？")
                    .setPositiveButton("続ける", new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface dialog, int which) {
                            meteredConfirmed = true;
                            startDownload();
                        }
                    })
                    .setNegativeButton("キャンセル", null)
                    .show();
            return;
        }
        startDownload();
    }

    private void startDownload() {
        if (busy || downloading || pending.isEmpty()) {
            return;
        }
        busy = true;
        downloading = true;
        actionButton.setEnabled(false);
        actionButton.setText("ダウンロード中...");

        final List<Entry> work = new ArrayList<Entry>(pending);
        Collections.sort(work, new Comparator<Entry>() {
            public int compare(Entry a, Entry b) {
                if (a.size != b.size) {
                    return a.size > b.size ? -1 : 1;
                }
                return a.relPath.compareTo(b.relPath);
            }
        });
        final AtomicLong progressBytes = new AtomicLong(presentBytes);
        for (Entry e : work) {
            File part = new File(extDir, e.relPath + ".part");
            long have = part.isFile() ? part.length() : 0;
            if (have > 0 && have <= e.size) {
                progressBytes.addAndGet(have);
            }
        }
        final AtomicLong speedBytes = new AtomicLong(0);
        final AtomicInteger nextIndex = new AtomicInteger(0);
        final AtomicInteger failedCount = new AtomicInteger(0);
        final AtomicInteger doneCount = new AtomicInteger(presentFiles);
        final AtomicBoolean abort = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(DOWNLOAD_THREADS);

        for (int t = 0; t < DOWNLOAD_THREADS; t++) {
            new Thread(new Runnable() {
                public void run() {
                    HttpSession session = new HttpSession();
                    byte[] buf = new byte[BUFFER_SIZE];
                    try {
                        while (!abort.get()) {
                            int index = nextIndex.getAndIncrement();
                            if (index >= work.size()) {
                                break;
                            }
                            Entry e = work.get(index);
                            if (downloadOne(e, progressBytes, speedBytes, abort, session, buf)) {
                                doneCount.incrementAndGet();
                            } else {
                                failedCount.incrementAndGet();
                            }
                        }
                    } finally {
                        session.close();
                        latch.countDown();
                    }
                }
            }, "download-" + t).start();
        }

        final long startMs = System.currentTimeMillis();
        new Thread(new Runnable() {
            public void run() {
                long lastLog = startMs;
                long lastLogBytes = progressBytes.get();
                long lastBytes = lastLogBytes;
                long lastProgressAt = startMs;
                try {
                    while (!latch.await(500, TimeUnit.MILLISECONDS)) {
                        long now = System.currentTimeMillis();
                        long curBytes = progressBytes.get();
                        if (curBytes != lastBytes) {
                            lastBytes = curBytes;
                            lastProgressAt = now;
                        }
                        if (now - lastProgressAt >= STALL_ABORT_MS) {
                            if (!abort.get()) {
                                Log.w(TAG, "no progress for " + (now - lastProgressAt) / 1000 + "s, aborting");
                            }
                            abort.set(true);
                        }
                        long elapsed = Math.max(1, (now - startMs) / 1000);
                        if (now - lastLog >= 10000) {
                            long cur = progressBytes.get();
                            Log.i(TAG, "progress: bytes=" + cur + "/" + totalBytes
                                    + " files=" + doneCount.get() + "/" + totalFiles
                                    + " failed=" + failedCount.get()
                                    + " recent=" + ((cur - lastLogBytes) * 1000L / Math.max(1, now - lastLog)) + "B/s");
                            lastLog = now;
                            lastLogBytes = cur;
                        }
                        postProgress(progressBytes.get(), speedBytes.get() / elapsed,
                                doneCount.get(), failedCount.get());
                    }
                } catch (InterruptedException ignored) {
                }
                final int failed = failedCount.get();
                final long finalBytes = progressBytes.get();
                handler.post(new Runnable() {
                    public void run() {
                        finishDownload(failed, finalBytes);
                    }
                });
            }
        }, "download-monitor").start();
    }

    private void postProgress(final long bytes, final long speed, final int done, final int failed) {
        final int pct = (int) Math.min(1000, bytes * 1000 / Math.max(1, totalBytes));
        runOnUiThread(new Runnable() {
            public void run() {
                if (!downloading) {
                    return;
                }
                progressBar.setProgress(pct);
                statusView.setText(String.format(Locale.US, "ダウンロード中... %.1f%%", pct / 10.0));
                String d = formatSize(bytes) + " / " + formatSize(totalBytes) + "\n"
                        + "ファイル: " + done + " / " + totalFiles
                        + "　速度: " + formatSize(speed) + "/s";
                if (failed > 0) {
                    d += "\n失敗: " + failed + " 件";
                }
                detailView.setText(d);
            }
        });
    }

    private void finishDownload(int failed, long bytes) {
        downloading = false;
        if (failed == 0) {
            busy = false;
            progressBar.setProgress(1000);
            statusView.setText("完了しました。ゲームを起動します...");
            detailView.setText("全 " + totalFiles + " ファイル ("
                    + formatSize(totalBytes) + ") を配置しました。");
            actionButton.setEnabled(false);
            Log.i(TAG, "all assets ready");
            handler.postDelayed(new Runnable() {
                public void run() {
                    launchGame();
                }
            }, 800);
            return;
        }

        busy = true;
        progressBar.setProgress((int) Math.min(1000, bytes * 1000 / Math.max(1, totalBytes)));
        statusView.setText("ダウンロードを中断しました（失敗: " + failed + " 件）");
        detailView.setText("通信環境を確認してください。\n完了済みのファイルは次回スキップされます。");
        actionButton.setEnabled(false);
        Log.w(TAG, "download finished with failures: " + failed);
        new Thread(new Runnable() {
            public void run() {
                try {
                    scanFiles();
                    freeBytes = new StatFs(extDir.getAbsolutePath()).getAvailableBytes();
                } catch (Exception e) {
                    Log.e(TAG, "rescan failed", e);
                }
                if (missingFiles == 0) {
                    busy = false;
                    runOnUiThread(new Runnable() {
                        public void run() {
                            finishDownload(0, totalBytes);
                        }
                    });
                    return;
                }
                final long need = Math.max(0, missingBytes - partialBytes);
                runOnUiThread(new Runnable() {
                    public void run() {
                        int pct = (int) Math.min(1000, presentBytes * 1000 / Math.max(1, totalBytes));
                        progressBar.setProgress(pct);
                        statusView.setText("未配置: " + missingFiles + " ファイル");
                        detailView.setText("配置済み: " + presentFiles + " / " + totalFiles
                                + "\n不足: " + formatSize(need)
                                + "\n空き容量: " + formatSize(freeBytes));
                        actionMode = MODE_DOWNLOAD;
                        actionButton.setText("再試行（約 " + formatSize(need) + "）");
                        actionButton.setEnabled(true);
                        busy = false;
                    }
                });
            }
        }, "rescan").start();
    }

    /**
     * One persistent HTTPS connection per worker thread. Each worker sends
     * keep-alive GET requests one after another, so TCP and TLS handshakes
     * happen only once per thread instead of once per file.
     */
    private static final class HttpSession {

        private static final class Response {
            final int code;
            final long contentLength;
            final boolean chunked;
            boolean closeConn;

            Response(int code, long contentLength, boolean chunked, boolean closeConn) {
                this.code = code;
                this.contentLength = contentLength;
                this.chunked = chunked;
                this.closeConn = closeConn;
            }
        }

        private Socket raw;
        private SSLSocket socket;
        private BufferedInputStream in;
        private BufferedOutputStream out;

        void close() {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
            if (raw != null) {
                try {
                    raw.close();
                } catch (IOException ignored) {
                }
            }
            socket = null;
            raw = null;
            in = null;
            out = null;
        }

        private void ensureConnected() throws IOException {
            if (socket != null && !socket.isClosed() && socket.isConnected()) {
                return;
            }
            close();
            Socket r = new Socket();
            r.connect(new InetSocketAddress(OfflineConfig.MIRROR_HOST, MIRROR_PORT), 15000);
            r.setTcpNoDelay(true);
            r.setKeepAlive(true);
            SSLSocket s = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(r, OfflineConfig.MIRROR_HOST, MIRROR_PORT, true);
            s.setSoTimeout(30000);
            s.startHandshake();
            raw = r;
            socket = s;
            in = new BufferedInputStream(s.getInputStream(), 64 * 1024);
            out = new BufferedOutputStream(s.getOutputStream(), 8 * 1024);
        }

        Response get(String key, long have) throws IOException {
            ensureConnected();
            StringBuilder req = new StringBuilder(256);
            req.append("GET /").append(key).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(OfflineConfig.MIRROR_HOST).append("\r\n");
            req.append("User-Agent: KiraFanOfflineSetup/1.0\r\n");
            req.append("Accept-Encoding: identity\r\n");
            req.append("Connection: keep-alive\r\n");
            if (have > 0) {
                req.append("Range: bytes=").append(have).append("-\r\n");
            }
            req.append("\r\n");
            out.write(req.toString().getBytes("US-ASCII"));
            out.flush();

            String status = readLine(in);
            if (status == null || !status.startsWith("HTTP/")) {
                throw new IOException("bad status line: " + status);
            }
            int code;
            try {
                code = Integer.parseInt(status.split(" ")[1]);
            } catch (Exception ex) {
                throw new IOException("bad status line: " + status);
            }
            long contentLength = -1;
            boolean chunked = false;
            boolean closeConn = false;
            while (true) {
                String h = readLine(in);
                if (h == null) {
                    throw new EOFException("eof in headers");
                }
                if (h.length() == 0) {
                    break;
                }
                int colon = h.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = h.substring(0, colon).trim().toLowerCase(Locale.US);
                String val = h.substring(colon + 1).trim();
                if (name.equals("content-length")) {
                    try {
                        contentLength = Long.parseLong(val);
                    } catch (NumberFormatException ignored) {
                    }
                } else if (name.equals("transfer-encoding")) {
                    if (val.toLowerCase(Locale.US).contains("chunked")) {
                        chunked = true;
                    }
                } else if (name.equals("connection")) {
                    if (val.toLowerCase(Locale.US).contains("close")) {
                        closeConn = true;
                    }
                }
            }
            return new Response(code, contentLength, chunked, closeConn);
        }

        long copyBody(Response r, FileOutputStream fileOut, AtomicLong progressBytes,
                AtomicLong speedBytes, byte[] buf) throws IOException {
            long total = 0;
            try {
                if (r.chunked) {
                    while (true) {
                        String line = readLine(in);
                        if (line == null) {
                            throw new EOFException("chunk header");
                        }
                        int semi = line.indexOf(';');
                        if (semi >= 0) {
                            line = line.substring(0, semi);
                        }
                        long chunk = Long.parseLong(line.trim(), 16);
                        if (chunk == 0) {
                            while (true) {
                                String trailer = readLine(in);
                                if (trailer == null || trailer.length() == 0) {
                                    break;
                                }
                            }
                            break;
                        }
                        long remaining = chunk;
                        while (remaining > 0) {
                            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                            if (n < 0) {
                                throw new EOFException("chunk data");
                            }
                            fileOut.write(buf, 0, n);
                            progressBytes.addAndGet(n);
                            speedBytes.addAndGet(n);
                            total += n;
                            remaining -= n;
                        }
                        String crlf = readLine(in);
                        if (crlf == null || crlf.length() != 0) {
                            throw new IOException("bad chunk terminator");
                        }
                    }
                } else if (r.contentLength >= 0) {
                    long remaining = r.contentLength;
                    while (remaining > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                        if (n < 0) {
                            throw new EOFException("body ended early");
                        }
                        fileOut.write(buf, 0, n);
                        progressBytes.addAndGet(n);
                        speedBytes.addAndGet(n);
                        total += n;
                        remaining -= n;
                    }
                } else {
                    r.closeConn = true;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fileOut.write(buf, 0, n);
                        progressBytes.addAndGet(n);
                        speedBytes.addAndGet(n);
                        total += n;
                    }
                }
            } catch (IOException ex) {
                close();
                throw ex;
            }
            if (r.closeConn) {
                close();
            }
            return total;
        }

        private static String readLine(InputStream in) throws IOException {
            StringBuilder sb = new StringBuilder(64);
            boolean any = false;
            int b;
            while ((b = in.read()) != -1) {
                any = true;
                if (b == '\n') {
                    return sb.toString();
                }
                if (b != '\r') {
                    sb.append((char) b);
                }
                if (sb.length() > 4096) {
                    throw new IOException("header line too long");
                }
            }
            if (!any) {
                return null;
            }
            throw new EOFException("unterminated line");
        }
    }

    private boolean downloadOne(Entry e, AtomicLong progressBytes, AtomicLong speedBytes,
            AtomicBoolean abort, HttpSession session, byte[] buf) {
        File target = new File(extDir, e.relPath);
        File part = new File(extDir, e.relPath + ".part");
        if (target.isFile() && target.length() == e.size) {
            return true;
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            parent.mkdirs();
            if (!parent.isDirectory()) {
                Log.w(TAG, "mkdirs failed: " + parent);
                return false;
            }
        }
        IOException lastError = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (abort.get()) {
                return false;
            }
            long have = part.isFile() ? part.length() : 0;
            if (have > e.size) {
                progressBytes.addAndGet(-have);
                part.delete();
                have = 0;
            }
            if (have == e.size) {
                if (movePart(part, target)) {
                    return true;
                }
                progressBytes.addAndGet(-have);
                part.delete();
                have = 0;
            }
            FileOutputStream out = null;
            try {
                HttpSession.Response r = session.get(e.key, have);
                if (r.code != 200 && r.code != 206) {
                    session.close();
                    lastError = new IOException("HTTP " + r.code);
                    if (r.code == 416) {
                        progressBytes.addAndGet(-have);
                        part.delete();
                    }
                    sleepQuietly(400L * (attempt + 1));
                    continue;
                }
                boolean append;
                if (r.code == 206) {
                    append = have > 0;
                } else {
                    if (have > 0) {
                        progressBytes.addAndGet(-have);
                    }
                    append = false;
                }
                out = new FileOutputStream(part, append);
                session.copyBody(r, out, progressBytes, speedBytes, buf);
                out.flush();
                out.close();
                out = null;

                long len = part.length();
                if (len != e.size) {
                    lastError = new IOException("size mismatch: got " + len + ", expected " + e.size);
                    progressBytes.addAndGet(-len);
                    part.delete();
                    session.close();
                    sleepQuietly(300L * (attempt + 1));
                    continue;
                }
                if (movePart(part, target)) {
                    return true;
                }
                lastError = new IOException("rename failed: " + target.getAbsolutePath());
                session.close();
                sleepQuietly(300L);
            } catch (IOException ex) {
                lastError = ex;
                session.close();
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
                sleepQuietly(500L * (attempt + 1));
            }
        }
        Log.w(TAG, "download failed: " + e.key + " : " + lastError);
        return false;
    }

    private boolean movePart(File part, File target) {
        if (target.exists()) {
            target.delete();
        }
        if (part.renameTo(target)) {
            return true;
        }
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(part);
            out = new FileOutputStream(target, false);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            out.close();
            out = null;
            in.close();
            in = null;
            if (target.length() == part.length()) {
                part.delete();
                return true;
            }
        } catch (IOException e) {
            Log.w(TAG, "movePart failed", e);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
        return false;
    }

    private void copyAssetIfDifferent(String assetPath, File dest) throws IOException {
        byte[] data;
        InputStream in = getAssets().open(assetPath);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            data = bos.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        if (dest.isFile() && dest.length() == data.length) {
            byte[] current = readSmallFile(dest, data.length);
            if (Arrays.equals(current, data)) {
                return;
            }
        }
        File parent = dest.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        File tmp = new File(dest.getAbsolutePath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(data);
            out.flush();
        } finally {
            out.close();
        }
        if (dest.exists()) {
            dest.delete();
        }
        if (!tmp.renameTo(dest)) {
            FileOutputStream out2 = new FileOutputStream(dest, false);
            try {
                out2.write(data);
                out2.flush();
            } finally {
                out2.close();
            }
            tmp.delete();
        }
    }

    private byte[] readSmallFile(File file, int maxSize) {
        byte[] data = new byte[(int) file.length()];
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            if (off == data.length) {
                return data;
            }
            byte[] shorter = new byte[off];
            System.arraycopy(data, 0, shorter, 0, off);
            return shorter;
        } catch (IOException e) {
            return new byte[0];
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Switches the launcher from the setup screen to the Unity activity.
     * After this, tapping the icon starts Unity directly (same as the
     * original app) and the setup screen is no longer shown.
     */
    private void switchLauncherToGame() {
        try {
            PackageManager pm = getPackageManager();
            ComponentName setupAlias = new ComponentName(this, getPackageName() + ".SetupLauncher");
            ComponentName gameAlias = new ComponentName(this, getPackageName() + ".GameLauncher");
            pm.setComponentEnabledSetting(gameAlias,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            pm.setComponentEnabledSetting(setupAlias,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP);
            Log.i(TAG, "launcher switched to game");
        } catch (Throwable t) {
            Log.w(TAG, "launcher switch failed", t);
        }
    }

    private void launchGame() {
        try {
            switchLauncherToGame();
            // Start Unity through the GameLauncher alias, in a new task.
            // When the SetupLauncher alias is disabled, the system closes any
            // task based on that alias (including one holding Unity), so the
            // game must run in a task based on the GameLauncher alias instead.
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.setComponent(new ComponentName(this, getPackageName() + ".GameLauncher"));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            finish();
        } catch (Exception e) {
            Log.e(TAG, "launch failed", e);
            showError("ゲームを起動できませんでした: " + e.getMessage());
        }
    }

    private void setStatus(final String text) {
        runOnUiThread(new Runnable() {
            public void run() {
                statusView.setText(text);
            }
        });
    }

    private void showError(final String message) {
        Log.e(TAG, "error: " + message);
        runOnUiThread(new Runnable() {
            public void run() {
                actionMode = MODE_REPREPARE;
                statusView.setText("エラー");
                detailView.setText(message);
                actionButton.setText("再確認");
                actionButton.setEnabled(true);
                Toast.makeText(SetupActivity.this, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.US, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(Locale.US, "%.1f MB", mb);
        }
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }
}
