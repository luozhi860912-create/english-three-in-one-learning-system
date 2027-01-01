package com.fishtts.reader.trilingual;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.net.Uri;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient.FileChooserParams;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.graphics.Color;
import android.graphics.Insets;
import android.view.WindowManager;
import android.view.View;
import android.view.WindowInsets;
import android.content.res.Configuration;
import android.content.pm.PackageManager;
import android.Manifest;
import android.util.Log;

import com.chaquo.python.Python;
import com.chaquo.python.PyObject;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    static final String ACTION_STATE = "com.fishtts.reader.trilingual.PLAYBACK_STATE";
    private static final String PREF = "reader_state";
    private static final String COMPLETED_BOOK_NAMES = "completed_book_names_v1";
    private static final String BUNDLED_LIBRARY_VERSION = "bundled_library_version";
    private static volatile boolean pythonStarted = false;
    private static final int REQUEST_IMPORT_FILE = 80;
    private static final int REQUEST_EXPORT_BACKUP = 81;
    private WebView web;
    private long webFailureWindowStart;
    private int webFailureCount;
    private File booksDir;
    private volatile boolean ready = false;
    private volatile int copied = 0;
    private volatile int totalAssets = 0;
    private volatile String importMessage = "";
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final ExecutorService libraryIo = Executors.newSingleThreadExecutor();
    private final Object libraryLock = new Object();
    private final Object bundleInstallLock = new Object();
    private boolean bundleInstallRunning = false;
    private volatile String bookSnapshot = "{\"books\":[]}";
    private volatile List<String> bookRecordSnapshot = Collections.emptyList();
    private volatile Map<String, File> embeddedBookFiles = Collections.emptyMap();
    private volatile List<String> bundledBookIds = Collections.emptyList();
    private volatile Map<String, JSONObject> bundledOutputBySource = Collections.emptyMap();
    private long bookSnapshotRevision = 0;
    private long libraryRevision = 0;
    private final Object dictionaryLock = new Object();
    private volatile SQLiteDatabase offlineDictionary;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean ttsInitStarted = false;
    private ValueCallback<Uri[]> fileChooserCallback;
    private String pendingBackupJson;
    private String pendingBackupName;
    private volatile boolean englishStartupRunning = false;

    private final BroadcastReceiver playbackReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            JSONObject state = new JSONObject();
            try {
                state.put("state", intent.getStringExtra("state"));
                state.put("book", intent.getStringExtra("book"));
                state.put("index", intent.getIntExtra("index", -1));
                state.put("lang", intent.getStringExtra("lang"));
                state.put("position", intent.getIntExtra("position", 0));
                state.put("duration", intent.getIntExtra("duration", 0));
                state.put("speed", intent.getFloatExtra("speed", 1f));
                state.put("error", intent.getStringExtra("error"));
                state.put("prefetchDone", intent.getIntExtra("prefetchDone", 0));
                state.put("prefetchTotal", intent.getIntExtra("prefetchTotal", 0));
                state.put("prefetchFailed", intent.getIntExtra("prefetchFailed", 0));
                if (web != null) web.post(() -> web.evaluateJavascript("window.nativePlaybackState && window.nativePlaybackState(" + state + ")", null));
            } catch (Exception ignored) { }
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applyImmersiveMode();
        booksDir = new File(getFilesDir(), "books"); booksDir.mkdirs();
        replaceReaderWebView();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            web.post(() -> { if (!isFinishing() && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 44); });
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(playbackReceiver, new IntentFilter(ACTION_STATE), Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(playbackReceiver, new IntentFilter(ACTION_STATE));
        initializeLibrary();
    }

    @Override protected void onResume() {
        super.onResume();
        WebView current = web;
        if (current != null) {
            current.onResume();
            current.postDelayed(() -> {
                if (current == web) current.evaluateJavascript("window.nativeAppResumed && window.nativeAppResumed()", null);
            }, 250);
        }
    }

    private void replaceReaderWebView() {
        WebView next = new WebView(this);
        next.setBackgroundColor(Color.rgb(248, 250, 253));
        next.setOnApplyWindowInsetsListener((view, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top; bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop(); bottom = insets.getSystemWindowInsetBottom();
            }
            view.setPadding(0, top, 0, bottom);
            return insets;
        });
        next.getSettings().setJavaScriptEnabled(true);
        next.getSettings().setDomStorageEnabled(true);
        next.getSettings().setAllowFileAccess(true);
        next.getSettings().setAllowContentAccess(false);
        next.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileChooserCallback != null) fileChooserCallback.onReceiveValue(null);
                fileChooserCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    startActivityForResult(intent, REQUEST_IMPORT_FILE);
                    return true;
                } catch (Exception error) {
                    fileChooserCallback = null;
                    callback.onReceiveValue(null);
                    Toast.makeText(MainActivity.this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });
        next.setWebViewClient(new WebViewClient() {
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                recoverWebView(view, "页面进程已退出");
                return true;
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame()) recoverWebView(view, "阅读页面加载失败");
            }
        });
        next.addJavascriptInterface(new Bridge(), "Native");
        web = next;
        setContentView(next);
        applyImmersiveMode();
        next.loadDataWithBaseURL("http://127.0.0.1:8790/", startupHtml("正在准备内置词库和文章…"), "text/html", "UTF-8", null);
    }

    private String startupHtml(String message) {
        return "<!doctype html><html lang='zh-CN'><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1,viewport-fit=cover'><title>英语三合一学习系统</title>"
                + "<style>*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;background:#f4f7f4;color:#19392e;font-family:system-ui,'Microsoft YaHei',sans-serif;padding:24px}.card{width:min(560px,100%);background:#fff;border:1px solid #dce9e1;border-radius:24px;padding:28px;box-shadow:0 18px 50px #16362912}h1{font-size:24px;margin:0 0 12px}.msg{color:#62756b;line-height:1.7}.bar{height:8px;background:#e8eee9;border-radius:8px;overflow:hidden;margin:20px 0}.bar i{display:block;width:35%;height:100%;background:#28765b;animation:move 1.2s ease-in-out infinite alternate}@keyframes move{to{transform:translateX(190%)}}button{border:0;background:#246f56;color:#fff;border-radius:12px;padding:12px 18px;font-size:16px}</style>"
                + "<main class='card'><h1>英语三合一学习系统</h1><div class='msg' id='startupMessage'>" + message + "</div><div class='bar'><i></i></div><button id='retry' hidden onclick='Native.retryEnglishStartup()'>重试准备</button></main></html>";
    }

    private void showStartupMessage(String message, boolean failed) {
        WebView current = web;
        if (current == null) return;
        current.post(() -> {
            if (current != web) return;
            current.evaluateJavascript("(function(){var m=document.getElementById('startupMessage'),b=document.getElementById('retry');if(m)m.textContent=" + JSONObject.quote(message) + ";if(b)b.hidden=" + (!failed) + "})()", null);
        });
    }

    private void recoverWebView(WebView failed, String reason) {
        if (isFinishing() || failed != web) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - webFailureWindowStart > 60_000L) {
            webFailureWindowStart = now;
            webFailureCount = 0;
        }
        webFailureCount++;
        releaseWebView(failed);
        web = null;
        if (webFailureCount <= 2) {
            replaceReaderWebView();
            return;
        }

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER);
        page.setPadding(32, 32, 32, 32);
        page.setBackgroundColor(Color.rgb(248, 250, 253));
        TextView message = new TextView(this);
        message.setText("阅读页面暂时无法恢复（" + reason + "）。书库和学习进度仍保存在本机。可点击下方按钮重试。\n\n如果反复出现，请关闭其他占内存的应用后再打开。");
        message.setTextColor(Color.rgb(45, 55, 72));
        message.setTextSize(18);
        page.addView(message, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Button retry = new Button(this);
        retry.setText("重新打开阅读页面");
        retry.setOnClickListener(view -> {
            webFailureCount = 0;
            replaceReaderWebView();
        });
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonParams.topMargin = 24;
        page.addView(retry, buttonParams);
        setContentView(page);
        applyImmersiveMode();
    }

    private void releaseWebView(WebView view) {
        if (view == null) return;
        try { view.stopLoading(); } catch (Exception ignored) { }
        try { view.removeJavascriptInterface("Native"); } catch (Exception ignored) { }
        try { view.setWebChromeClient(null); view.setWebViewClient(null); } catch (Exception ignored) { }
        if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
        try { view.destroy(); } catch (Exception ignored) { }
    }

    private void applyImmersiveMode() {
        try {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            getWindow().setStatusBarColor(Color.rgb(255, 255, 255));
            getWindow().setNavigationBarColor(Color.rgb(255, 255, 255));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } catch (RuntimeException ignored) {
            try { getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE); } catch (RuntimeException ignoredAgain) { }
        }
    }

    private void initializeTtsIfNeeded() {
        if (tts != null || ttsInitStarted) return;
        ttsInitStarted = true;
        try { tts = new TextToSpeech(this, status -> { ttsReady = status == TextToSpeech.SUCCESS; }); }
        catch (RuntimeException ignored) { tts = null; ttsReady = false; ttsInitStarted = false; }
    }

    private void promptBackgroundPlaybackAllowance() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power == null || power.isIgnoringBatteryOptimizations(getPackageName())) return;
        SharedPreferences prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        if (prefs.getBoolean("background_battery_prompted", false)) return;
        prefs.edit().putBoolean("background_battery_prompted", true).apply();
        runOnUiThread(() -> {
            if (isFinishing()) return;
            new AlertDialog.Builder(MainActivity.this)
                    .setTitle("允许熄屏持续播放")
                    .setMessage("FishTTS 会用媒体播放服务和前台通知维持播放。为减少三星省电策略在熄屏后暂停服务，请允许应用不受电池优化限制；也可稍后在系统电池设置中设为“不受限制”。")
                    .setPositiveButton("打开系统授权", (dialog, which) -> {
                        try {
                            Intent request = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(request);
                        } catch (Exception unavailable) {
                            try {
                                Intent details = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:" + getPackageName()));
                                startActivity(details);
                            } catch (Exception ignored) { }
                        }
                    })
                    .setNegativeButton("稍后", null)
                    .show();
        });
    }

    private void deleteBookAudio(String id) {
        File dir = new File(getFilesDir(), "tts-audio"); File[] files = dir.listFiles(); if (files == null) return;
        String prefix = hash(id) + "_"; for (File file : files) if (file.getName().startsWith(prefix)) file.delete();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveMode();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersiveMode();
        if (web != null) web.post(() -> web.evaluateJavascript("window.dispatchEvent(new Event('resize'))", null));
    }

    private void initializeLibrary() {
        ready = true;
        copied = 0;
        totalAssets = 1;
        importMessage = "文章保留在 APK 内，正在准备本机词库与学习服务…";
        publishLibraryProgress();
        libraryIo.execute(() -> {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception ignored) { }
            prepareEnglishRuntime();
        });
    }

    private void prepareEnglishRuntime() {
        if (englishStartupRunning) return;
        englishStartupRunning = true;
        File runtime = new File(getFilesDir(), "english_runtime");
        File runtimeData = new File(runtime, "data");
        File runtimeWeb = new File(runtime, "web");
        File runtimeDictionary = new File(runtime, "dictionary");
        try {
            runtimeData.mkdirs(); runtimeWeb.mkdirs(); runtimeDictionary.mkdirs();
            File seed = new File(runtimeData, "learning.sqlite3");
            if (!seed.isFile()) copyAsset("migration/english_learning.sqlite3", seed, 5_033_984L, false);
            File source = new File(runtimeDictionary, "study.sqlite3");
            if (!source.isFile() || source.length() != 7_542_034_432L) {
                File interrupted = new File(source.getAbsolutePath() + ".part");
                if (interrupted.exists() && !interrupted.delete())
                    throw new java.io.IOException("无法清理上次中断的词库导入临时文件，请重启手机后重试。");
                android.os.StatFs storage = new android.os.StatFs(getFilesDir().getAbsolutePath());
                long missing = Math.max(0L, 7_542_034_432L - (source.isFile() ? source.length() : 0L));
                long available = storage.getAvailableBytes();
                if (available < missing + 256L * 1024 * 1024)
                    throw new java.io.IOException("手机可用空间不足（当前 " + String.format(Locale.ROOT, "%.2f", available / (1024d * 1024 * 1024))
                            + " GiB；首次安装词库需要约 7.1 GiB 加 256 MiB 临时空间）。清理空间后重新打开应用即可继续。");
                copied = 0; totalAssets = 1; importMessage = "正在安装内置 1321 万条词库数据（7.1 GiB）…"; publishLibraryProgress();
                copyDictionaryDatabase(source);
            }
            copyAsset("runtime/server.py", new File(runtime, "server.py"), 0L, true);
            copyAsset("runtime/article_dictionary.py", new File(runtime, "article_dictionary.py"), 0L, true);
            copyAsset("runtime/wav_validation.py", new File(runtime, "wav_validation.py"), 0L, true);
            copyAsset("runtime/learning_asset_protocol.py", new File(runtime, "learning_asset_protocol.py"), 0L, true);
            copyAsset("runtime/offline_audio.py", new File(runtime, "offline_audio.py"), 0L, true);
            copyAsset("runtime/web/index.html", new File(runtimeWeb, "index.html"), 0L, true);
            copyAsset("runtime/web/app.js", new File(runtimeWeb, "app.js"), 0L, true);
            copyAsset("runtime/web/styles.css", new File(runtimeWeb, "styles.css"), 0L, true);
            copyAsset("bundled_output_manifest.json", new File(runtime, "bundled_output_manifest.json"), 0L, true);
            openOfflineDictionary();
            JSONObject config = new JSONObject();
            config.put("port", 8790);
            config.put("word_database", source.getAbsolutePath());
            config.put("article_dictionary", new File(new File(getFilesDir(), "dictionary"), "offline-v3.db").getAbsolutePath());
            config.put("fish_manifest", new File(runtime, "bundled_output_manifest.json").getAbsolutePath());
            config.put("fish_source_root", booksDir.getAbsolutePath());
            config.put("learning_root", new File(getFilesDir(), "learning-assets").getAbsolutePath());
            config.put("apk_path", getPackageCodePath());
            writeAtomic(new File(runtime, "config.json"), config.toString().getBytes(StandardCharsets.UTF_8));

            importMessage = "词库与文章已安装，正在启动本机学习服务…"; copied = 1; totalAssets = 1; publishLibraryProgress();
            synchronized (MainActivity.class) {
                if (!pythonStarted) {
                    if (!Python.isStarted()) Python.start(new AndroidPlatform(getApplicationContext()));
                    Python python = Python.getInstance();
                    python.getModule("sys").get("path").callAttr("insert", 0, runtime.getAbsolutePath());
                    PyObject startup = python.getModule("server").callAttr("start_background_checked");
                    String startupError = startup.toString();
                    if (!startupError.isEmpty()) {
                        Log.e("EnglishThreeInOne", "Embedded Python startup traceback:\n" + startupError);
                        throw new IllegalStateException("本机学习服务启动失败：" + startupError);
                    }
                    pythonStarted = true;
                }
            }
            boolean online = false;
            for (int attempt = 0; attempt < 240 && !isFinishing(); attempt++) {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) new URL("http://127.0.0.1:8790/api/health").openConnection();
                    connection.setConnectTimeout(800); connection.setReadTimeout(1500);
                    if (connection.getResponseCode() == 200) { online = true; break; }
                } catch (Exception ignored) { }
                finally { if (connection != null) connection.disconnect(); }
                showStartupMessage("正在启动本机学习服务…（" + (attempt + 1) + "）", false);
                try { Thread.sleep(500); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
            }
            if (!online) throw new java.io.IOException("本机学习服务启动超时，请检查剩余存储空间后重试。");
            importMessage = "词库、文章和学习数据库已就绪"; copied = 1; totalAssets = 1; publishLibraryProgress();
            WebView current = web;
            if (current != null) current.post(() -> { if (current == web) current.loadUrl("http://127.0.0.1:8790/"); });
        } catch (Exception error) {
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            Log.e("EnglishThreeInOne", "Android learning app preparation failed", error);
            importMessage = "准备失败：" + message;
            publishLibraryProgress();
            showStartupMessage(importMessage, true);
        } finally { englishStartupRunning = false; }
    }

    private void copyAsset(String assetPath, File destination, long expectedLength, boolean replace) throws java.io.IOException {
        if (!replace && destination.isFile() && destination.length() >= expectedLength) return;
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new java.io.IOException("无法创建应用数据目录：" + parent);
        File part = new File(destination.getAbsolutePath() + ".part");
        long total = 0; byte[] buffer = new byte[1024 * 1024];
        try (InputStream input = getAssets().open(assetPath); OutputStream output = new FileOutputStream(part)) {
            int n;
            while ((n = input.read(buffer)) != -1) {
                output.write(buffer, 0, n); total += n;
                if (total >= 7L * 1024 * 1024 && total % (64L * 1024 * 1024) < buffer.length) {
                    importMessage = "正在安装内置词库 " + String.format(Locale.ROOT, "%.1f", total / (1024d * 1024 * 1024)) + " / 7.0 GiB…";
                    publishLibraryProgress();
                }
            }
            output.flush();
            if (expectedLength > 0 && total != expectedLength) throw new java.io.IOException("内置资源长度校验失败：" + assetPath);
            ((FileOutputStream)output).getFD().sync();
        } catch (Exception error) {
            part.delete();
            if (error instanceof java.io.IOException) throw (java.io.IOException) error;
            throw new java.io.IOException("复制内置资源失败：" + assetPath, error);
        }
        try { java.nio.file.Files.move(part.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        catch (Exception error) { part.delete(); throw new java.io.IOException("保存内置资源失败：" + assetPath, error); }
    }

    private void copyDictionaryDatabase(File destination) throws java.io.IOException {
        ArrayList<String> chunks = new ArrayList<>();
        for (String name : getAssets().list("dictionary")) {
            if (name.matches("study\\.sqlite3\\.part\\d{3}")) chunks.add(name);
        }
        Collections.sort(chunks);
        if (chunks.isEmpty()) throw new java.io.IOException("APK 内置词库分块缺失，请重新安装 APK");
        String expectedHash;
        try (InputStream input = getAssets().open("dictionary/study.sqlite3.chunks.sha256")) {
            expectedHash = new String(readBytes(input), StandardCharsets.US_ASCII).trim();
        }
        if (!expectedHash.matches("[0-9a-f]{64}")) throw new java.io.IOException("APK 词库校验信息无效");
        File part = new File(destination.getAbsolutePath() + ".part");
        java.security.MessageDigest digest;
        try { digest = java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
        long written = 0; byte[] buffer = new byte[1024 * 1024];
        try (FileOutputStream output = new FileOutputStream(part)) {
            for (String chunk : chunks) {
                try (InputStream input = getAssets().open("dictionary/" + chunk)) {
                    int n;
                    while ((n = input.read(buffer)) != -1) {
                        output.write(buffer, 0, n); digest.update(buffer, 0, n); written += n;
                        if (written % (64L * 1024 * 1024) < buffer.length) {
                            importMessage = "正在还原词库 " + String.format(Locale.ROOT, "%.1f", written / (1024d * 1024 * 1024)) + " / 7.0 GiB…";
                            publishLibraryProgress();
                        }
                    }
                }
            }
            output.getFD().sync();
        } catch (Exception error) {
            part.delete();
            if (error instanceof java.io.IOException) throw (java.io.IOException) error;
            throw new java.io.IOException("读取 APK 内置词库数据块失败", error);
        }
        if (written != 7_542_034_432L || !hex(digest.digest()).equals(expectedHash)) {
            part.delete();
            throw new java.io.IOException("还原后的词库数据库校验失败");
        }
        try { java.nio.file.Files.move(part.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        catch (Exception error) { part.delete(); throw new java.io.IOException("无法保存内置词库数据库", error); }
    }

    private void writeAtomic(File destination, byte[] data) throws java.io.IOException {
        File part = new File(destination.getAbsolutePath() + ".part");
        try (FileOutputStream output = new FileOutputStream(part)) { output.write(data); output.getFD().sync(); }
        try { java.nio.file.Files.move(part.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        catch (Exception error) { part.delete(); throw new java.io.IOException("写入运行配置失败", error); }
    }

    private void retryEnglishRuntime() {
        if (englishStartupRunning) return;
        libraryIo.execute(this::prepareEnglishRuntime);
    }

    private JSONObject readBundledOutputManifest() throws java.io.IOException {
        try (InputStream input = getAssets().open("bundled_output_manifest.json")) {
            JSONObject manifest = new JSONObject(new String(readBytes(input), StandardCharsets.UTF_8));
            if (manifest.optInt("format", 0) != 2 || manifest.optInt("books", 0) <= 0)
                throw new java.io.IOException("APK 内置书库清单版本或 TXT 数量无效");
            return manifest;
        } catch (java.io.IOException e) { throw e; }
        catch (Exception e) { throw new java.io.IOException("无法读取 APK 内置书库清单，请重新安装 APK", e); }
    }

    private File embeddedBookFile(String id) {
        String digest = hash(id);
        return new File(new File(new File(booksDir, ".embedded"), digest.substring(0, 2)), digest + ".txt");
    }

    private Map<String, JSONObject> bundledOutputIndex() throws java.io.IOException {
        Map<String, JSONObject> cached = bundledOutputBySource;
        if (!cached.isEmpty()) return cached;
        synchronized (bundleInstallLock) {
            cached = bundledOutputBySource;
            if (!cached.isEmpty()) return cached;
            JSONObject manifest = readBundledOutputManifest();
            JSONArray files = manifest.optJSONArray("files");
            if (files == null || files.length() != manifest.optInt("books", 0))
                throw new java.io.IOException("APK 内置书库清单不完整，请重新安装 APK");
            HashMap<String, JSONObject> index = new HashMap<>(files.length() * 2);
            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.optJSONObject(i);
                if (item == null) continue;
                String source = item.optString("sourcePath", "");
                String archive = item.optString("archivePath", "");
                if (source.isEmpty() || archive.isEmpty() || !source.equals(safeBookPath(source))
                        || !archive.equals(safeBookPath(archive)) || !source.toLowerCase(Locale.ROOT).endsWith(".txt")
                        || !archive.toLowerCase(Locale.ROOT).endsWith(".txt")) continue;
                index.put(source, item);
            }
            if (index.isEmpty()) throw new java.io.IOException("APK 内置书库清单没有可读取的文章");
            bundledOutputBySource = Collections.unmodifiableMap(index);
            return bundledOutputBySource;
        }
    }

    private void ensureBundledArticle(String sourcePath) throws java.io.IOException {
        String safeSource = safeBookPath(sourcePath);
        if (safeSource == null || !safeSource.equals(sourcePath) || !safeSource.toLowerCase(Locale.ROOT).endsWith(".txt"))
            throw new java.io.IOException("文章路径无效");
        JSONObject item = bundledOutputIndex().get(safeSource);
        if (item == null) throw new java.io.IOException("这篇文章不在当前 APK 内置书库中");
        String id = "output/" + safeSource;
        SharedPreferences preferences = getSharedPreferences(PREF, MODE_PRIVATE);
        if (preferences.getBoolean("deleted_" + hash(id), false))
            throw new java.io.IOException("这篇文章已从本机书库移除，请先重新导入文章");
        String archivePath = item.optString("archivePath", "");
        String expectedHash = item.optString("sha256", "");
        long expectedSize = item.optLong("size", -1);
        if (!expectedHash.matches("[0-9a-f]{64}") || expectedSize <= 0)
            throw new java.io.IOException("APK 内置文章校验信息无效");
        boolean embedded = requiresEmbeddedStorage(safeSource);
        File destination = (embedded ? embeddedBookFile(id) : new File(booksDir, id.replace('/', File.separatorChar))).getCanonicalFile();
        File root = booksDir.getCanonicalFile();
        if (!destination.toPath().startsWith(root.toPath())) throw new java.io.IOException("文章路径超出书库目录");
        if (isCurrentBundledBook(destination, expectedHash)) {
            if (embedded && !id.equals(readEmbeddedBookId(destination))) writeEmbeddedBookId(destination, id);
            return;
        }
        android.os.StatFs storage = new android.os.StatFs(getFilesDir().getAbsolutePath());
        if (storage.getAvailableBytes() < expectedSize + 64L * 1024 * 1024)
            throw new java.io.IOException("手机剩余空间不足，无法恢复这篇文章");
        File parent = destination.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs()))
            throw new java.io.IOException("无法创建文章目录");
        File part = new File(destination.getAbsolutePath() + ".part");
        part.delete();
        java.security.MessageDigest digest;
        try { digest = java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
        byte[] buffer = new byte[64 * 1024], head = new byte[16 * 1024];
        int headSize = 0; long written = 0;
        try (InputStream input = getAssets().open("bundled_output/" + archivePath);
             OutputStream output = new FileOutputStream(part)) {
            int n;
            while ((n = input.read(buffer)) != -1) {
                output.write(buffer, 0, n); digest.update(buffer, 0, n); written += n;
                int copy = Math.min(n, head.length - headSize);
                if (copy > 0) { System.arraycopy(buffer, 0, head, headSize, copy); headSize += copy; }
            }
            output.flush();
            ((FileOutputStream) output).getFD().sync();
        } catch (Exception error) {
            part.delete();
            if (error instanceof java.io.IOException) throw (java.io.IOException) error;
            throw new java.io.IOException("读取 APK 内置文章失败", error);
        }
        String prefix = new String(head, 0, headSize, StandardCharsets.UTF_8);
        if (written != expectedSize || !hex(digest.digest()).equals(expectedHash)
                || !prefix.contains("[[FTTS:FORMAT=1]]") || !prefix.contains("[[FTTS:LANGS=zh,en,de]]")
                || !prefix.contains("[[FTTS:UNIT=")) {
            part.delete();
            throw new java.io.IOException("APK 内置文章校验失败，文章未写入书库");
        }
        boolean replaced = destination.isFile();
        new File(destination.getAbsolutePath() + ".ok").delete();
        try { java.nio.file.Files.move(part.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        catch (Exception error) { part.delete(); throw new java.io.IOException("无法保存恢复后的文章", error); }
        try (OutputStream marker = new FileOutputStream(destination.getAbsolutePath() + ".ok")) {
            marker.write(expectedHash.getBytes(StandardCharsets.US_ASCII));
        }
        if (embedded) writeEmbeddedBookId(destination, id);
        File index = new File(new File(getFilesDir(), ".indexes"), hash(id) + ".bin");
        if (index.isFile()) index.delete();
        if (replaced) deleteBookAudio(id);
    }

    private boolean requiresEmbeddedStorage(String relativePath) {
        for (String component : relativePath.split("/")) {
            if (component.getBytes(StandardCharsets.UTF_8).length > 180) return true;
        }
        return false;
    }

    private void writeEmbeddedBookId(File book, String id) throws java.io.IOException {
        File metadata = new File(book.getAbsolutePath() + ".path");
        File part = new File(metadata.getAbsolutePath() + ".part");
        try (OutputStream output = new FileOutputStream(part)) { output.write(id.getBytes(StandardCharsets.UTF_8)); }
        try { java.nio.file.Files.move(part.toPath(), metadata.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        catch (Exception e) { part.delete(); throw new java.io.IOException("无法保存书名分类映射：" + id, e); }
    }

    private String readEmbeddedBookId(File book) {
        File metadata = new File(book.getAbsolutePath() + ".path");
        try (InputStream input = new java.io.FileInputStream(metadata)) {
            String id = new String(readBytes(input), StandardCharsets.UTF_8).trim();
            String safe = safeBookPath(id);
            return safe != null && safe.equals(id) && safe.toLowerCase(Locale.ROOT).endsWith(".txt") ? safe : null;
        } catch (Exception ignored) { return null; }
    }

    private void installBundledOutput() throws java.io.IOException {
        SharedPreferences preferences = getSharedPreferences(PREF, MODE_PRIVATE);
        JSONObject manifest = readBundledOutputManifest();
        int expectedBooks = manifest.optInt("books", 0);
        JSONArray manifestFiles = manifest.optJSONArray("files");
        totalAssets = expectedBooks;
        copied = 0;
        importMessage = "正在后台解析并校验书库清单…";
        publishLibraryProgress();
        if (manifestFiles == null || manifestFiles.length() != expectedBooks)
            throw new java.io.IOException("APK 内置书库映射清单不完整，请重新安装 APK");
        HashSet<String> seenArchive = new HashSet<>(expectedBooks * 2);
        HashSet<String> seenSource = new HashSet<>(expectedBooks * 2);
        ArrayList<String> manifestBookIds = new ArrayList<>(expectedBooks);
        ArrayList<JSONObject> filesBySize = new ArrayList<>(expectedBooks);
        for (int i = 0; i < manifestFiles.length(); i++) {
            JSONObject item = manifestFiles.optJSONObject(i);
            String archivePath = item == null ? null : item.optString("archivePath", null);
            String sourcePath = item == null ? null : item.optString("sourcePath", null);
            String sha256 = item == null ? "" : item.optString("sha256", "");
            String safeArchivePath = safeBookPath(archivePath);
            String safeSourcePath = safeBookPath(sourcePath);
            if (safeArchivePath == null || safeSourcePath == null || !safeArchivePath.equals(archivePath) || !safeSourcePath.equals(sourcePath)
                    || !safeArchivePath.toLowerCase(Locale.ROOT).endsWith(".txt") || !safeSourcePath.toLowerCase(Locale.ROOT).endsWith(".txt")
                    || !sha256.matches("[0-9a-f]{64}") || !seenArchive.add(safeArchivePath) || !seenSource.add(safeSourcePath))
                throw new java.io.IOException("APK 内置书库映射清单包含无效路径");
            manifestBookIds.add("output/" + safeSourcePath);
            filesBySize.add(item);
            copied = i + 1;
            if (copied % 1000 == 0 || copied == expectedBooks) {
                importMessage = "正在校验书库清单 " + copied + " / " + expectedBooks;
                publishLibraryProgress();
            }
        }
        filesBySize.sort((left, right) -> Long.compare(left.optLong("size", Long.MAX_VALUE), right.optLong("size", Long.MAX_VALUE)));
        bundledBookIds = Collections.unmodifiableList(manifestBookIds);
        totalAssets = expectedBooks;
        copied = 0;
        ready = true;
        importMessage = "书库目录已打开，正在后台导入书籍…";
        rebuildBookSnapshot();
        publishLibraryProgress();
        publishBooksChanged();
        int apkVersion = BuildConfig.VERSION_CODE;
        if (preferences.getInt(BUNDLED_LIBRARY_VERSION, 0) == apkVersion) {
            copied = expectedBooks;
            importMessage = "APK 内置书库已就绪：" + expectedBooks + " 本";
            publishLibraryProgress();
            return;
        }
        File canonicalBooks = booksDir.getCanonicalFile();
        ArrayList<File> previousBooks = new ArrayList<>();
        collectFiles(booksDir, previousBooks);
        File embeddedRoot = new File(booksDir, ".embedded").getCanonicalFile();
        HashMap<String, String> oldNames = new HashMap<>();
        HashSet<String> duplicateNames = new HashSet<>();
        for (File file : previousBooks) {
            File canonical = file.getCanonicalFile();
            String oldId = canonical.toPath().startsWith(embeddedRoot.toPath()) ? readEmbeddedBookId(file)
                    : canonicalBooks.toPath().relativize(canonical.toPath()).toString().replace(File.separatorChar, '/');
            if (oldId == null) continue;
            String name = completionNameKey(new File(oldId).getName());
            if (oldNames.putIfAbsent(name, oldId) != null) duplicateNames.add(name);
        }
        HashSet<String> newNames = new HashSet<>(), duplicateNewNames = new HashSet<>();
        for (String id : manifestBookIds) {
            String name = completionNameKey(new File(id).getName());
            if (!newNames.add(name)) duplicateNewNames.add(name);
        }
        HashMap<String, File> targets = new HashMap<>(expectedBooks * 2);
        int added = 0, updated = 0, removed = 0;
        copied = 0; totalAssets = expectedBooks; importMessage = "书库清单已就绪，正在后台导入书籍…"; publishLibraryProgress();
        android.os.StatFs storage = new android.os.StatFs(getFilesDir().getAbsolutePath());
        long bytesSinceSpaceCheck = 0;
        byte[] buffer = new byte[64 * 1024];
        for (int i = 0; i < manifestFiles.length(); i++) {
            JSONObject item = filesBySize.get(i);
            String archivePath = item.optString("archivePath");
            String sourcePath = item.optString("sourcePath");
            String expectedHash = item.optString("sha256");
            long expectedSize = item.optLong("size", -1);
            String id = "output/" + sourcePath;
            String bookHash = hash(id);
            String nameKey = completionNameKey(new File(sourcePath).getName());
            String oldId = oldNames.get(nameKey);
            if (oldId != null && !oldId.equals(id) && !duplicateNames.contains(nameKey) && !duplicateNewNames.contains(nameKey)) {
                String oldHash = hash(oldId);
                if (!preferences.contains("p_" + bookHash + "_i") && preferences.contains("p_" + oldHash + "_i")) {
                    preferences.edit().putInt("p_" + bookHash + "_i", preferences.getInt("p_" + oldHash + "_i", 0))
                            .putInt("p_" + bookHash + "_l", preferences.getInt("p_" + oldHash + "_l", 0)).commit();
                }
                if (!preferences.contains("completed_count_" + bookHash) && preferences.contains("completed_count_" + oldHash))
                    preferences.edit().putInt("completed_count_" + bookHash, preferences.getInt("completed_count_" + oldHash, 0)).commit();
                if (oldId.equals(preferences.getString("last_book", ""))) preferences.edit().putString("last_book", id).commit();
            }
            boolean embedded = requiresEmbeddedStorage(sourcePath);
            File out = embedded ? embeddedBookFile(id).getCanonicalFile()
                    : new File(booksDir, id.replace('/', File.separatorChar)).getCanonicalFile();
            if (!out.toPath().startsWith(canonicalBooks.toPath())) throw new java.io.IOException("APK 内置书籍路径无效：" + sourcePath);
            targets.put(id, out);
            if (preferences.contains("deleted_" + bookHash)) preferences.edit().remove("deleted_" + bookHash).apply();
            boolean contentChanged = !isCurrentBundledBook(out, expectedHash);
            if (!contentChanged) {
                if (embedded && !id.equals(readEmbeddedBookId(out))) writeEmbeddedBookId(out, id);
                copied++;
                if (copied % 25 == 0 || copied == expectedBooks) publishLibraryProgress();
                if (copied == 10 || copied % 100 == 0) publishBookSnapshotBatch();
                continue;
            }
            File parent = out.getParentFile();
            if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) throw new java.io.IOException("无法创建内置分类目录：" + sourcePath);
            boolean replacing = out.isFile() && isValidMarkedBook(out);
            File part = new File(out.getAbsolutePath() + ".part");
            part.delete();
            java.security.MessageDigest digest;
            try { digest = java.security.MessageDigest.getInstance("SHA-256"); }
            catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
            byte[] head = new byte[16 * 1024]; int headSize = 0; long written = 0;
            try (InputStream input = getAssets().open("bundled_output/" + archivePath);
                 OutputStream stream = new FileOutputStream(part)) {
                int n;
                while ((n = input.read(buffer)) != -1) {
                    if (bytesSinceSpaceCheck == 0 || bytesSinceSpaceCheck >= 8L * 1024 * 1024) {
                        if (storage.getAvailableBytes() < n + 64L * 1024 * 1024)
                            throw new java.io.IOException("手机可用空间不足，APK 内置书库同步已暂停");
                        bytesSinceSpaceCheck = 0;
                    }
                    stream.write(buffer, 0, n); digest.update(buffer, 0, n); written += n; bytesSinceSpaceCheck += n;
                    int copy = Math.min(n, head.length - headSize);
                    if (copy > 0) { System.arraycopy(buffer, 0, head, headSize, copy); headSize += copy; }
                }
            } catch (Exception e) {
                part.delete();
                if (e instanceof java.io.IOException) throw (java.io.IOException)e;
                throw new java.io.IOException("读取 APK 内置 TXT 失败：" + sourcePath, e);
            }
            String prefix = new String(head, 0, headSize, StandardCharsets.UTF_8);
            if (written != expectedSize || !hex(digest.digest()).equals(expectedHash)) {
                part.delete(); throw new java.io.IOException("APK 内置 TXT 校验失败：" + sourcePath);
            }
            if (!prefix.contains("[[FTTS:FORMAT=1]]") || !prefix.contains("[[FTTS:LANGS=zh,en,de]]") || !prefix.contains("[[FTTS:UNIT=")) {
                part.delete(); throw new java.io.IOException("APK 内置 TXT 标记错误：" + sourcePath);
            }
            new File(out.getAbsolutePath() + ".ok").delete();
            try { java.nio.file.Files.move(part.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
            catch (Exception e) { part.delete(); throw new java.io.IOException("无法保存 APK 内置 TXT：" + sourcePath, e); }
            try (OutputStream marker = new FileOutputStream(out.getAbsolutePath() + ".ok")) {
                marker.write(expectedHash.getBytes(StandardCharsets.US_ASCII));
            }
            if (embedded) writeEmbeddedBookId(out, id);
            new File(new File(getFilesDir(), ".indexes"), bookHash + ".bin").delete();
            if (contentChanged) deleteBookAudio(id);
            if (replacing) updated++; else added++;
            copied++;
            if (copied % 25 == 0 || copied == expectedBooks) publishLibraryProgress();
            if (copied == 10 || copied % 100 == 0) publishBookSnapshotBatch();
        }

        ArrayList<File> existingBooks = new ArrayList<>();
        collectFiles(booksDir, existingBooks);
        SharedPreferences.Editor cleanup = preferences.edit();
        for (File file : existingBooks) {
            File canonical = file.getCanonicalFile();
            boolean isEmbedded = canonical.toPath().startsWith(embeddedRoot.toPath());
            String id = isEmbedded ? readEmbeddedBookId(file)
                    : canonicalBooks.toPath().relativize(canonical.toPath()).toString().replace(File.separatorChar, '/');
            File wanted = id == null ? null : targets.get(id);
            if (wanted != null && wanted.getCanonicalFile().equals(canonical)) continue;
            if (!file.delete() && file.exists()) throw new java.io.IOException("无法删除新版 APK 书库中不存在的旧书：" + (id == null ? file.getName() : id));
            new File(file.getAbsolutePath() + ".ok").delete(); new File(file.getAbsolutePath() + ".path").delete();
            if (id != null) {
                String oldHash = hash(id);
                new File(new File(getFilesDir(), ".indexes"), oldHash + ".bin").delete();
                deleteBookAudio(id);
                cleanup.remove("deleted_" + oldHash);
            }
            removed++;
        }
        if (!cleanup.remove("zip_imported_book_hashes_v1").putInt(BUNDLED_LIBRARY_VERSION, apkVersion).commit())
            throw new java.io.IOException("无法保存 APK 书库同步记录");
        importMessage = "APK 内置书库同步完成：已检查 " + copied + " / " + expectedBooks + " 本，新增或更新 " + (added + updated) + " 本，清理旧书 " + removed + " 本";
    }

    private boolean isCurrentBundledBook(File book, String expectedHash) {
        if (!book.isFile() || !isValidMarkedBook(book)) return false;
        try (InputStream input = new java.io.FileInputStream(book.getAbsolutePath() + ".ok")) {
            return expectedHash.equals(new String(readBytes(input), StandardCharsets.US_ASCII).trim());
        } catch (Exception ignored) { return false; }
    }

    private String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) value.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return value.toString();
    }

    private void publishBookSnapshotBatch() {
        rebuildBookSnapshot();
        publishBooksChanged();
    }

    private void publishBooksChanged() {
        if (web != null) web.post(() -> web.evaluateJavascript("window.booksChanged && window.booksChanged()", null));
    }

    private void publishLibraryProgress() {
        if (web == null) return;
        JSONObject data = new JSONObject();
        try { data.put("ready", ready); data.put("copied", copied); data.put("total", totalAssets); data.put("message", importMessage); }
        catch (Exception ignored) { }
        runOnUiThread(() -> web.evaluateJavascript("window.libraryStatus && window.libraryStatus(" + data + ")", null));
        showStartupMessage(importMessage, importMessage.startsWith("准备失败："));
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_IMPORT_FILE) {
            if (fileChooserCallback != null) {
                Uri[] result = resultCode == RESULT_OK && data != null ? FileChooserParams.parseResult(resultCode, data) : null;
                fileChooserCallback.onReceiveValue(result);
                fileChooserCallback = null;
            }
            return;
        }
        if (requestCode == REQUEST_EXPORT_BACKUP) {
            String json = pendingBackupJson, name = pendingBackupName;
            pendingBackupJson = null; pendingBackupName = null;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                backupSaved(false, "已取消保存");
                return;
            }
            Uri uri = data.getData();
            io.execute(() -> {
                boolean ok = false; String error = "";
                try (OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                    if (output == null) throw new java.io.IOException("无法写入所选文件");
                    output.write(json.getBytes(StandardCharsets.UTF_8)); output.flush(); ok = true;
                } catch (Exception e) { error = e.getMessage() == null ? "保存备份失败" : e.getMessage(); }
                backupSaved(ok, error);
            });
        }
    }

    private void backupSaved(boolean ok, String error) {
        WebView current = web;
        if (current != null) current.post(() -> current.evaluateJavascript("window.nativeBackupSaved && window.nativeBackupSaved(" + ok + "," + JSONObject.quote(error) + ")", null));
    }

    @Override protected void onDestroy() {
        try { unregisterReceiver(playbackReceiver); } catch (Exception ignored) { }
        if (tts != null) { tts.stop(); tts.shutdown(); }
        releaseWebView(web);
        web = null;
        libraryIo.shutdownNow(); io.shutdownNow(); super.onDestroy();
    }

    private JSONObject listBooks() {
        JSONObject result = new JSONObject(); JSONArray books = new JSONArray();
        HashMap<String, File> embedded = new HashMap<>();
        ArrayList<JSONObject> sorted = new ArrayList<>();
        Set<String> includedIds = new HashSet<>();
        int invalid = 0, visibleCandidates = 0;
        for (String id : bundledBookIds) {
            try {
                String name = new File(id).getName().replaceFirst("(?i)\\.txt$", "");
                String sourcePath = id.substring("output/".length());
                boolean isEmbedded = requiresEmbeddedStorage(sourcePath);
                File file = isEmbedded ? embeddedBookFile(id) : new File(booksDir, id);
                if (getSharedPreferences(PREF, MODE_PRIVATE).getBoolean("deleted_" + hash(id), false)) continue;
                visibleCandidates++;
                if (!isValidMarkedBook(file)) { invalid++; continue; }
                JSONObject item = new JSONObject();
                item.put("id", id); item.put("name", name); item.put("size", file.length()); item.put("completed", completedCount(id));
                sorted.add(item);
                includedIds.add(id);
                if (isEmbedded) embedded.put(id, file);
            } catch (Exception ignored) { invalid++; }
        }
        // If the manifest index and the private files directory disagree, recover the
        // logical paths from stored files so one stale index cannot blank the library.
        if (sorted.isEmpty()) {
            ArrayList<File> storedBooks = new ArrayList<>();
            collectFiles(booksDir, storedBooks);
            File embeddedRoot = new File(booksDir, ".embedded");
            for (File file : storedBooks) {
                try {
                    boolean isEmbedded = file.getCanonicalPath().startsWith(embeddedRoot.getCanonicalPath() + File.separator);
                    String id = isEmbedded ? readEmbeddedBookId(file)
                            : booksDir.getCanonicalFile().toPath().relativize(file.getCanonicalFile().toPath())
                                    .toString().replace(File.separatorChar, '/');
                    if (id == null || !id.startsWith("output/") || !includedIds.add(id)
                            || !isValidMarkedBook(file)) continue;
                    String name = new File(id).getName().replaceFirst("(?i)\\.txt$", "");
                    if (getSharedPreferences(PREF, MODE_PRIVATE).getBoolean("deleted_" + hash(id), false)) continue;
                    JSONObject item = new JSONObject();
                    item.put("id", id); item.put("name", name); item.put("size", file.length()); item.put("completed", completedCount(id));
                    sorted.add(item);
                    if (isEmbedded) embedded.put(id, file);
                } catch (Exception ignored) { }
            }
        }
        sorted.sort((a, b) -> {
            int byName = String.CASE_INSENSITIVE_ORDER.compare(a.optString("name"), b.optString("name"));
            return byName != 0 ? byName : String.CASE_INSENSITIVE_ORDER.compare(a.optString("id"), b.optString("id"));
        });
        for (JSONObject item : sorted) books.put(item);
        embeddedBookFiles = Collections.unmodifiableMap(embedded);
        String message = sorted.isEmpty() && visibleCandidates > 0
                ? "内置书库清单有 " + visibleCandidates + " 本，但本机没有找到有效 TXT（无效 " + invalid + " 条）；请重试同步 APK 书库"
                : importMessage;
        try {
            result.put("ready", ready); result.put("count", books.length()); result.put("books", books);
            result.put("copied", copied); result.put("total", totalAssets); result.put("message", message);
        } catch (Exception ignored) { }
        return result;
    }

    private void collectFiles(File root, List<File> output) {
        File[] children = root.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) collectFiles(child, output);
            else if (child.isFile() && child.getName().toLowerCase(Locale.ROOT).endsWith(".txt")) output.add(child);
        }
    }
    private void rebuildBookSnapshot() {
        for (;;) {
            long revision;
            synchronized (libraryLock) { revision = libraryRevision; }
            String snapshot = listBooks().toString();
            synchronized (libraryLock) {
                if (revision != libraryRevision) continue;
                bookSnapshot = snapshot;
                ArrayList<String> records = new ArrayList<>();
                try {
                    JSONArray entries = new JSONObject(snapshot).optJSONArray("books");
                    if (entries != null) for (int i = 0; i < entries.length(); i++) {
                        JSONObject entry = entries.optJSONObject(i);
                        if (entry != null) records.add(entry.toString());
                    }
                } catch (Exception ignored) { }
                bookRecordSnapshot = Collections.unmodifiableList(records);
                bookSnapshotRevision++;
                return;
            }
        }
    }
    private void reportEmptyLibraryIndex() {
        try {
            String indexMessage = new JSONObject(bookSnapshot).optString("message", "");
            if (indexMessage.startsWith("内置书库清单有 ")) importMessage = "内置 APK 书库同步失败：" + indexMessage + "；点击重试重新同步";
        } catch (Exception ignored) { }
    }
    private void removeFromBookSnapshot(String id) {
        synchronized (libraryLock) {
            libraryRevision++;
            try {
                JSONObject result = new JSONObject(bookSnapshot);
                JSONArray old = result.optJSONArray("books"), remaining = new JSONArray();
                ArrayList<String> records = new ArrayList<>();
                if (old != null) for (int i = 0; i < old.length(); i++) {
                    JSONObject item = old.optJSONObject(i);
                    if (item != null && !id.equals(item.optString("id"))) { remaining.put(item); records.add(item.toString()); }
                }
                result.put("books", remaining); result.put("count", remaining.length());
                bookSnapshot = result.toString();
                bookRecordSnapshot = Collections.unmodifiableList(records);
                HashMap<String, File> embedded = new HashMap<>(embeddedBookFiles);
                embedded.remove(id);
                embeddedBookFiles = Collections.unmodifiableMap(embedded);
                bookSnapshotRevision++;
            } catch (Exception ignored) { }
        }
    }
    private boolean isValidMarkedBook(File file) {
        byte[] head=new byte[512];
        try(InputStream in=new java.io.FileInputStream(file)) {
            int n=in.read(head); if(n<=0)return false;
            String value=new String(head,0,n,StandardCharsets.UTF_8);
            return value.contains("[[FTTS:FORMAT=1]]") && value.contains("[[FTTS:LANGS=zh,en,de]]");
        } catch(Exception ignored) { return false; }
    }
    private File safeBook(String id) {
        if (id == null || id.isEmpty()) return null;
        try {
            File mapped = embeddedBookFiles.get(id);
            File f = (mapped != null && mapped.isFile() ? mapped : new File(booksDir, id)).getCanonicalFile();
            if (!f.toPath().startsWith(booksDir.getCanonicalFile().toPath()) || !f.isFile()) return null;
            return f;
        }
        catch (Exception ignored) { return null; }
    }
    private String readText(File f) throws Exception {
        try (InputStream in = new java.io.FileInputStream(f)) { return new String(readBytes(in), StandardCharsets.UTF_8); }
    }

    private long[] getUnitOffsets(File bookFile, String id) throws Exception {
        File indexDir = new File(getFilesDir(), ".indexes"); indexDir.mkdirs();
        File idx = new File(indexDir, hash(id) + ".bin");
        if (idx.isFile()) {
            try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(idx))) {
                long length = in.readLong(), modified = in.readLong(); int n = in.readInt();
                if (length == bookFile.length() && modified == bookFile.lastModified() && n >= 0 && n < 2_000_000) { long[] a = new long[n]; for(int i=0;i<n;i++) a[i]=in.readLong(); return a; }
            } catch(Exception ignored) { }
        }
        ArrayList<Long> values = new ArrayList<>();
        byte[] marker = "[[FTTS:UNIT=".getBytes(StandardCharsets.US_ASCII), buffer = new byte[64 * 1024];
        long position = 0, lineStart = 0; int matched = 0; boolean possible = true;
        try (InputStream in = new java.io.FileInputStream(bookFile)) {
            int n;
            while ((n = in.read(buffer)) != -1) for (int i = 0; i < n; i++, position++) {
                byte b = buffer[i];
                if (b == '\n' || b == '\r') { lineStart = position + 1; matched = 0; possible = true; }
                else if (possible) {
                    if (b != marker[matched]) possible = false;
                    else if (++matched == marker.length) { values.add(lineStart); possible = false; }
                }
            }
        }
        long[] offsets=new long[values.size()]; for(int i=0;i<offsets.length;i++)offsets[i]=values.get(i);
        try (java.io.DataOutputStream out=new java.io.DataOutputStream(new java.io.FileOutputStream(idx))) { out.writeLong(bookFile.length());out.writeLong(bookFile.lastModified());out.writeInt(offsets.length);for(long v:offsets)out.writeLong(v); }
        return offsets;
    }
    private String safeBookPath(String name) {
        if (name == null) return null;
        String path = name.replace('\\', '/');
        if (path.startsWith("/") || path.matches("(?i)^[a-z]:.*")) return null;
        ArrayList<String> parts = new ArrayList<>();
        for (String part : path.split("/+")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..") || part.indexOf('\0') >= 0) return null;
            parts.add(part);
        }
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    private String completionNameKey(String filename) {
        String name = filename == null ? "" : filename.replaceFirst("(?i)\\.txt$", "").trim();
        return Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }
    private int completedCount(String id) {
        SharedPreferences preferences = getSharedPreferences(PREF, MODE_PRIVATE);
        String name = completionNameKey(new File(id).getName());
        return preferences.getInt("completed_count_" + hash(id),
                preferences.getStringSet(COMPLETED_BOOK_NAMES, Collections.<String>emptySet()).contains(name) ? 1 : 0);
    }
    private class Bridge {
        @JavascriptInterface public void retryEnglishStartup() { retryEnglishRuntime(); }
        @JavascriptInterface public String ensureBundledArticle(String sourcePath) {
            JSONObject result = new JSONObject();
            try { MainActivity.this.ensureBundledArticle(sourcePath); result.put("ok", true); }
            catch (Exception error) {
                try { result.put("ok", false); result.put("error", error.getMessage() == null ? "文章恢复失败" : error.getMessage()); }
                catch (Exception ignored) { }
            }
            return result.toString();
        }
        @JavascriptInterface public String books() { return bookSnapshot; }
        @JavascriptInterface public String booksPage(int offset, int limit) {
            List<String> records; long revision;
            synchronized (libraryLock) { records = bookRecordSnapshot; revision = bookSnapshotRevision; }
            JSONObject result = new JSONObject(); JSONArray page = new JSONArray();
            int start = Math.max(0, offset), size = Math.max(1, Math.min(300, limit));
            int end = (int)Math.min(records.size(), (long)start + size);
            try {
                for (int i = start; i < end; i++) page.put(new JSONObject(records.get(i)));
                result.put("ready", ready); result.put("count", records.size()); result.put("revision", revision);
                result.put("books", page); result.put("copied", copied); result.put("total", totalAssets); result.put("message", importMessage);
            } catch (Exception e) {
                try { result.put("error", e.getMessage() == null ? "书库分页读取失败" : e.getMessage()); } catch (Exception ignored) { }
            }
            return result.toString();
        }
        @JavascriptInterface public boolean retryBundledOutput() {
            SharedPreferences preferences = getSharedPreferences(PREF, MODE_PRIVATE);
            synchronized (bundleInstallLock) {
                boolean emptyLibrary = bookRecordSnapshot.isEmpty() && !bundledBookIds.isEmpty();
                if (bundleInstallRunning || (preferences.getInt(BUNDLED_LIBRARY_VERSION, 0) == BuildConfig.VERSION_CODE && !emptyLibrary)) return false;
                if (emptyLibrary && !preferences.edit().remove(BUNDLED_LIBRARY_VERSION).commit()) return false;
                bundleInstallRunning = true;
            }
            ready = true; copied = 0; totalAssets = bundledBookIds.size(); importMessage = "书库仍可使用，正在后台重试导入…";
            publishLibraryProgress();
            try {
                libraryIo.execute(() -> {
                    try { installBundledOutput(); }
                    catch (Exception e) { importMessage = "内置 APK 书库同步失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()); }
                    finally {
                        rebuildBookSnapshot(); reportEmptyLibraryIndex(); ready = true;
                        synchronized (bundleInstallLock) { bundleInstallRunning = false; }
                        publishLibraryProgress();
                        publishBooksChanged();
                    }
                });
                return true;
            } catch (RuntimeException e) {
                synchronized (bundleInstallLock) { bundleInstallRunning = false; }
                ready = true; importMessage = "内置 APK 书库重试任务启动失败：" + (e.getMessage() == null ? "请重新打开应用" : e.getMessage());
                publishLibraryProgress();
                return false;
            }
        }
        @JavascriptInterface public String libraryStatus() { JSONObject o=new JSONObject(); try{o.put("ready",ready);o.put("copied",copied);o.put("total",totalAssets);o.put("message",importMessage);}catch(Exception ignored){} return o.toString(); }
        @JavascriptInterface public boolean updatePlaybackBookOrder(String raw) {
            if (raw == null || raw.length() > 4_000_000) return false;
            String value = raw;
            io.execute(() -> persistPlaybackBookOrder(value));
            return true;
        }
        private void persistPlaybackBookOrder(String raw) {
            try {
                JSONArray input = new JSONArray(raw), order = new JSONArray();
                HashSet<String> seen = new HashSet<>();
                if (input.length() > 20000) return;
                for (int i = 0; i < input.length(); i++) {
                    String id = input.optString(i, ""), safe = safeBookPath(id);
                    if (safe == null || !safe.equals(id) || !(id.startsWith("output/") || id.startsWith(".usb-articles/")) || !id.toLowerCase(Locale.ROOT).endsWith(".txt")) return;
                    if (seen.add(id)) order.put(id);
                }
                File target = new File(getFilesDir(), "playback_book_order.json");
                File part = new File(target.getAbsolutePath() + ".part");
                byte[] data = order.toString().getBytes(StandardCharsets.UTF_8);
                if (target.isFile() && target.length() == data.length) {
                    try (InputStream inputFile = new java.io.FileInputStream(target)) {
                        if (java.util.Arrays.equals(data, readBytes(inputFile))) return;
                    }
                }
                try (OutputStream output = new FileOutputStream(part)) { output.write(data); }
                try { java.nio.file.Files.move(part.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
                catch (Exception error) { part.delete(); }
            } catch (Exception ignored) { }
        }
        @JavascriptInterface public String lastBookId() { return getSharedPreferences(PREF,MODE_PRIVATE).getString("last_book",""); }
        @JavascriptInterface public boolean rememberBook(String id) { if (safeBook(id) == null) return false; return getSharedPreferences(PREF, MODE_PRIVATE).edit().putString("last_book", id).commit(); }
        @JavascriptInterface public String loadBookWindow(String id, int center, int count) {
            JSONObject out = new JSONObject();
            try {
                File bookFile = safeBook(id); if (bookFile == null) throw new Exception("书籍不存在");
                long[] offsets = getUnitOffsets(bookFile, id); int total = offsets.length;
                int size = Math.max(20, Math.min(240, count)); int start = Math.max(0, Math.min(total - size, center - size / 3));
                int end = Math.min(total, start + size); long from = total == 0 || start == 0 ? 0 : offsets[start]; long to = end >= total ? bookFile.length() : offsets[end];
                byte[] data = new byte[(int)Math.max(0, Math.min(Integer.MAX_VALUE, to - from))];
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(bookFile, "r")) { raf.seek(from); raf.readFully(data); }
                out.put("ok", true); out.put("text", new String(data, StandardCharsets.UTF_8)); out.put("start", start); out.put("total", total); out.put("count", end-start);
            } catch (Exception e) { try { out.put("ok", false); out.put("error", e.getMessage()); } catch (Exception ignored) { } }
            return out.toString();
        }
        @JavascriptInterface public void configureApiKey() {
            runOnUiThread(() -> {
                EditText input=new EditText(MainActivity.this); input.setSingleLine(true); input.setHint("Fish Audio API Key");
                input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
                new android.app.AlertDialog.Builder(MainActivity.this).setTitle("Fish Audio API Key")
                    .setMessage("本版本已内置 Fish Audio 密钥；相同密钥无需再次保存。更换密钥时会尝试使用 Android Keystore 加密保存在本机。")
                    .setView(input).setNegativeButton("取消",null).setPositiveButton("加密保存",(d,w)->{
                        try { SecretStore.save(MainActivity.this,input.getText().toString()); web.evaluateJavascript("window.apiKeySaved && window.apiKeySaved(true, '')",null); }
                        catch(Exception e) {
                            if(SecretStore.isEmbedded(input.getText().toString())) web.evaluateJavascript("window.apiKeySaved && window.apiKeySaved(true, 'embedded')",null);
                            else { String message=e.getMessage()==null?"保存失败":e.getMessage(); web.evaluateJavascript("window.apiKeySaved && window.apiKeySaved(false, "+JSONObject.quote(message)+")",null); }
                        }
                    }).show();
            });
        }
        @JavascriptInterface public boolean hasApiKey() { String s=SecretStore.status(MainActivity.this); return "configured".equals(s)||"embedded".equals(s); }
        @JavascriptInterface public String apiKeyStatus() { return SecretStore.status(MainActivity.this); }
        @JavascriptInterface public String loadProgress(String book) {
            SharedPreferences p = getSharedPreferences(PREF, MODE_PRIVATE); String key = "p_" + hash(book);
            JSONObject o = new JSONObject(); try { o.put("index", p.getInt(key + "_i", 0)); o.put("lang", p.getInt(key + "_l", 0)); } catch (Exception ignored) { }
            return o.toString();
        }
        @JavascriptInterface public boolean saveProgress(String book, int index, int lang) {
            return getSharedPreferences(PREF, MODE_PRIVATE).edit().putString("last_book",book).putInt("p_" + hash(book) + "_i", index).putInt("p_" + hash(book) + "_l", lang).commit();
        }
        @JavascriptInterface public void prefetchAudio(String book, int center, String items) {
            Intent i = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.PREFETCH).putExtra("book", book).putExtra("center", center).putExtra("items", items);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        }
        @JavascriptInterface public void retainAudioWindow(String book, int center) {
            Intent i = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.RETAIN).putExtra("book", book).putExtra("center", center);
            startService(i);
        }
        @JavascriptInterface public void play(String book, int index, String lang, String text, float speed) {
            Intent i = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.PLAY);
            i.putExtra("book", book); i.putExtra("index", index); i.putExtra("lang", lang); i.putExtra("text", text); i.putExtra("speed", speed);
            i.putExtra("playbackPreferences",getSharedPreferences("reader_state",MODE_PRIVATE).getString("playback_preferences","{}"));
            i.putExtra("totalUnits",-1);
            File source=safeBook(book);if(source!=null)i.putExtra("bookFile",source.getAbsolutePath());
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
            promptBackgroundPlaybackAllowance();
        }
        @JavascriptInterface public boolean playReaderQueue(String book, int index, int totalUnits, String mode,
                                                              float englishSpeed, float chineseSpeed, String rawOrder,
                                                              String firstLanguage, String firstText) {
            try {
                File source = safeBook(book);
                if (source == null || index < 0 || totalUnits <= index || totalUnits > 2_000_000 || firstText == null || firstText.trim().isEmpty()) return false;
                if (!("zh".equals(firstLanguage) || "en".equals(firstLanguage))) return false;
                JSONArray order = new JSONArray(rawOrder == null ? "[]" : rawOrder);
                if (order.length() > 20000) return false;
                boolean hasCurrent = false;
                for (int i = 0; i < order.length(); i++) if (book.equals(order.optString(i))) { hasCurrent = true; break; }
                if (!hasCurrent) order.put(0, book);
                persistPlaybackBookOrder(order.toString());

                JSONArray languages = new JSONArray();
                if ("zh-en".equals(mode)) { languages.put("zh"); languages.put("en"); }
                else if ("zh".equals(mode)) languages.put("zh");
                else languages.put("en");
                float en = Math.max(.55f, Math.min(1.35f, englishSpeed));
                float zh = Math.max(.55f, Math.min(1.35f, chineseSpeed));
                JSONObject speeds = new JSONObject().put("en", en).put("zh", zh);
                String preferences = new JSONObject().put("languages", languages).put("speeds", speeds).toString();

                Intent intent = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.PLAY);
                intent.putExtra("book", book); intent.putExtra("index", index); intent.putExtra("lang", firstLanguage);
                intent.putExtra("text", firstText); intent.putExtra("speed", "zh".equals(firstLanguage) ? zh : en);
                intent.putExtra("playbackPreferences", preferences); intent.putExtra("totalUnits", totalUnits);
                intent.putExtra("bookFile", source.getAbsolutePath());
                getSharedPreferences("reader_state", MODE_PRIVATE).edit().putString("playback_preferences", preferences).apply();
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent); else startService(intent);
                promptBackgroundPlaybackAllowance();
                return true;
            } catch (Exception error) {
                Log.e("EnglishThreeInOne", "Could not start native reader queue", error);
                return false;
            }
        }
        @JavascriptInterface public boolean speakStudy(String text, String lang, float speed, int requestId) {
            if (text == null || text.trim().isEmpty()) return false;
            try {
                Intent i = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.PLAY);
                i.putExtra("book", "__word__"); i.putExtra("index", requestId); i.putExtra("lang", "zh".equals(lang) ? "zh" : "en");
                i.putExtra("text", text); i.putExtra("speed", speed);
                i.putExtra("playbackPreferences", getSharedPreferences("reader_state", MODE_PRIVATE).getString("playback_preferences", "{}"));
                i.putExtra("totalUnits", -1);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
                promptBackgroundPlaybackAllowance();
                return true;
            } catch (RuntimeException error) {
                Log.e("EnglishThreeInOne", "Could not start native study speech", error);
                return false;
            }
        }
        @JavascriptInterface public boolean playPreparedQueue(String queueId) {
            if (queueId == null || !queueId.matches("q-[0-9a-f]{28}")) return false;
            Intent i = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.START_LOCAL_QUEUE).putExtra("queueId", queueId).putExtra("index", -1);
            try { if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i); promptBackgroundPlaybackAllowance(); return true; }
            catch (Exception error) { Log.e("EnglishThreeInOne", "Could not start prepared offline audio queue", error); return false; }
        }
        @JavascriptInterface public String speechVoiceLabel(String lang) {
            return "zh".equals(lang) ? "FishTTS 离线中文 · Matcha" : ("kitten".equals(BuildConfig.ENGLISH_TTS_ENGINE) ? "FishTTS 离线英文 · Kitten 3F" : "FishTTS 离线英文 · Kokoro AF Bella");
        }
        @JavascriptInterface public void setReaderFullscreen(boolean enabled) {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        android.view.WindowInsetsController controller = getWindow().getInsetsController();
                        if (controller != null) {
                            int bars = WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars();
                            if (enabled) {
                                controller.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                                controller.hide(bars);
                            } else {
                                controller.show(bars);
                                applyImmersiveMode();
                            }
                        }
                    } else if (enabled) {
                        getWindow().getDecorView().setSystemUiVisibility(
                                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
                    } else {
                        applyImmersiveMode();
                    }
                } catch (RuntimeException error) {
                    Log.w("EnglishThreeInOne", "Could not change reader system-bar visibility", error);
                }
            });
        }
        @JavascriptInterface public void saveBackup(String filename, String json) {
            if (json == null || json.length() > 128_000_000) { backupSaved(false, "备份文件过大或内容无效"); return; }
            pendingBackupJson = json;
            pendingBackupName = filename == null ? "英语三合一完整备份.json" : filename.replaceAll("[\\\\/:*?\"<>|]", "_");
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/json").putExtra(Intent.EXTRA_TITLE, pendingBackupName);
                try { startActivityForResult(intent, REQUEST_EXPORT_BACKUP); }
                catch (Exception error) { pendingBackupJson = null; pendingBackupName = null; backupSaved(false, "无法打开系统保存窗口"); }
            });
        }
        @JavascriptInterface public void pause() { sendService(ReaderService.PAUSE); }
        @JavascriptInterface public void resume() { sendService(ReaderService.RESUME); }
        @JavascriptInterface public void stop() { sendService(ReaderService.STOP); }
        @JavascriptInterface public void queryPlayback() { sendService(ReaderService.QUERY); }
        @JavascriptInterface public void seek(int ms) { Intent i = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.SEEK).putExtra("position", ms); startService(i); }
        @JavascriptInterface public void setSpeed(float speed) { Intent i = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.SPEED).putExtra("speed", speed); startService(i); }
        @JavascriptInterface public void updatePlaybackPreferences(String playbackPreferences) { SharedPreferences prefs=getSharedPreferences("reader_state",MODE_PRIVATE);prefs.edit().putString("playback_preferences",playbackPreferences==null?"{}":playbackPreferences).apply();if(prefs.getBoolean("background_session_active",false)){Intent i = new Intent(MainActivity.this, ReaderService.class).setAction(ReaderService.SET_PREFS).putExtra("playbackPreferences", playbackPreferences); startService(i);} }
        @JavascriptInterface public void confirmDeleteBook(String id, String name) {
            runOnUiThread(() -> new android.app.AlertDialog.Builder(MainActivity.this).setTitle("删除书籍")
                .setMessage("从本机应用书库删除“"+name+"”和续读记忆？电脑原文件不受影响。")
                .setNegativeButton("取消",null).setPositiveButton("删除",(d,w)->{
                    String result=deleteBookInternal(id);
                    web.evaluateJavascript("window.bookDeleteDone && window.bookDeleteDone("+JSONObject.quote(result)+")",null);
                }).show());
        }
        @JavascriptInterface public String deleteBook(String id) { return deleteBookInternal(id); }
        @JavascriptInterface public String completeBook(String id) {
            File file = safeBook(id);
            if (file == null) return "完成记录失败：找不到这本书";
            SharedPreferences preferences = getSharedPreferences(PREF, MODE_PRIVATE);
            int count = completedCount(id) + 1;
            if (!preferences.edit().putInt("completed_count_" + hash(id), count)
                    .putInt("p_" + hash(id) + "_i", 0).putInt("p_" + hash(id) + "_l", 0).commit()) return "完成记录写入失败";
            synchronized (libraryLock) {
                libraryRevision++;
                try {
                    JSONObject snapshot = new JSONObject(bookSnapshot); JSONArray entries = snapshot.optJSONArray("books");
                    ArrayList<String> records = new ArrayList<>();
                    if (entries != null) for (int i = 0; i < entries.length(); i++) {
                        JSONObject item = entries.optJSONObject(i);
                        if (item != null) { if (id.equals(item.optString("id"))) item.put("completed", count); records.add(item.toString()); }
                    }
                    bookSnapshot = snapshot.toString(); bookRecordSnapshot = Collections.unmodifiableList(records); bookSnapshotRevision++;
                } catch (Exception ignored) { }
            }
            return "已完成并记忆：" + count;
        }
        private String deleteBookInternal(String id) {
            File f = safeBook(id); if (f == null) return "书籍不存在"; String name = new File(id).getName().replaceFirst("(?i)\\.txt$", ""); boolean ok = f.delete();
            if (ok) { new File(f.getAbsolutePath()+".ok").delete(); new File(f.getAbsolutePath()+".path").delete(); File idx = new File(new File(getFilesDir(), ".indexes"), hash(id) + ".bin"); if (idx.exists()) idx.delete(); deleteBookAudio(id); SharedPreferences preferences=getSharedPreferences(PREF, MODE_PRIVATE); SharedPreferences.Editor edit=preferences.edit().putBoolean("deleted_"+hash(id),true).remove("p_" + hash(id) + "_i").remove("p_" + hash(id) + "_l"); if(id.equals(preferences.getString("last_book","")))edit.remove("last_book"); edit.commit(); removeFromBookSnapshot(id); if (web != null) web.post(() -> web.evaluateJavascript("window.booksChanged && window.booksChanged()", null)); return "已删除 " + name; }
            return "删除失败";
        }
        @JavascriptInterface public void speakWord(String word, String lang, float speed) {
            runOnUiThread(() -> {
                initializeTtsIfNeeded();
                if (ttsReady && tts != null) {
                    try {
                        Locale locale = lang.equals("de") ? Locale.GERMANY : Locale.US;
                        int available = tts.setLanguage(locale);
                        if (available != TextToSpeech.LANG_MISSING_DATA && available != TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts.setSpeechRate(Math.max(0.5f, Math.min(2f, speed)));
                            if (tts.speak(word, TextToSpeech.QUEUE_FLUSH, null, "word-" + System.currentTimeMillis()) != TextToSpeech.ERROR) return;
                        }
                    } catch (RuntimeException ignored) { }
                }
                play("__word__", -1, lang, word, speed);
            });
        }
        @JavascriptInterface public void translateWord(String word, String lang, String requestId) {
            io.execute(() -> {
                String cacheKey = "tr_" + lang + "_" + word.toLowerCase(Locale.ROOT);
                SharedPreferences cache = getSharedPreferences("translation_cache", MODE_PRIVATE);
                String translation = briefChineseTranslation(cache.getString(cacheKey, ""));
                if (translation.isEmpty()) {
                    translation = findOfflineTranslation(word, lang);
                    if (!translation.isEmpty()) cache.edit().putString(cacheKey, translation).apply();
                }
                if (translation.isEmpty()) {
                    try {
                        translation = briefChineseTranslation(translateOnline(word, lang));
                        if (!translation.isEmpty()) cache.edit().putString(cacheKey, translation).apply();
                    } catch (Exception ignored) {
                        translation = "未找到释义";
                    }
                }
                JSONObject result = new JSONObject();
                try {
                    result.put("requestId", requestId);
                    result.put("word", word);
                    result.put("lang", lang);
                    result.put("translation", translation);
                } catch (Exception ignored) { }
                String js = "window.translationReady && window.translationReady(" + result + ")";
                runOnUiThread(() -> { if (web != null) web.evaluateJavascript(js, null); });
            });
        }
    }

    private SQLiteDatabase openOfflineDictionary() throws java.io.IOException {
        SQLiteDatabase existing = offlineDictionary;
        if (existing != null && existing.isOpen()) return existing;
        synchronized (dictionaryLock) {
            existing = offlineDictionary;
            if (existing != null && existing.isOpen()) return existing;
            File directory = new File(getFilesDir(), "dictionary");
            if (!directory.exists() && !directory.mkdirs()) throw new java.io.IOException("无法创建本地词典目录");
            File database = new File(directory, "offline-v3.db");
            File version = new File(directory, "offline-v3.ready");
            if (!database.isFile() || database.length() < 1_000_000 || !version.isFile()) {
                File temporary = new File(directory, "offline-v3.part");
                temporary.delete();
                try (InputStream in = getAssets().open("dictionary/offline.db"); OutputStream out = new FileOutputStream(temporary)) {
                    byte[] buffer = new byte[64 * 1024]; int count;
                    while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                    out.flush();
                }
                if (temporary.length() < 1_000_000) { temporary.delete(); throw new java.io.IOException("内置词典文件不完整"); }
                if (database.exists() && !database.delete()) { temporary.delete(); throw new java.io.IOException("无法替换旧词典文件"); }
                if (!temporary.renameTo(database)) { temporary.delete(); throw new java.io.IOException("无法安装本地词典"); }
                try (OutputStream out = new FileOutputStream(version)) { out.write('1'); }
            }
            SQLiteDatabase opened = SQLiteDatabase.openDatabase(database.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            try (Cursor check = opened.rawQuery("SELECT translation FROM en_words WHERE translation<>'' LIMIT 1", null)) {
                if (!check.moveToFirst() || check.getString(0) == null) {
                    opened.close(); throw new java.io.IOException("本地词典校验失败");
                }
            }
            offlineDictionary = opened;
            return opened;
        }
    }

    private String findOfflineTranslation(String word, String lang) {
        try {
            SQLiteDatabase db = openOfflineDictionary();
            String normalized = word.trim().toLowerCase(Locale.ROOT);
            String translation = "";
            if ("de".equals(lang)) {
                try (Cursor cursor = db.rawQuery("SELECT translation FROM de_words WHERE word = ? COLLATE NOCASE LIMIT 1", new String[]{normalized})) {
                    if (cursor.moveToFirst()) translation = cursor.getString(0);
                }
            } else {
                try (Cursor cursor = db.rawQuery("SELECT translation FROM en_words WHERE word = ? COLLATE NOCASE LIMIT 1", new String[]{normalized})) {
                    if (cursor.moveToFirst()) translation = cursor.getString(0);
                }
                if (translation == null || translation.isEmpty()) {
                    try (Cursor cursor = db.rawQuery("SELECT w.translation FROM en_forms f JOIN en_words w ON w.word=f.lemma WHERE f.form = ? COLLATE NOCASE LIMIT 1", new String[]{normalized})) {
                        if (cursor.moveToFirst()) translation = cursor.getString(0);
                    }
                }
            }
            return briefChineseTranslation(translation);
        } catch (Exception ignored) {
            return "";
        }
    }

    private String briefChineseTranslation(String value) {
        String translation = value == null ? "" : value.replace("\\n", "\n").replace("\\r", "").trim();
        if (translation.isEmpty() || !hasChinese(translation)) return "";
        int lineBreak = translation.indexOf('\n');
        if (lineBreak >= 0) translation = translation.substring(0, lineBreak).trim();
        translation = translation.replaceFirst("(?i)^(?:(?:pron|prep|conj|adv|adj|vt|vi|art|num|int|abbr|n|v|a)\\.\\s*)+", "")
                .replaceAll("\\s+", " ").trim();
        int count = translation.codePointCount(0, translation.length());
        if (count > 80) translation = translation.substring(0, translation.offsetByCodePoints(0, 80)).trim() + "…";
        return hasChinese(translation) ? translation : "";
    }

    private String translateOnline(String word, String lang) throws Exception {
        Exception last = null;
        String encoded = URLEncoder.encode(word, "UTF-8");
        try {
            String url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=" + lang + "&tl=zh-CN&dt=t&q=" + encoded;
            JSONArray data = new JSONArray(httpGet(url));
            JSONArray parts = data.optJSONArray(0);
            StringBuilder result = new StringBuilder();
            if (parts != null) for (int i = 0; i < parts.length(); i++) {
                JSONArray part = parts.optJSONArray(i);
                if (part != null && !part.isNull(0)) result.append(part.optString(0));
            }
            String value = result.toString().trim();
            if (hasChinese(value)) return value;
            throw new java.io.IOException("翻译服务没有返回中文释义");
        } catch (Exception e) { last = e; }
        try {
            String url = "https://api.mymemory.translated.net/get?q=" + encoded + "&langpair=" + lang + "%7Czh-CN";
            JSONObject data = new JSONObject(httpGet(url));
            JSONObject response = data.optJSONObject("responseData");
            String value = response == null ? "" : response.optString("translatedText", "");
            value = value.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").trim();
            if (hasChinese(value)) return value;
            throw new java.io.IOException("联网翻译服务未返回中文释义");
        } catch (Exception e) { last = e; }
        throw new java.io.IOException("在线翻译连接失败", last);
    }

    private String httpGet(String address) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(3500);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 FishTTSReader");
            connection.setRequestProperty("Accept", "application/json,text/plain,*/*");
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new java.io.IOException("HTTP " + status);
            try (InputStream in = connection.getInputStream()) { return new String(readBytes(in), StandardCharsets.UTF_8); }
        } finally { if (connection != null) connection.disconnect(); }
    }

    private boolean hasChinese(String value) { return value != null && value.matches("(?s).*[\\u4e00-\\u9fff].*"); }

    private void sendService(String action) { startService(new Intent(this, ReaderService.class).setAction(action)); }
    private byte[] readBytes(InputStream in) throws java.io.IOException { java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream(); byte[] b=new byte[16384]; int n; while((n=in.read(b))!=-1)out.write(b,0,n); return out.toByteArray(); }
    private String hash(String value) {
        try { byte[] b = java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); StringBuilder s=new StringBuilder(); for(byte x:b) s.append(String.format(Locale.ROOT,"%02x",x)); return s.toString(); }
        catch(Exception e) { return Integer.toHexString(value.hashCode()); }
    }
}
