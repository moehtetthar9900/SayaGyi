package app.sayagyi.voice;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * SayaGyi — offline Burmese voice studio.
 *   1. စာသားဖတ်ပြ (TTS)   — Nara Mini v1 via onnxruntime-android
 *   2. အသံမှတ်သား (STT)   — whisper.cpp via JNI
 *   3. ငါ့အသံ (My Voice)   — record a sample, build a voice profile, re-voice TTS output
 * UI + G2P run in WebViews served from a loopback HTTP server.
 */
public class MainActivity extends Activity {
    private static final String TAG = "SayaGyi";
    private static final String PREFS = "sayagyi";
    private static final int REQ_MIC = 71;
    private static final int SR = 16000;
    private static final String CLONES_KEY = "clones";

    private WebView web;
    private WebView ttsWeb;
    private LocalServer server;
    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final ExecutorService asrExec = Executors.newSingleThreadExecutor();
    private final ExecutorService dlExec = Executors.newSingleThreadExecutor();
    private final ExecutorService ttsExec = Executors.newSingleThreadExecutor();
    private final ExecutorService cloneExec = Executors.newSingleThreadExecutor();
    private final TtsEngine tts = new TtsEngine();
    private final VipEngine vip = new VipEngine();
    private static final int VIP_SR = VipEngine.SR;

    private volatile long asrHandle = 0;
    private volatile String asrLoaded = "";

    private volatile boolean asrStop = false;
    private volatile boolean asrCancel = false;
    private volatile boolean asrRecording = false;
    private volatile boolean dlCancel = false;
    private volatile boolean ttsCancel = false;
    private volatile boolean ttsBusy = false;
    private volatile long userStamp = 0;   // bumped on every user audio action (aborts background warming)
    private volatile boolean g2pReady = false;
    private volatile AudioTrack ttsTrack = null;
    private final Object g2pLock = new Object();
    private volatile String g2pReqId = null;
    private volatile String g2pJson = null;
    private int g2pSeq = 0;

    // "My Voice" recording state
    private volatile boolean cloneStop = false;
    private volatile boolean cloneCancel = false;
    private volatile boolean cloneRecording = false;
    private volatile short[] lastSample = null;
    private volatile int lastSampleLen = 0;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        Window w = getWindow();
        w.setStatusBarColor(0xFFF6F5FF);
        w.setNavigationBarColor(0xFFF6F5FF);
        w.getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFFF6F5FF);

        WebView.setWebContentsDebuggingEnabled(true);

        web = buildWebView();
        web.addJavascriptInterface(new Bridge(), "SayaBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String u = request.getUrl().toString();
                return server == null || !u.startsWith(server.url("/"));
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.d(TAG, "web: " + m.message() + " @" + m.lineNumber());
                return true;
            }
        });

        ttsWeb = buildWebView();
        ttsWeb.addJavascriptInterface(new Bridge(), "SayaBridge");

        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams tiny = new FrameLayout.LayoutParams(2, 2);
        tiny.gravity = Gravity.BOTTOM | Gravity.END;
        root.addView(ttsWeb, tiny);
        setContentView(root);

        try {
            server = new LocalServer(getAssets(), getFilesDir());
        } catch (IOException e) {
            Log.e(TAG, "server start failed", e);
            return;
        }
        web.loadUrl(server.url("/index.html"));
        ttsWeb.loadUrl(server.url("/tts/web/engine.html"));
    }

    private WebView buildWebView() {
        WebView v = new WebView(this);
        v.setBackgroundColor(0xFFF6F5FF);
        WebSettings s = v.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        return v;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (server != null) server.close();
        ttsCancel = true;
        stopTtsAudio();
        asrExec.shutdownNow();
        dlExec.shutdownNow();
        ttsExec.shutdownNow();
        cloneExec.shutdownNow();
        try { tts.unload(); } catch (Throwable ignored) {}
        try {
            if (web != null) { web.destroy(); web = null; }
            if (ttsWeb != null) { ttsWeb.destroy(); ttsWeb = null; }
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ helpers

    private void runJs(final String code) {
        ui.post(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    private void event(JSONObject o) {
        runJs("window.Saya&&Saya.onEvent(" + o.toString() + ")");
    }

    private void emitAsr(String state, String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "asr");
            o.put("state", state);
            o.put("msg", msg == null ? "" : msg);
            event(o);
        } catch (Exception ignored) {}
    }

    private void stopTtsAudio() {
        AudioTrack t = ttsTrack;
        if (t != null) {
            try { t.pause(); t.flush(); } catch (Throwable ignored) {}
        }
    }

    private void emitTts(String state, String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "tts");
            o.put("state", state);
            o.put("msg", msg == null ? "" : msg);
            event(o);
        } catch (Exception ignored) {}
    }

    private void emitAsrLevel(int rms, int ms) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "asr");
            o.put("state", "recording");
            o.put("level", rms);
            o.put("ms", ms);
            event(o);
        } catch (Exception ignored) {}
    }

    private void emitClone(String state, String msg, JSONObject extra) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "clone");
            o.put("state", state);
            o.put("msg", msg == null ? "" : msg);
            if (extra != null) {
                Iterator<String> it = extra.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    o.put(k, extra.get(k));
                }
            }
            event(o);
        } catch (Exception ignored) {}
    }

    private void emitCloneLevel(int rms, int ms) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "clone");
            o.put("state", "recording");
            o.put("level", rms);
            o.put("ms", ms);
            event(o);
        } catch (Exception ignored) {}
    }

    private void emitDownload(String id, String state, long received, long total, String extra) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "download");
            o.put("id", id);
            o.put("state", state);
            o.put("received", received);
            o.put("total", total);
            o.put("extra", extra == null ? "" : extra);
            event(o);
        } catch (Exception ignored) {}
    }

    private int defaultThreads() {
        return Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
    }

    private File modelsDir(String kind) {
        return new File(new File(getFilesDir(), "models"), kind);
    }

    // ------------------------------------------------------------------ VIP engine assets (bundled in APK assets/vip)

    private File vipDir() {
        return new File(getFilesDir(), "vip");
    }

    private String readAssetText(String name) {
        try (java.io.InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /** Copies assets/vip/{converter.onnx,ref_encoder.onnx,profiles.json} to filesDir/vip once. */
    private synchronized void ensureVipAssets() throws Exception {
        File dir = vipDir();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("vip dir");
        File marker = new File(dir, "v1.ok");
        String[] names = {"converter.onnx", "ref_encoder.onnx", "profiles.json"};
        boolean ok = marker.isFile();
        if (ok) {
            for (String n : names) {
                if (!new File(dir, n).isFile() || new File(dir, n).length() < 1024) { ok = false; break; }
            }
        }
        if (ok) return;
        byte[] buf = new byte[1 << 16];
        for (String n : names) {
            File out = new File(dir, n);
            File tmp = new File(dir, n + ".tmp");
            try (java.io.InputStream in = getAssets().open("vip/" + n);
                 java.io.OutputStream os = new java.io.FileOutputStream(tmp)) {
                int r;
                while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                os.flush();
            }
            if (out.exists() && !out.delete()) throw new IllegalStateException("cannot replace " + n);
            if (!tmp.renameTo(out)) throw new IllegalStateException("cannot move " + n);
        }
        marker.createNewFile();
        Log.i(TAG, "VIP assets extracted to " + dir.getAbsolutePath());
    }

    private void loadVipIfNeeded(int threads) throws Exception {
        ensureVipAssets();
        if (!vip.isLoaded() || !vipDir().getAbsolutePath().equals(vip.loadedDir())) {
            vip.load(vipDir(), threads);
        }
    }

    // ------------------------------------------------------------------ config

    private JSONObject defaults() {
        JSONObject d = new JSONObject();
        try {
            d.put("threads", defaultThreads());
            d.put("autoSpeak", true);
            d.put("ttsVoice", "shoon");
            d.put("asrLang", "my");
            d.put("asrModel", "ggml-small-q5_1.bin");
            d.put("activeClone", "");
            d.put("autoPunctuate", false);
        } catch (Exception ignored) {}
        return d;
    }

    private JSONObject config() {
        JSONObject d = defaults();
        try {
            JSONObject s = new JSONObject(prefs.getString("config", "{}"));
            Iterator<String> it = s.keys();
            while (it.hasNext()) {
                String k = it.next();
                d.put(k, s.get(k));
            }
        } catch (Exception ignored) {}
        return d;
    }

    private void saveConfig(String json) {
        try {
            JSONObject merged = config();
            JSONObject in = new JSONObject(json);
            Iterator<String> it = in.keys();
            while (it.hasNext()) {
                String k = it.next();
                merged.put(k, in.get(k));
            }
            prefs.edit().putString("config", merged.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "saveConfig: " + e);
        }
    }

    // ------------------------------------------------------------------ catalog

    private JSONObject file(String name, String url, long size) {
        JSONObject f = new JSONObject();
        try {
            f.put("name", name);
            f.put("url", url);
            f.put("size", size);
        } catch (Exception ignored) {}
        return f;
    }

    private JSONObject entry(String id, String kind, String name, String label, String desc, boolean rec, JSONArray files) {
        JSONObject e = new JSONObject();
        try {
            e.put("id", id);
            e.put("kind", kind);
            e.put("name", name);
            e.put("label", label);
            e.put("desc", desc);
            e.put("recommended", rec);
            e.put("files", files);
            long total = 0;
            for (int i = 0; i < files.length(); i++) total += files.getJSONObject(i).optLong("size", 0);
            e.put("size", total);
        } catch (Exception ignored) {}
        return e;
    }

    private JSONArray catalog() {
        JSONArray a = new JSONArray();
        try {
            String hf = "https://huggingface.co/";
            // ---- ASR ----
            a.put(entry("asr-small", "asr", "ggml-small-q5_1.bin", "Whisper Small · q5_1",
                    "မြန်မာအသံ မှတ်သားမှု အကောင်းဆုံး — 4GB RAM အတွက် အကြံပြုထားသည်",
                    true, new JSONArray().put(file("ggml-small-q5_1.bin",
                            hf + "ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin", 190085487L))));
            a.put(entry("asr-base", "asr", "ggml-base-q5_1.bin", "Whisper Base · q5_1",
                    "မြန်ဆန် — တိကျမှု နည်းနည်းလျော့ (မြန်မာအသံ အတော်အသင့်)",
                    false, new JSONArray().put(file("ggml-base-q5_1.bin",
                            hf + "ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin", 59707625L))));
            a.put(entry("asr-tiny", "asr", "ggml-tiny-q5_1.bin", "Whisper Tiny · q5_1",
                    "အပေါ့ဆုံး — အင်္ဂလိပ်အသံအတွက် သင့်တော်၊ မြန်မာအသံ တိကျမှု နည်း",
                    false, new JSONArray().put(file("ggml-tiny-q5_1.bin",
                            hf + "ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin", 32152673L))));
            // ---- TTS voices (Nara Mini v1) ----
            String nara = hf + "YeeNyunn/nara-mini-v1/resolve/main/onnx/";
            String[] voices = {"shoon", "thazin", "ko-banyar", "htet-myat"};
            String[] labels = {"Shoon · အမျိုးသမီးအသံ", "Thazin · အမျိုးသမီးအသံ", "Ko Banyar · အမျိုးသားအသံ", "Htet Myat · အမျိုးသားအသံ"};
            long[] vjsonSizes = {40669L, 46149L, 46161L, 46300L};
            for (int i = 0; i < voices.length; i++) {
                String v = voices[i];
                JSONArray files = new JSONArray()
                        .put(file("voice.json", nara + v + "/voice.json", vjsonSizes[i]))
                        .put(file("encoder.onnx", nara + v + "/encoder.onnx", 78268090L))
                        .put(file("decoder.onnx", nara + v + "/decoder.onnx", 111686677L));
                a.put(entry("tts-" + v, "tts", v, "Nara · " + labels[i],
                        "မြန်မာ + အင်္ဂလိပ် စာသားကို အသံဖြင့် ဖတ်ပြသည့် မော်ဒယ် (Nara Mini v1, offline)",
                        i == 0, files));
            }
        } catch (Exception ignored) {}
        return a;
    }

    private JSONObject findEntry(String id) {
        JSONArray a = catalog();
        for (int i = 0; i < a.length(); i++) {
            JSONObject e = a.optJSONObject(i);
            if (e != null && id.equals(e.optString("id"))) return e;
        }
        return null;
    }

    private File targetFile(JSONObject entry, JSONObject f) {
        String kind = entry.optString("kind");
        if ("tts".equals(kind)) {
            return new File(new File(modelsDir("tts"), entry.optString("name")), f.optString("name"));
        }
        return new File(modelsDir(kind), f.optString("name"));
    }

    private boolean isInstalled(JSONObject entry) {
        JSONArray files = entry.optJSONArray("files");
        if (files == null || files.length() == 0) return false;
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            File t = targetFile(entry, f);
            long want = f.optLong("size", 0);
            if (!t.isFile() || t.length() <= 0) return false;
            if ("voice.json".equals(f.optString("name"))) continue;
            if (want > 0 && t.length() != want) return false;
        }
        return true;
    }

    private JSONObject describe(JSONObject entry) {
        JSONObject o = new JSONObject();
        try {
            Iterator<String> it = entry.keys();
            while (it.hasNext()) {
                String k = it.next();
                o.put(k, entry.get(k));
            }
            o.put("installed", isInstalled(entry));
        } catch (Exception ignored) {}
        return o;
    }

    // ------------------------------------------------------------------ ASR

    private void beginRecording() {
        if (asrRecording) return;
        asrExec.execute(this::recordAndTranscribe);
    }

    private static final class ShortBuf {
        short[] data;
        int len = 0;
        ShortBuf(int cap) { data = new short[cap]; }
        void add(short[] src, int n) {
            if (len + n > data.length) {
                int cap = Math.max(data.length * 2, len + n);
                short[] nd = new short[cap];
                System.arraycopy(data, 0, nd, 0, len);
                data = nd;
            }
            System.arraycopy(src, 0, data, len, n);
            len += n;
        }
    }

    private void recordAndTranscribe() {
        asrRecording = true;
        AudioRecord rec = null;
        ShortBuf acc = new ShortBuf(SR * 10);
        boolean speech = false;
        boolean cancelled = false;
        try {
            int minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf, SR);
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                emitAsr("error", "မိုက်ခရိုဖုန်း မရနိုင်ပါ");
                return;
            }
            rec.startRecording();
            emitAsr("recording", "");

            short[] chunk = new short[1600];
            long t0 = SystemClock.elapsedRealtime();
            long lastVoice = 0;
            long lastLevel = 0;
            while (true) {
                int n = rec.read(chunk, 0, chunk.length);
                if (n <= 0) break;
                acc.add(chunk, n);
                double sum = 0;
                for (int i = 0; i < n; i++) {
                    double v = chunk[i];
                    sum += v * v;
                }
                int rms = (int) Math.sqrt(sum / Math.max(1, n));
                long now = SystemClock.elapsedRealtime();
                if (rms > 420) {
                    speech = true;
                    lastVoice = now;
                }
                if (now - lastLevel > 90) {
                    lastLevel = now;
                    emitAsrLevel(rms, (int) (now - t0));
                }
                if (asrCancel) { cancelled = true; break; }
                if (asrStop) break;
                long elapsed = now - t0;
                if (!speech && elapsed > 9000) break;
                // hold-to-record: keep recording until the finger is released (asrStop), no silence auto-stop
                if (elapsed > 28000) break;
            }
        } catch (Throwable t) {
            Log.e(TAG, "record failed", t);
            emitAsr("error", "အသံဖမ်းယူမှု အမှား: " + t.getMessage());
            cancelled = true;
        } finally {
            if (rec != null) {
                try { rec.stop(); } catch (Throwable ignored) {}
                rec.release();
            }
            asrRecording = false;
        }
        if (cancelled) {
            emitAsr("idle", "");
            return;
        }
        if (!speech || acc.len < SR / 3) {
            emitAsr("empty", "အသံ မကြားပါ — ထပ်ပြောပါ");
            return;
        }

        emitAsr("transcribing", "");
        try {
            JSONObject cfg = config();
            String model = cfg.optString("asrModel", "ggml-small-q5_1.bin");
            File f = new File(modelsDir("asr"), model);
            if (!f.isFile()) {
                emitAsr("error", "အသံမှတ်သားမော်ဒယ် မရှိသေးပါ — မော်ဒယ်များ ဒေါင်းလုဒ်လုပ်ပါ");
                return;
            }
            if (asrHandle == 0 || !model.equals(asrLoaded)) {
                if (asrHandle != 0) {
                    NativeEngine.asrFree(asrHandle);
                    asrHandle = 0;
                }
                asrHandle = NativeEngine.asrLoad(f.getAbsolutePath());
                if (asrHandle == 0) {
                    emitAsr("error", "အသံမှတ်သားမော်ဒယ် တင်၍မရပါ");
                    return;
                }
                asrLoaded = model;
            }
            int n = acc.len;
            short[] pcm = acc.data;
            if (n < SR) {
                short[] padded = new short[SR];
                System.arraycopy(pcm, 0, padded, 0, n);
                pcm = padded;
                n = SR;
            }
            String lang = cfg.optString("asrLang", "my");
            String text = NativeEngine.asrTranscribe(asrHandle, pcm, n, lang, cfg.optInt("threads", defaultThreads()));
            if (text == null) {
                emitAsr("error", "အသံမှတ်သားမှု မအောင်မြင်ပါ");
                return;
            }
            text = text.trim();
            if (text.isEmpty()) {
                emitAsr("empty", "စာသား မထွက်ပါ — ထပ်စမ်းပါ");
                return;
            }
            try {
                JSONObject o = new JSONObject();
                o.put("type", "asr");
                o.put("state", "done");
                o.put("text", text);
                event(o);
            } catch (Exception ignored) {}
        } catch (Throwable t) {
            Log.e(TAG, "asr failed", t);
            emitAsr("error", "အသံမှတ်သားမှု အမှား: " + t.getMessage());
        }
    }

    // ------------------------------------------------------------------ TTS (native ORT)

    private String requestPlan(String text, String voice) throws Exception {
        long t0 = SystemClock.elapsedRealtime();
        while (!g2pReady && !ttsCancel && SystemClock.elapsedRealtime() - t0 < 10000) {
            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
        }
        if (ttsCancel) return null;
        final String reqId = "g" + (++g2pSeq);
        final String js = "window.SayaG2P&&SayaG2P.plan(" + JSONObject.quote(text) + ","
                + JSONObject.quote(voice) + ",22," + JSONObject.quote(reqId) + ")";
        ui.post(() -> {
            if (ttsWeb != null) ttsWeb.evaluateJavascript(js, null);
        });
        long waitUntil = SystemClock.elapsedRealtime() + 20000;
        synchronized (g2pLock) {
            while (SystemClock.elapsedRealtime() < waitUntil && !ttsCancel) {
                if (reqId.equals(g2pReqId) && g2pJson != null) {
                    String out = g2pJson;
                    g2pReqId = null;
                    g2pJson = null;
                    return out;
                }
                try { g2pLock.wait(150); } catch (InterruptedException ignored) {}
            }
        }
        return null;
    }

    private void ttsSpeak(final String text, final String voiceOverride, final JSONObject profile) {
        ttsBusy = true;
        try {
            ttsSpeakInner(text, voiceOverride, profile);
        } finally {
            ttsBusy = false;
        }
    }

    private AudioTrack newTrack(int sr) {
        int minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        // 6 s stream buffer: synthesis of chunk N+1 overlaps playback of chunk N (no gaps, faster first word)
        int bufBytes = Math.max(minBuf, sr * 2 * 6);
        return new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
    }

    // ------------------------------------------------------------------ preview cache (v1.4)

    private File previewDir() {
        File d = new File(getFilesDir(), "preview");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private String previewBase(String key) {
        return String.valueOf(key == null ? "" : key).replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private File previewPcm(String key) { return new File(previewDir(), previewBase(key) + ".pcm"); }
    private File previewSr(String key) { return new File(previewDir(), previewBase(key) + ".sr"); }

    private void writePreviewCache(String key, byte[] pcm, int sr) {
        try {
            File dir = previewDir();
            File dst = previewPcm(key);
            File tmp = new File(dir, previewBase(key) + ".tmp");
            java.nio.file.Files.write(tmp.toPath(), pcm);
            if (dst.exists()) dst.delete();
            if (!tmp.renameTo(dst)) {
                java.nio.file.Files.write(dst.toPath(), pcm);
                tmp.delete();
            }
            java.nio.file.Files.write(previewSr(key).toPath(), String.valueOf(sr).getBytes(StandardCharsets.UTF_8));
            Log.i(TAG, "preview cached " + key + " bytes=" + pcm.length);
        } catch (Throwable t) {
            Log.w(TAG, "preview cache write failed: " + t);
        }
    }

    /** Plays a cached preview PCM (instant, no model load, no G2P). Returns false on cache miss. */
    private boolean playPreviewCache(String key) {
        File pcmFile = previewPcm(key);
        File srFile = previewSr(key);
        if (!pcmFile.isFile() || !srFile.isFile() || pcmFile.length() < 2000) return false;
        AudioTrack track = null;
        boolean announced = false;
        try {
            int sr = Integer.parseInt(new String(java.nio.file.Files.readAllBytes(srFile.toPath()), StandardCharsets.UTF_8).trim());
            byte[] raw = java.nio.file.Files.readAllBytes(pcmFile.toPath());
            int n = raw.length / 2;
            short[] pcm = new short[n];
            for (int i = 0; i < n; i++) pcm[i] = (short) ((raw[2 * i] & 0xFF) | (raw[2 * i + 1] << 8));
            track = newTrack(sr);
            ttsTrack = track;
            track.play();
            announced = true;
            emitTts("playing", "");
            int written = 0;
            while (written < n && !ttsCancel) {
                int w = track.write(pcm, written, Math.min(4096, n - written));
                if (w <= 0) break;
                written += w;
            }
            if (!ttsCancel) {
                long expectedMs = written * 1000L / Math.max(1, sr);
                long deadline = SystemClock.elapsedRealtime() + expectedMs + 2500;
                while (!ttsCancel && track.getPlaybackHeadPosition() < written && SystemClock.elapsedRealtime() < deadline) {
                    try { Thread.sleep(40); } catch (InterruptedException ignored) {}
                }
                emitTts("done", "cache");
            }
            emitTts("idle", "");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "preview cache play failed: " + t);
            if (announced) { emitTts("idle", ""); return true; }
            return false;
        } finally {
            ttsTrack = null;
            if (track != null) {
                try { track.pause(); track.flush(); } catch (Throwable ignored) {}
                try { track.stop(); } catch (Throwable ignored) {}
                try { track.release(); } catch (Throwable ignored) {}
            }
        }
    }

    private void ttsSpeakInner(final String text, final String voiceOverride, final JSONObject profile) {
        ttsCancel = false;
        final JSONObject cfg = config();
        String voice = voiceOverride != null && !voiceOverride.isEmpty()
                ? voiceOverride : cfg.optString("ttsVoice", "shoon");
        if ((voice == null || voice.isEmpty()) && profile != null) {
            voice = profile.optString("baseVoice", "shoon");
        }
        if (voice == null || voice.isEmpty()) voice = "shoon";
        final String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) {
            emitTts("idle", "");
            return;
        }
        final boolean isVip = voice.startsWith("vip-");
        String baseVoice = voice;
        float[] vipEmb = null;
        if (isVip) {
            try {
                emitTts("loading", "vip");
                loadVipIfNeeded(cfg.optInt("threads", defaultThreads()));
                if (!vip.has(voice)) {
                    emitTts("error", "VIP အသံ မတွေ့ပါ: " + voice);
                    emitTts("idle", "");
                    return;
                }
                baseVoice = vip.baseVoiceOf(voice);
                vipEmb = vip.embedding(voice);
            } catch (Throwable t) {
                Log.e(TAG, "vip load failed", t);
                emitTts("error", "VIP engine တင်၍မရပါ: " + t.getMessage());
                emitTts("idle", "");
                return;
            }
        }
        File dir = new File(new File(modelsDir("tts"), baseVoice), "");
        if (!new File(dir, "encoder.onnx").isFile() || !new File(dir, "decoder.onnx").isFile()
                || !new File(dir, "voice.json").isFile()) {
            emitTts("error", "မြန်မာအသံ မော်ဒယ် မထည့်ရသေးပါ — မော်ဒယ်များ ထပ်ထည့်ပါ");
            emitTts("idle", "");
            return;
        }
        AudioTrack track = null;
        try {
            emitTts("speaking", "");
            if (!tts.isLoadedFor(baseVoice)) {
                emitTts("loading", "model:0");
                final int th = cfg.optInt("threads", defaultThreads());
                long tl = SystemClock.elapsedRealtime();
                tts.load(dir, th, (pct, phase) -> emitTts("loading", "model:" + pct));
                Log.i(TAG, "tts load " + baseVoice + " ms=" + (SystemClock.elapsedRealtime() - tl));
                emitTts("loaded", baseVoice);
            }
            if (ttsCancel) { emitTts("idle", ""); return; }

            long tp = SystemClock.elapsedRealtime();
            String json = requestPlan(clean, baseVoice);
            if (ttsCancel) { emitTts("idle", ""); return; }
            if (json == null) {
                emitTts("error", "စာသားဖတ်ရန် ပြင်ဆင်မှု အချိန်ကုန်သွားသည်");
                emitTts("idle", "");
                return;
            }
            JSONObject plan = new JSONObject(json);
            if (!plan.optBoolean("ok", false)) {
                emitTts("error", plan.optString("error", "စာသားဖြင့် ဖတ်၍မရပါ"));
                emitTts("idle", "");
                return;
            }
            JSONArray chunks = plan.optJSONArray("chunks");
            if (chunks == null || chunks.length() == 0) { emitTts("idle", ""); return; }
            Log.i(TAG, "tts plan " + baseVoice + " ms=" + (SystemClock.elapsedRealtime() - tp) + " chunks=" + chunks.length());
            final int sr = plan.optInt("sampleRate", 24000);
            final int outSr = isVip ? VIP_SR : sr;
            final int gap = outSr / 5;

            float semis = profile != null ? (float) profile.optDouble("semitones", 0) : 0f;
            float bright = profile != null ? (float) profile.optDouble("brightnessDb", 0) : 0f;
            float speed = profile != null ? (float) profile.optDouble("speed", 1.0) : 1f;
            boolean useClone = profile != null && (Math.abs(semis) > 0.01f || Math.abs(bright) > 0.2f || Math.abs(speed - 1f) > 0.01f);

            track = newTrack(outSr);
            ttsTrack = track;
            track.play();

            long framesWritten = 0;
            boolean spoke = false;
            for (int ci = 0; ci < chunks.length(); ci++) {
                if (ttsCancel) break;
                JSONObject ch = chunks.optJSONObject(ci);
                if (ch == null) continue;
                JSONArray ta = ch.optJSONArray("tokens");
                JSONArray sa = ch.optJSONArray("style");
                if (ta == null || ta.length() == 0 || sa == null) continue;
                int[] tokens = new int[ta.length()];
                for (int i = 0; i < tokens.length; i++) tokens[i] = ta.optInt(i);
                float[] style = new float[sa.length()];
                for (int i = 0; i < style.length; i++) style[i] = (float) sa.optDouble(i);

                long ct0 = SystemClock.elapsedRealtime();
                float[] samples = tts.runChunk(tokens, style);
                Log.i(TAG, "tts chunk " + ci + ": tokens=" + tokens.length + " samples=" + samples.length
                        + " ms=" + (SystemClock.elapsedRealtime() - ct0));
                if (ttsCancel) break;
                if (isVip) {
                    long vt0 = SystemClock.elapsedRealtime();
                    samples = vip.convert(samples, sr, vipEmb);
                    Log.i(TAG, "vip convert " + ci + ": samples=" + samples.length
                            + " ms=" + (SystemClock.elapsedRealtime() - vt0));
                    if (ttsCancel) break;
                } else if (useClone) {
                    samples = VoiceClone.apply(samples, sr, semis, bright, speed);
                }
                boolean last = ci == chunks.length() - 1;
                int total = samples.length + (last ? 0 : gap);
                short[] pcm = new short[total];
                for (int i = 0; i < samples.length; i++) {
                    float v = samples[i];
                    if (v > 1f) v = 1f;
                    if (v < -1f) v = -1f;
                    pcm[i] = (short) (v * 32767f);
                }
                int written = 0;
                while (written < pcm.length && !ttsCancel) {
                    int n = track.write(pcm, written, Math.min(4096, pcm.length - written));
                    if (n <= 0) break;
                    written += n;
                    framesWritten += n;
                    if (!spoke) { spoke = true; emitTts("playing", ""); }
                }
            }
            if (!ttsCancel && track != null) {
                long expectedMs = framesWritten * 1000L / Math.max(1, outSr);
                long deadline = SystemClock.elapsedRealtime() + expectedMs + 2500;
                while (!ttsCancel && track.getPlaybackHeadPosition() < framesWritten
                        && SystemClock.elapsedRealtime() < deadline) {
                    try { Thread.sleep(40); } catch (InterruptedException ignored) {}
                }
            }
            if (!ttsCancel) emitTts("done", String.valueOf(chunks.length()));
            emitTts("idle", "");
        } catch (Throwable t) {
            Log.e(TAG, "ttsSpeak failed", t);
            if (!ttsCancel) {
                emitTts("error", String.valueOf(t.getMessage()));
                emitTts("idle", "");
            }
        } finally {
            ttsTrack = null;
            if (track != null) {
                try { track.pause(); track.flush(); } catch (Throwable ignored) {}
                try { track.stop(); } catch (Throwable ignored) {}
                try { track.release(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Shared synthesis path for previews (cached) and background warming.
     * When {@code silent} is true nothing is played and no TTS events are emitted; the
     * PCM is only written to the preview cache under {@code cacheKey}.
     */
    private void synthToCache(final String text, final String voiceOverride, final JSONObject profile,
                              final String cacheKey, final boolean silent) {
        final JSONObject cfg = config();
        String voice = voiceOverride != null && !voiceOverride.isEmpty()
                ? voiceOverride : cfg.optString("ttsVoice", "shoon");
        if ((voice == null || voice.isEmpty()) && profile != null) voice = profile.optString("baseVoice", "shoon");
        if (voice == null || voice.isEmpty()) voice = "shoon";
        final String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) return;
        final boolean isVip = voice.startsWith("vip-");
        String baseVoice = voice;
        float[] vipEmb = null;
        if (isVip) {
            try {
                if (!silent) emitTts("loading", "vip");
                loadVipIfNeeded(cfg.optInt("threads", defaultThreads()));
                if (!vip.has(voice)) {
                    if (!silent) { emitTts("error", "VIP အသံ မတွေ့ပါ: " + voice); emitTts("idle", ""); }
                    return;
                }
                baseVoice = vip.baseVoiceOf(voice);
                vipEmb = vip.embedding(voice);
            } catch (Throwable t) {
                Log.e(TAG, "vip load failed", t);
                if (!silent) { emitTts("error", "VIP engine တင်၍မရပါ: " + t.getMessage()); emitTts("idle", ""); }
                return;
            }
        }
        File dir = new File(new File(modelsDir("tts"), baseVoice), "");
        if (!new File(dir, "encoder.onnx").isFile() || !new File(dir, "decoder.onnx").isFile()
                || !new File(dir, "voice.json").isFile()) {
            if (!silent) { emitTts("error", "မြန်မာအသံ မော်ဒယ် မထည့်ရသေးပါ — မော်ဒယ်များ ထပ်ထည့်ပါ"); emitTts("idle", ""); }
            return;
        }
        AudioTrack track = null;
        try {
            if (!silent) emitTts("speaking", "");
            if (!tts.isLoadedFor(baseVoice)) {
                if (!silent) emitTts("loading", "model:0");
                final int th = cfg.optInt("threads", defaultThreads());
                long tl = SystemClock.elapsedRealtime();
                tts.load(dir, th, (pct, phase) -> { if (!silent) emitTts("loading", "model:" + pct); });
                Log.i(TAG, "tts load " + baseVoice + " ms=" + (SystemClock.elapsedRealtime() - tl));
                if (!silent) emitTts("loaded", baseVoice);
            }
            if (ttsCancel) { if (!silent) emitTts("idle", ""); return; }

            String json = requestPlan(clean, baseVoice);
            if (ttsCancel) { if (!silent) emitTts("idle", ""); return; }
            if (json == null) {
                if (!silent) { emitTts("error", "စာသားဖတ်ရန် ပြင်ဆင်မှု အချိန်ကုန်သွားသည်"); emitTts("idle", ""); }
                return;
            }
            JSONObject plan = new JSONObject(json);
            if (!plan.optBoolean("ok", false)) {
                if (!silent) { emitTts("error", plan.optString("error", "စာသားဖြင့် ဖတ်၍မရပါ")); emitTts("idle", ""); }
                return;
            }
            JSONArray chunks = plan.optJSONArray("chunks");
            if (chunks == null || chunks.length() == 0) { if (!silent) emitTts("idle", ""); return; }
            final int sr = plan.optInt("sampleRate", 24000);
            final int outSr = isVip ? VIP_SR : sr;
            final int gap = outSr / 5;

            float semis = profile != null ? (float) profile.optDouble("semitones", 0) : 0f;
            float bright = profile != null ? (float) profile.optDouble("brightnessDb", 0) : 0f;
            float speed = profile != null ? (float) profile.optDouble("speed", 1.0) : 1f;
            boolean useClone = profile != null && (Math.abs(semis) > 0.01f || Math.abs(bright) > 0.2f || Math.abs(speed - 1f) > 0.01f);

            if (!silent) {
                track = newTrack(outSr);
                ttsTrack = track;
                track.play();
            }
            ByteArrayOutputStream cache = new ByteArrayOutputStream();
            long framesWritten = 0;
            boolean spoke = false;
            for (int ci = 0; ci < chunks.length(); ci++) {
                if (ttsCancel) break;
                JSONObject ch = chunks.optJSONObject(ci);
                if (ch == null) continue;
                JSONArray ta = ch.optJSONArray("tokens");
                JSONArray sa = ch.optJSONArray("style");
                if (ta == null || ta.length() == 0 || sa == null) continue;
                int[] tokens = new int[ta.length()];
                for (int i = 0; i < tokens.length; i++) tokens[i] = ta.optInt(i);
                float[] style = new float[sa.length()];
                for (int i = 0; i < style.length; i++) style[i] = (float) sa.optDouble(i);

                long ct0 = SystemClock.elapsedRealtime();
                float[] samples = tts.runChunk(tokens, style);
                Log.i(TAG, "preview chunk " + ci + ": tokens=" + tokens.length + " samples=" + samples.length
                        + " ms=" + (SystemClock.elapsedRealtime() - ct0) + " silent=" + silent);
                if (ttsCancel) break;
                if (isVip) {
                    long vt0 = SystemClock.elapsedRealtime();
                    samples = vip.convert(samples, sr, vipEmb);
                    Log.i(TAG, "vip convert " + ci + ": samples=" + samples.length
                            + " ms=" + (SystemClock.elapsedRealtime() - vt0));
                    if (ttsCancel) break;
                } else if (useClone) {
                    samples = VoiceClone.apply(samples, sr, semis, bright, speed);
                }
                boolean last = ci == chunks.length() - 1;
                int total = samples.length + (last ? 0 : gap);
                short[] pcm = new short[total];
                for (int i = 0; i < samples.length; i++) {
                    float v = samples[i];
                    if (v > 1f) v = 1f;
                    if (v < -1f) v = -1f;
                    pcm[i] = (short) (v * 32767f);
                }
                for (int i = 0; i < total; i++) {
                    cache.write(pcm[i] & 0xFF);
                    cache.write((pcm[i] >> 8) & 0xFF);
                }
                if (track != null) {
                    int written = 0;
                    while (written < pcm.length && !ttsCancel) {
                        int n = track.write(pcm, written, Math.min(4096, pcm.length - written));
                        if (n <= 0) break;
                        written += n;
                        framesWritten += n;
                        if (!spoke) { spoke = true; emitTts("playing", ""); }
                    }
                }
            }
            if (!ttsCancel && cacheKey != null && cache.size() > 2000) {
                writePreviewCache(cacheKey, cache.toByteArray(), outSr);
            }
            if (!silent) {
                if (!ttsCancel && track != null) {
                    long expectedMs = framesWritten * 1000L / Math.max(1, outSr);
                    long deadline = SystemClock.elapsedRealtime() + expectedMs + 2500;
                    while (!ttsCancel && track.getPlaybackHeadPosition() < framesWritten
                            && SystemClock.elapsedRealtime() < deadline) {
                        try { Thread.sleep(40); } catch (InterruptedException ignored) {}
                    }
                }
                if (!ttsCancel) emitTts("done", String.valueOf(chunks.length()));
                emitTts("idle", "");
            }
        } catch (Throwable t) {
            Log.e(TAG, "synthToCache failed", t);
            if (!silent && !ttsCancel) {
                emitTts("error", String.valueOf(t.getMessage()));
                emitTts("idle", "");
            }
        } finally {
            if (!silent) ttsTrack = null;
            if (track != null) {
                try { track.pause(); track.flush(); } catch (Throwable ignored) {}
                try { track.stop(); } catch (Throwable ignored) {}
                try { track.release(); } catch (Throwable ignored) {}
            }
        }
    }

    // ------------------------------------------------------------------ audio export (WAV → Download/SayaGyi)

    private static void putLE16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void putLE32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static byte[] wavBytes(byte[] pcm, int sampleRate) throws IOException {
        int dataLen = pcm.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataLen);
        byte[] h = new byte[44];
        h[0] = 'R'; h[1] = 'I'; h[2] = 'F'; h[3] = 'F';
        putLE32(h, 4, 36 + dataLen);
        h[8] = 'W'; h[9] = 'A'; h[10] = 'V'; h[11] = 'E';
        h[12] = 'f'; h[13] = 'm'; h[14] = 't'; h[15] = ' ';
        putLE32(h, 16, 16);
        putLE16(h, 20, 1);              // PCM
        putLE16(h, 22, 1);              // mono
        putLE32(h, 24, sampleRate);
        putLE32(h, 28, sampleRate * 2); // byte rate
        putLE16(h, 32, 2);              // block align
        putLE16(h, 34, 16);             // bits
        h[36] = 'd'; h[37] = 'a'; h[38] = 't'; h[39] = 'a';
        putLE32(h, 40, dataLen);
        out.write(h);
        out.write(pcm);
        return out.toByteArray();
    }

    private static String sanitizeLabel(String s) {
        String x = String.valueOf(s == null ? "" : s).trim().replaceAll("[^A-Za-z0-9\\u1000-\\u109F]+", "_");
        if (x.isEmpty()) x = "voice";
        if (x.length() > 28) x = x.substring(0, 28);
        return x;
    }

    private String saveToDownloads(String name, byte[] wav) throws Exception {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav");
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SayaGyi");
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new IOException("MediaStore insert failed");
        try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
            if (os == null) throw new IOException("openOutputStream failed");
            os.write(wav);
            os.flush();
        }
        cv.clear();
        cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
        getContentResolver().update(uri, cv, null, null);
        return "Download/SayaGyi/" + name;
    }

    /** Renders the given text with the current/base/VIP/clone voice to a WAV in Downloads. */
    private void exportInternal(String text, String voiceArg, JSONObject profile, String label) {
        final String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) { emitTts("error", "စာသား မရှိပါ"); return; }
        try {
            JSONObject cfg = config();
            String voice = voiceArg != null && !voiceArg.isEmpty() ? voiceArg : cfg.optString("ttsVoice", "shoon");
            if ((voice == null || voice.isEmpty()) && profile != null) voice = profile.optString("baseVoice", "shoon");
            if (voice == null || voice.isEmpty()) voice = "shoon";
            boolean isVip = voice.startsWith("vip-");
            String baseVoice = voice;
            float[] vipEmb = null;
            emitTts("exporting", "0");
            if (isVip) {
                loadVipIfNeeded(cfg.optInt("threads", defaultThreads()));
                if (!vip.has(voice)) { emitTts("error", "VIP အသံ မတွေ့ပါ: " + voice); return; }
                baseVoice = vip.baseVoiceOf(voice);
                vipEmb = vip.embedding(voice);
            }
            File dir = new File(new File(modelsDir("tts"), baseVoice), "");
            if (!new File(dir, "encoder.onnx").isFile() || !new File(dir, "decoder.onnx").isFile()
                    || !new File(dir, "voice.json").isFile()) {
                emitTts("error", "မြန်မာအသံ မော်ဒယ် မထည့်ရသေးပါ — မော်ဒယ်များ ထပ်ထည့်ပါ");
                return;
            }
            if (!tts.isLoadedFor(baseVoice)) {
                emitTts("exporting", "loading");
                tts.load(dir, cfg.optInt("threads", defaultThreads()), null);
            }
            if (ttsCancel) { emitTts("idle", ""); return; }
            String json = requestPlan(clean, baseVoice);
            if (ttsCancel) { emitTts("idle", ""); return; }
            if (json == null) { emitTts("error", "စာသားဖတ်ရန် ပြင်ဆင်မှု အချိန်ကုန်သွားသည်"); return; }
            JSONObject plan = new JSONObject(json);
            if (!plan.optBoolean("ok", false)) { emitTts("error", plan.optString("error", "စာသားဖြင့် ဖတ်၍မရပါ")); return; }
            JSONArray chunks = plan.optJSONArray("chunks");
            if (chunks == null || chunks.length() == 0) { emitTts("error", "ဖတ်ပြရန် စာသား မထွက်ပါ"); return; }
            int sr = plan.optInt("sampleRate", 24000);
            int outSr = isVip ? VIP_SR : sr;
            int gap = outSr / 5;
            float semis = profile != null ? (float) profile.optDouble("semitones", 0) : 0f;
            float bright = profile != null ? (float) profile.optDouble("brightnessDb", 0) : 0f;
            float speed = profile != null ? (float) profile.optDouble("speed", 1.0) : 1f;
            boolean useClone = profile != null && (Math.abs(semis) > 0.01f || Math.abs(bright) > 0.2f || Math.abs(speed - 1f) > 0.01f);

            long t0 = SystemClock.elapsedRealtime();
            ByteArrayOutputStream pcmOut = new ByteArrayOutputStream();
            for (int ci = 0; ci < chunks.length(); ci++) {
                if (ttsCancel) { emitTts("idle", ""); return; }
                emitTts("exporting", (ci + 1) + "/" + chunks.length());
                JSONObject ch = chunks.optJSONObject(ci);
                if (ch == null) continue;
                JSONArray ta = ch.optJSONArray("tokens");
                JSONArray sa = ch.optJSONArray("style");
                if (ta == null || ta.length() == 0 || sa == null) continue;
                int[] tokens = new int[ta.length()];
                for (int i = 0; i < tokens.length; i++) tokens[i] = ta.optInt(i);
                float[] style = new float[sa.length()];
                for (int i = 0; i < style.length; i++) style[i] = (float) sa.optDouble(i);
                float[] samples = tts.runChunk(tokens, style);
                if (isVip) samples = vip.convert(samples, sr, vipEmb);
                else if (useClone) samples = VoiceClone.apply(samples, sr, semis, bright, speed);
                boolean last = ci == chunks.length() - 1;
                int total = samples.length + (last ? 0 : gap);
                for (int i = 0; i < total; i++) {
                    float v = i < samples.length ? samples[i] : 0f;
                    if (v > 1f) v = 1f;
                    if (v < -1f) v = -1f;
                    int s16 = (int) Math.round(v * 32767f);
                    pcmOut.write(s16 & 0xFF);
                    pcmOut.write((s16 >> 8) & 0xFF);
                }
            }
            if (ttsCancel) { emitTts("idle", ""); return; }
            byte[] wav = wavBytes(pcmOut.toByteArray(), outSr);
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(new java.util.Date());
            String name = "SayaGyi_" + sanitizeLabel(label.isEmpty() ? voice : label) + "_" + stamp + ".wav";
            String saved = saveToDownloads(name, wav);
            Log.i(TAG, "export " + saved + " bytes=" + wav.length + " sr=" + outSr
                    + " ms=" + (SystemClock.elapsedRealtime() - t0));
            emitTts("exported", saved);
        } catch (Throwable t) {
            Log.e(TAG, "export failed", t);
            emitTts("error", "သိမ်း၍မရပါ: " + t.getMessage());
        }
    }

    // ------------------------------------------------------------------ My Voice (clone)

    private void beginCloneRecording() {
        if (cloneRecording) return;
        cloneCancel = false;
        cloneStop = false;
        cloneExec.execute(this::recordSample);
    }

    /** Records up to 20 s of the user's own voice for the voice profile. */
    private void recordSample() {
        cloneRecording = true;
        AudioRecord rec = null;
        ShortBuf acc = new ShortBuf(SR * 22);
        boolean speech = false;
        boolean cancelled = false;
        try {
            int minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf, SR);
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                emitClone("error", "မိုက်ခရိုဖုန်း မရနိုင်ပါ", null);
                return;
            }
            rec.startRecording();
            emitClone("recording", "", null);

            short[] chunk = new short[1600];
            long t0 = SystemClock.elapsedRealtime();
            long lastVoice = 0;
            long lastLevel = 0;
            while (true) {
                int n = rec.read(chunk, 0, chunk.length);
                if (n <= 0) break;
                acc.add(chunk, n);
                double sum = 0;
                for (int i = 0; i < n; i++) {
                    double v = chunk[i];
                    sum += v * v;
                }
                int rms = (int) Math.sqrt(sum / Math.max(1, n));
                long now = SystemClock.elapsedRealtime();
                if (rms > 380) {
                    speech = true;
                    lastVoice = now;
                }
                if (now - lastLevel > 90) {
                    lastLevel = now;
                    emitCloneLevel(rms, (int) (now - t0));
                }
                if (cloneCancel) { cancelled = true; break; }
                if (cloneStop) break;
                long elapsed = now - t0;
                if (!speech && elapsed > 12000) break;
                if (speech && now - lastVoice > 1600 && elapsed > 4000) break;
                if (elapsed > 20000) break;
            }
        } catch (Throwable t) {
            Log.e(TAG, "clone record failed", t);
            emitClone("error", "အသံဖမ်းယူမှု အမှား: " + t.getMessage(), null);
            cancelled = true;
        } finally {
            if (rec != null) {
                try { rec.stop(); } catch (Throwable ignored) {}
                rec.release();
            }
            cloneRecording = false;
        }
        if (cancelled) {
            emitClone("idle", "", null);
            return;
        }
        if (!speech || acc.len < SR * 2) {
            emitClone("empty", "အသံ မကြားပါ — စာကြောင်းတစ်ကြောင်း ဖတ်ပြီး ပြန်စမ်းပါ", null);
            return;
        }
        short[] sample = new short[acc.len];
        System.arraycopy(acc.data, 0, sample, 0, acc.len);
        lastSample = sample;
        lastSampleLen = acc.len;
        try {
            JSONObject extra = new JSONObject();
            extra.put("seconds", acc.len / SR);
            emitClone("recorded", "", extra);
        } catch (Exception ignored) {
            emitClone("recorded", "", null);
        }
    }

    /** Analyses the recorded sample, calibrates against the preset voice, returns a profile. */
    private void buildClone(String name, String baseVoice) {
        short[] pcm = lastSample;
        int n = lastSampleLen;
        if (pcm == null || n < SR * 2) {
            emitClone("error", "အသံနမူနာ တိုလွန်းသည် — ၅ စက္ကန့်ခန့် ဖတ်ပါ", null);
            return;
        }
        try {
            emitClone("analyzing", "", null);
            float[] user = new float[n];
            for (int i = 0; i < n; i++) user[i] = pcm[i] / 32768f;
            VoiceClone.Stats us = VoiceClone.analyse(user, SR);
            if (us.f0 <= 0) {
                emitClone("error", "အသံအနိမ့်အမြင့် မတိုင်းနိုင်ပါ — ပိုရှင်းရှင်း ဖတ်ပါ", null);
                return;
            }

            String voice = baseVoice == null || baseVoice.isEmpty() ? "shoon" : baseVoice;
            JSONObject cfg = config();
            File dir = new File(new File(modelsDir("tts"), voice), "");
            if (!new File(dir, "encoder.onnx").isFile()) {
                emitClone("error", "အခြေခံအသံ မော်ဒယ် မထည့်ရသေးပါ — " + voice + " ကို အရင်ထည့်ပါ", null);
                return;
            }
            emitClone("calibrating", "", null);
            ttsCancel = false;
            if (!tts.isLoadedFor(voice)) {
                tts.load(dir, cfg.optInt("threads", defaultThreads()), null);
            }
            String calibText = "မင်္ဂလာပါ။ ကျွန်တော် နေကောင်းပါတယ်။";
            String json = requestPlan(calibText, voice);
            if (json == null) {
                emitClone("error", "အခြေခံအသံ စမ်းသပ်မှု အချိန်ကုန်သွားသည်", null);
                return;
            }
            JSONObject plan = new JSONObject(json);
            if (!plan.optBoolean("ok", false)) {
                emitClone("error", plan.optString("error", "အခြေခံအသံ စမ်းသပ်၍မရပါ"), null);
                return;
            }
            int sr = plan.optInt("sampleRate", 24000);
            JSONArray chunks = plan.getJSONArray("chunks");
            List<float[]> parts = new ArrayList<>();
            int totalLen = 0;
            for (int ci = 0; ci < chunks.length(); ci++) {
                JSONObject ch = chunks.getJSONObject(ci);
                JSONArray ta = ch.getJSONArray("tokens");
                JSONArray sa = ch.getJSONArray("style");
                int[] tokens = new int[ta.length()];
                for (int i = 0; i < tokens.length; i++) tokens[i] = ta.getInt(i);
                float[] style = new float[sa.length()];
                for (int i = 0; i < style.length; i++) style[i] = (float) sa.getDouble(i);
                float[] smp = tts.runChunk(tokens, style);
                parts.add(smp);
                totalLen += smp.length;
            }
            float[] preset = new float[totalLen];
            int off = 0;
            for (float[] p : parts) {
                System.arraycopy(p, 0, preset, off, p.length);
                off += p.length;
            }
            VoiceClone.Stats ps = VoiceClone.analyse(preset, sr);
            float semis = VoiceClone.semitonesFor(ps.f0, us.f0);
            float bright = VoiceClone.brightnessFor(ps.centroid, us.centroid);
            String id = "c" + System.currentTimeMillis();
            JSONObject prof = VoiceClone.profileJson(id, name == null || name.isEmpty() ? "ငါ့အသံ" : name,
                    us.f0, us.centroid, ps.f0, ps.centroid, semis, bright, 1.0f, voice);
            JSONObject extra = new JSONObject();
            extra.put("profile", prof);
            emitClone("done", "", extra);
        } catch (Throwable t) {
            Log.e(TAG, "buildClone failed", t);
            emitClone("error", "အသံပုံစံ ဖန်တီးမှု အမှား: " + t.getMessage(), null);
        }
    }

    // ------------------------------------------------------------------ downloads

    private HttpURLConnection openFollowing(String urlStr, long existing) throws IOException {
        String current = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", "SayaGyi/1.0");
            if (existing > 0) c.setRequestProperty("Range", "bytes=" + existing + "-");
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("redirect without location");
                if (loc.startsWith("/")) {
                    URL base = new URL(current);
                    loc = base.getProtocol() + "://" + base.getHost() + loc;
                }
                current = loc;
                continue;
            }
            return c;
        }
        throw new IOException("too many redirects");
    }

    private void runDownload(String id) {
        JSONObject e = findEntry(id);
        if (e == null) {
            emitDownload(id, "error", 0, 0, "မသိသော မော်ဒယ်");
            return;
        }
        if (isInstalled(e)) {
            long total = e.optLong("size", 0);
            emitDownload(id, "done", total, total, "");
            return;
        }
        dlCancel = false;
        JSONArray files = e.optJSONArray("files");
        long grandTotal = e.optLong("size", 0);
        long doneBefore = 0;
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            if (f == null) continue;
            File target = targetFile(e, f);
            File dir = target.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                emitDownload(id, "error", 0, grandTotal, "ဖိုလ်ဒါ ဖန်တီး၍မရပါ");
                return;
            }
            long want = f.optLong("size", 0);
            long existing = target.isFile() ? target.length() : 0;
            if ("voice.json".equals(f.optString("name"))) {
                if (existing > 0) { doneBefore += want; continue; }
                existing = 0;
            }
            if (want > 0 && existing == want) { doneBefore += want; continue; }
            if (existing > want) existing = 0;
            HttpURLConnection c = null;
            try {
                c = openFollowing(f.optString("url"), existing);
                int code = c.getResponseCode();
                if (code == 416) {
                    // server refused the range — restart from zero
                    if (c != null) c.disconnect();
                    try { if (target.isFile()) target.delete(); } catch (Throwable ignored) {}
                    existing = 0;
                    c = openFollowing(f.optString("url"), 0);
                    code = c.getResponseCode();
                }
                boolean append = code == 206 && existing > 0;
                if (code != 200 && code != 206) {
                    emitDownload(id, "error", doneBefore, grandTotal, "HTTP " + code);
                    return;
                }
                long fileTotal = want > 0 ? want : c.getContentLength();
                long got = append ? existing : 0;
                try (InputStream in = c.getInputStream();
                     java.io.FileOutputStream out = new java.io.FileOutputStream(target, append)) {
                    byte[] buf = new byte[65536];
                    int n;
                    long lastEmit = 0;
                    while ((n = in.read(buf)) > 0) {
                        if (dlCancel) {
                            emitDownload(id, "cancelled", doneBefore + got, grandTotal, "");
                            return;
                        }
                        out.write(buf, 0, n);
                        got += n;
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastEmit > 120) {
                            lastEmit = now;
                            emitDownload(id, "progress", doneBefore + got, grandTotal, f.optString("name"));
                        }
                    }
                    out.flush();
                }
                if (fileTotal > 0 && got != fileTotal) {
                    emitDownload(id, "error", doneBefore + got, grandTotal, "ဖိုင် မပြည့်စုံပါ");
                    return;
                }
                doneBefore += want > 0 ? want : got;
                emitDownload(id, "progress", doneBefore, grandTotal, f.optString("name"));
            } catch (IOException ex) {
                emitDownload(id, "error", doneBefore, grandTotal, String.valueOf(ex.getMessage()));
                return;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        emitDownload(id, "done", grandTotal, grandTotal, "");
    }

    private void deleteModelFiles(String id) {
        JSONObject e = findEntry(id);
        if (e == null) return;
        JSONArray files = e.optJSONArray("files");
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            if (f == null) continue;
            try { targetFile(e, f).delete(); } catch (Throwable ignored) {}
        }
        if ("tts".equals(e.optString("kind"))) {
            File dir = new File(modelsDir("tts"), e.optString("name"));
            try { dir.delete(); } catch (Throwable ignored) {}
        }
        emitDownload(id, "deleted", 0, 0, "");
    }

    // ------------------------------------------------------------------ permission

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pendingMic == 2) beginCloneRecording();
                else beginRecording();
            } else {
                if (pendingMic == 2) emitClone("error", "မိုက်ခရိုဖုန်း ခွင့်ပြုချက် မရပါ", null);
                else emitAsr("error", "မိုက်ခရိုဖုန်း ခွင့်ပြုချက် မရပါ");
            }
            pendingMic = 0;
        }
    }

    private int pendingMic = 0;

    // ------------------------------------------------------------------ JS bridge

    public class Bridge {

        @JavascriptInterface
        public String ping() {
            return "pong";
        }

        @JavascriptInterface
        public String deviceInfo() {
            JSONObject o = new JSONObject();
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                if (am != null) am.getMemoryInfo(mi);
                o.put("totalMemMB", mi.totalMem / (1024 * 1024));
                o.put("availMemMB", mi.availMem / (1024 * 1024));
                o.put("cores", Runtime.getRuntime().availableProcessors());
                o.put("android", Build.VERSION.RELEASE);
                o.put("sdk", Build.VERSION.SDK_INT);
                String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
                o.put("abi", abi);
                StatFs st = new StatFs(getFilesDir().getAbsolutePath());
                o.put("freeMB", st.getAvailableBytes() / (1024 * 1024));
                o.put("filesDir", getFilesDir().getAbsolutePath());
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface
        public String getConfig() {
            return config().toString();
        }

        @JavascriptInterface
        public void saveConfig(String json) {
            MainActivity.this.saveConfig(json);
        }

        @JavascriptInterface
        public String listModels() {
            JSONArray cat = catalog();
            JSONArray out = new JSONArray();
            for (int i = 0; i < cat.length(); i++) {
                JSONObject e = cat.optJSONObject(i);
                if (e != null) out.put(describe(e));
            }
            JSONObject o = new JSONObject();
            try {
                o.put("models", out);
                JSONObject cfg = config();
                o.put("asrModel", cfg.optString("asrModel"));
                o.put("ttsVoice", cfg.optString("ttsVoice"));
                o.put("asrLoaded", asrHandle != 0 ? asrLoaded : "");
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface
        public void downloadModel(String id) {
            dlExec.execute(() -> runDownload(id));
        }

        @JavascriptInterface
        public void cancelDownload(String id) {
            dlCancel = true;
        }

        @JavascriptInterface
        public void deleteModel(String id) {
            deleteModelFiles(id);
        }

        @JavascriptInterface
        public void startListening() {
            // hold-to-record: reset flags synchronously so a quick release right after press still stops us
            asrCancel = false;
            asrStop = false;
            ui.post(() -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingMic = 1;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                } else {
                    beginRecording();
                }
            });
        }

        @JavascriptInterface
        public void stopListening() {
            asrStop = true;
        }

        @JavascriptInterface
        public void cancelListening() {
            asrCancel = true;
            asrStop = true;
        }

        // ---- My Voice ----

        @JavascriptInterface
        public void cloneStart() {
            ui.post(() -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingMic = 2;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                } else {
                    beginCloneRecording();
                }
            });
        }

        @JavascriptInterface
        public void cloneStop() {
            cloneStop = true;
        }

        @JavascriptInterface
        public void cloneCancel() {
            cloneCancel = true;
            cloneStop = true;
        }

        @JavascriptInterface
        public void cloneBuild(String name, String baseVoice) {
            cloneExec.execute(() -> buildClone(name, baseVoice));
        }

        @JavascriptInterface
        public String listClones() {
            return prefs.getString(CLONES_KEY, "[]");
        }

        @JavascriptInterface
        public void saveClone(String profileJson) {
            try {
                JSONObject p = new JSONObject(profileJson);
                String id = p.optString("id", "");
                JSONArray arr = new JSONArray(prefs.getString(CLONES_KEY, "[]"));
                JSONArray out = new JSONArray();
                boolean replaced = false;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && id.equals(o.optString("id"))) {
                        out.put(p);
                        replaced = true;
                    } else if (o != null) {
                        out.put(o);
                    }
                }
                if (!replaced) out.put(p);
                prefs.edit().putString(CLONES_KEY, out.toString()).apply();
            } catch (Exception e) {
                Log.w(TAG, "saveClone: " + e);
            }
        }

        @JavascriptInterface
        public void deleteClone(String id) {
            try {
                JSONArray arr = new JSONArray(prefs.getString(CLONES_KEY, "[]"));
                JSONArray out = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && !id.equals(o.optString("id"))) out.put(o);
                }
                prefs.edit().putString(CLONES_KEY, out.toString()).apply();
                JSONObject cfg = config();
                if (id.equals(cfg.optString("activeClone", ""))) {
                    saveConfig("{\"activeClone\":\"\"}");
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void setActiveClone(String id) {
            try {
                JSONObject o = new JSONObject();
                o.put("activeClone", id == null ? "" : id);
                saveConfig(o.toString());
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public String getActiveClone() {
            try {
                String id = config().optString("activeClone", "");
                if (id.isEmpty()) return "";
                JSONArray arr = new JSONArray(prefs.getString(CLONES_KEY, "[]"));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && id.equals(o.optString("id"))) return o.toString();
                }
            } catch (Exception ignored) {}
            return "";
        }

        @JavascriptInterface
        public String listVipVoices() {
            try {
                JSONObject root = new JSONObject(readAssetText("vip/profiles.json"));
                JSONObject profiles = root.optJSONObject("profiles");
                JSONArray out = new JSONArray();
                if (profiles != null) {
                    Iterator<String> it = profiles.keys();
                    while (it.hasNext()) {
                        String id = it.next();
                        JSONObject p = profiles.optJSONObject(id);
                        if (p == null) continue;
                        JSONObject o = new JSONObject();
                        o.put("id", id);
                        o.put("baseVoice", p.optString("baseVoice", "shoon"));
                        o.put("refSeconds", p.optDouble("referenceSeconds", 0));
                        out.put(o);
                    }
                }
                return out.toString();
            } catch (Throwable t) {
                Log.w(TAG, "listVipVoices: " + t);
                return "[]";
            }
        }

        @JavascriptInterface
        public void speakClone(String text, String voice, String profileJson) {
            final long stamp = ++userStamp;
            JSONObject p = null;
            try { if (profileJson != null && !profileJson.isEmpty()) p = new JSONObject(profileJson); }
            catch (Exception ignored) {}
            final JSONObject prof = p;
            final String t = text == null ? "" : text;
            ttsCancel = true;
            stopTtsAudio();
            ttsExec.execute(() -> { if (userStamp != stamp) return; ttsSpeak(t, voice, prof); });
        }

        @JavascriptInterface
        public void speak(String text) {
            final long stamp = ++userStamp;
            final String t = text == null ? "" : text;
            ttsCancel = true;
            stopTtsAudio();
            JSONObject prof = null;
            try {
                String pc = getActiveClone();
                if (!pc.isEmpty()) prof = new JSONObject(pc);
            } catch (Exception ignored) {}
            final JSONObject p = prof;
            ttsExec.execute(() -> { if (userStamp != stamp) return; ttsSpeak(t, null, p); });
        }

        @JavascriptInterface
        public void speakWithVoice(String text, String voice) {
            final long stamp = ++userStamp;
            final String t = text == null ? "" : text;
            final String v = voice == null ? "" : voice;
            ttsCancel = true;
            stopTtsAudio();
            ttsExec.execute(() -> { if (userStamp != stamp) return; ttsSpeak(t, v, null); });
        }

        @JavascriptInterface
        public void previewSpeak(String key, String text, String voice, String profileJson) {
            final long stamp = ++userStamp;
            JSONObject p = null;
            try { if (profileJson != null && !profileJson.isEmpty()) p = new JSONObject(profileJson); } catch (Exception ignored) {}
            final JSONObject prof = p;
            final String k = key == null ? "" : key;
            final String t = text == null ? "" : text;
            final String v = voice == null ? "" : voice;
            ttsCancel = true;
            stopTtsAudio();
            ttsExec.execute(() -> {
                if (userStamp != stamp) return;
                ttsBusy = true;
                try {
                    ttsCancel = false;
                    long t0 = SystemClock.elapsedRealtime();
                    if (playPreviewCache(k)) {
                        Log.i(TAG, "preview cache hit " + k + " ms=" + (SystemClock.elapsedRealtime() - t0));
                        return;
                    }
                    synthToCache(t, v, prof, k, false);
                    Log.i(TAG, "preview " + k + " ms=" + (SystemClock.elapsedRealtime() - t0));
                } catch (Throwable ex) {
                    Log.e(TAG, "previewSpeak failed", ex);
                    emitTts("error", String.valueOf(ex.getMessage()));
                    emitTts("idle", "");
                } finally {
                    ttsBusy = false;
                }
            });
        }

        @JavascriptInterface
        public void warmPreview(String key, String text, String voice, String profileJson) {
            JSONObject p = null;
            try { if (profileJson != null && !profileJson.isEmpty()) p = new JSONObject(profileJson); } catch (Exception ignored) {}
            final JSONObject prof = p;
            final String k = key == null ? "" : key;
            final String t = text == null ? "" : text;
            final String v = voice == null ? "" : voice;
            final long stamp = userStamp;
            ttsExec.execute(() -> {
                if (ttsBusy || userStamp != stamp) return;
                File pcm = previewPcm(k);
                if (pcm.isFile() && pcm.length() > 2000 && previewSr(k).isFile()) return;
                ttsBusy = true;
                try {
                    ttsCancel = false;
                    synthToCache(t, v, prof, k, true);
                } catch (Throwable e) {
                    Log.w(TAG, "warmPreview failed: " + e);
                } finally {
                    ttsBusy = false;
                }
            });
        }

        @JavascriptInterface
        public void warmupTts(String voice) {
            final String v = voice == null ? "" : voice;
            final long stamp = userStamp;
            ttsExec.execute(() -> {
                if (ttsBusy || userStamp != stamp) return;
                ttsBusy = true;
                try {
                    ttsCancel = false;
                    long t0 = SystemClock.elapsedRealtime();
                    JSONObject cfg = config();
                    int th = cfg.optInt("threads", defaultThreads());
                    String sel = v.isEmpty() ? cfg.optString("ttsVoice", "shoon") : v;
                    String base = sel;
                    boolean vipFresh = false;
                    if (sel.startsWith("vip-")) {
                        vipFresh = !vip.isLoaded();
                        loadVipIfNeeded(th);
                        if (!vip.has(sel)) return;
                        base = vip.baseVoiceOf(sel);
                    }
                    if (userStamp != stamp) return;
                    File dir = new File(new File(modelsDir("tts"), base), "");
                    if (!new File(dir, "encoder.onnx").isFile() || !new File(dir, "decoder.onnx").isFile()
                            || !new File(dir, "voice.json").isFile()) return;
                    boolean fresh = false;
                    if (!tts.isLoadedFor(base)) {
                        tts.load(dir, th, null);
                        fresh = true;
                        Log.i(TAG, "warmup " + sel + " ms=" + (SystemClock.elapsedRealtime() - t0));
                    }
                    if ((fresh || vipFresh) && userStamp == stamp) {
                        // one short silent synthesis so ONNX Runtime's first-run init is paid now,
                        // not when the user taps play / preview
                        long tw = SystemClock.elapsedRealtime();
                        synthToCache("မင်္ဂလာပါ။", sel, null, null, true);
                        Log.i(TAG, "warm synth " + sel + " ms=" + (SystemClock.elapsedRealtime() - tw));
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "warmup failed: " + e);
                } finally {
                    ttsBusy = false;
                }
            });
        }

        @JavascriptInterface
        public void exportSpeech(String text, String voice, String profileJson, String label) {
            final long stamp = ++userStamp;
            JSONObject p = null;
            try { if (profileJson != null && !profileJson.isEmpty()) p = new JSONObject(profileJson); } catch (Exception ignored) {}
            final JSONObject prof = p;
            final String t = text == null ? "" : text;
            final String v = voice == null ? "" : voice;
            final String lab = label == null ? "" : label;
            ttsCancel = true;
            stopTtsAudio();
            ttsExec.execute(() -> {
                if (userStamp != stamp) return;
                ttsBusy = true;
                try {
                    ttsCancel = false;
                    exportInternal(t, v, prof, lab);
                } catch (Throwable e) {
                    Log.e(TAG, "exportSpeech failed", e);
                    emitTts("error", String.valueOf(e.getMessage()));
                } finally {
                    ttsBusy = false;
                }
            });
        }

        @JavascriptInterface
        public void stopSpeak() {
            userStamp++;
            ttsCancel = true;
            stopTtsAudio();
        }

        @JavascriptInterface
        public void unloadTts() {
            userStamp++;
            ttsCancel = true;
            stopTtsAudio();
            ttsExec.execute(() -> {
                tts.unload();
                emitTts("unloaded", "");
            });
        }

        @JavascriptInterface
        public void g2pResult(String reqId, String json) {
            synchronized (g2pLock) {
                g2pReqId = reqId;
                g2pJson = json;
                g2pLock.notifyAll();
            }
        }

        @JavascriptInterface
        public void ttsEvent(String state, String msg) {
            if ("boot".equals(state)) g2pReady = true;
            try {
                JSONObject o = new JSONObject();
                o.put("type", "tts");
                o.put("state", state);
                o.put("msg", msg == null ? "" : msg);
                event(o);
            } catch (Exception ignored) {}
        }

        // Test helper: load a raw PCM16 / 16 kHz / mono file as the "My Voice" sample.
        @JavascriptInterface
        public void clonePcm(String path) {
            cloneExec.execute(() -> {
                try {
                    File f = new File(path);
                    if (!f.isFile()) { emitClone("error", "no such file", null); return; }
                    byte[] raw = java.nio.file.Files.readAllBytes(f.toPath());
                    int n = raw.length / 2;
                    short[] pcm = new short[n];
                    for (int i = 0; i < n; i++) pcm[i] = (short) ((raw[2 * i] & 0xFF) | (raw[2 * i + 1] << 8));
                    lastSample = pcm;
                    lastSampleLen = n;
                    JSONObject extra = new JSONObject();
                    extra.put("seconds", n / SR);
                    emitClone("recorded", "", extra);
                } catch (Throwable t) {
                    Log.e(TAG, "clonePcm failed", t);
                    emitClone("error", "clonePcm: " + t.getMessage(), null);
                }
            });
        }

        // Test helper: transcribe a raw PCM16 / 16 kHz / mono file.
        @JavascriptInterface
        public void asrPcm(String path) {
            asrExec.execute(() -> {
                try {
                    File f = new File(path);
                    if (!f.isFile()) { emitAsr("error", "no such file"); return; }
                    byte[] raw = java.nio.file.Files.readAllBytes(f.toPath());
                    int n = raw.length / 2;
                    short[] pcm = new short[n];
                    for (int i = 0; i < n; i++) {
                        pcm[i] = (short) ((raw[2 * i] & 0xFF) | (raw[2 * i + 1] << 8));
                    }
                    JSONObject cfg = config();
                    String model = cfg.optString("asrModel", "ggml-small-q5_1.bin");
                    File mf = new File(modelsDir("asr"), model);
                    if (!mf.isFile()) { emitAsr("error", "asr model missing: " + model); return; }
                    if (asrHandle == 0 || !model.equals(asrLoaded)) {
                        if (asrHandle != 0) { NativeEngine.asrFree(asrHandle); asrHandle = 0; }
                        asrHandle = NativeEngine.asrLoad(mf.getAbsolutePath());
                        if (asrHandle == 0) { emitAsr("error", "asr load failed"); return; }
                        asrLoaded = model;
                    }
                    long t0 = SystemClock.elapsedRealtime();
                    String text = NativeEngine.asrTranscribe(asrHandle, pcm, n, cfg.optString("asrLang", "my"),
                            cfg.optInt("threads", defaultThreads()));
                    Log.i(TAG, "asrPcm " + n + " samples in " + (SystemClock.elapsedRealtime() - t0) + " ms");
                    try {
                        JSONObject o = new JSONObject();
                        o.put("type", "asr");
                        o.put("state", "done");
                        o.put("text", text == null ? "" : text.trim());
                        event(o);
                    } catch (Exception ignored) {}
                } catch (Throwable t) {
                    Log.e(TAG, "asrPcm failed", t);
                    emitAsr("error", "asrPcm: " + t.getMessage());
                }
            });
        }

        // Test helper: synthesise text natively and write 16 kHz PCM16 mono to a raw file.
        @JavascriptInterface
        public void ttsRenderToFile(String text, String path) {
            ttsCancel = true;
            ttsExec.execute(() -> {
                ttsCancel = false;
                try {
                    JSONObject cfg = config();
                    String voice = cfg.optString("ttsVoice", "shoon");
                    boolean isVip = voice.startsWith("vip-");
                    String baseVoice = voice;
                    float[] vipEmb = null;
                    if (isVip) {
                        loadVipIfNeeded(cfg.optInt("threads", defaultThreads()));
                        if (!vip.has(voice)) { emitTts("error", "unknown vip voice " + voice); return; }
                        baseVoice = vip.baseVoiceOf(voice);
                        vipEmb = vip.embedding(voice);
                    }
                    File dir = new File(new File(modelsDir("tts"), baseVoice), "");
                    if (!tts.isLoadedFor(baseVoice)) tts.load(dir, cfg.optInt("threads", defaultThreads()), null);
                    String json = requestPlan(text, baseVoice);
                    if (json == null) { emitTts("error", "plan timeout"); return; }
                    JSONObject plan = new JSONObject(json);
                    if (!plan.optBoolean("ok", false)) { emitTts("error", plan.optString("error", "plan failed")); return; }
                    JSONArray chunks = plan.getJSONArray("chunks");
                    int sr = plan.optInt("sampleRate", 24000);
                    ByteArrayOutputStream all = new ByteArrayOutputStream();
                    long t0 = SystemClock.elapsedRealtime();
                    int totalSamples = 0;
                    for (int ci = 0; ci < chunks.length(); ci++) {
                        JSONObject ch = chunks.getJSONObject(ci);
                        JSONArray ta = ch.getJSONArray("tokens");
                        JSONArray sa = ch.getJSONArray("style");
                        int[] tokens = new int[ta.length()];
                        for (int i = 0; i < tokens.length; i++) tokens[i] = ta.getInt(i);
                        float[] style = new float[sa.length()];
                        for (int i = 0; i < style.length; i++) style[i] = (float) sa.getDouble(i);
                        float[] smp = tts.runChunk(tokens, style);
                        if (isVip) smp = vip.convert(smp, sr, vipEmb);
                        int outSr = isVip ? VIP_SR : sr;
                        totalSamples += smp.length;
                        int n16 = (int) ((long) smp.length * 16000 / outSr);
                        for (int i = 0; i < n16; i++) {
                            double x = i * (double) outSr / 16000.0;
                            int i0 = (int) x;
                            double fr = x - i0;
                            float a = smp[Math.min(i0, smp.length - 1)];
                            float b = smp[Math.min(i0 + 1, smp.length - 1)];
                            float v = (float) (a + (b - a) * fr);
                            if (v > 1f) v = 1f;
                            if (v < -1f) v = -1f;
                            int p = Math.round(v * 32767f);
                            all.write(p & 0xFF);
                            all.write((p >> 8) & 0xFF);
                        }
                        if (ci < chunks.length() - 1) {
                            for (int i = 0; i < 3200; i++) { all.write(0); all.write(0); }
                        }
                    }
                    java.nio.file.Files.write(new File(path).toPath(), all.toByteArray());
                    JSONObject o = new JSONObject();
                    o.put("type", "tts");
                    o.put("state", "rendered");
                    o.put("msg", "samples=" + totalSamples + " ms=" + (SystemClock.elapsedRealtime() - t0) + " path=" + path);
                    event(o);
                } catch (Throwable t) {
                    Log.e(TAG, "ttsRenderToFile failed", t);
                    emitTts("error", String.valueOf(t.getMessage()));
                }
            });
        }
    }
}
