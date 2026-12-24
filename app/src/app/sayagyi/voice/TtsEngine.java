package app.sayagyi.voice;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/**
 * SayaGyi — native Nara Mini v1 (Kokoro) speech engine.
 *
 * Runs the encoder / decoder ONNX graphs with onnxruntime-android (multi-threaded, arm64).
 * Text front-end (Burmese G2P + chunk planning) stays in JS (SagaPyaw) and hands over
 * phoneme token ids; everything compute-heavy happens here.
 */
public class TtsEngine {

    private static final String TAG = "SayaTTS";

    public interface Progress {
        void onProgress(int percent, String phase);
    }

    static {
        System.loadLibrary("c++_shared");
        System.loadLibrary("onnxruntime");
    }

    private OrtEnvironment env;
    private OrtSession encoder;
    private OrtSession decoder;
    private String voice = "";
    private int sampleRate = 24000;

    private final Map<String, Integer> vocab = new HashMap<>();
    private double[] centers;
    private float[][] styles;

    public synchronized boolean isLoadedFor(String v) {
        return encoder != null && decoder != null && v != null && v.equals(voice);
    }

    public synchronized String loadedVoice() {
        return encoder != null ? voice : "";
    }

    public synchronized int sampleRate() {
        return sampleRate;
    }

    /** Loads encoder.onnx + decoder.onnx + voice.json from {@code dir}. */
    public synchronized void load(File dir, int threads, Progress cb) throws Exception {
        File encFile = new File(dir, "encoder.onnx");
        File decFile = new File(dir, "decoder.onnx");
        File metaFile = new File(dir, "voice.json");
        if (!encFile.isFile() || !decFile.isFile() || !metaFile.isFile()) {
            throw new IllegalStateException("အသံမော်ဒယ်ဖိုင်များ မပြည့်စုံပါ — မော်ဒယ်များ ထပ်ထည့်ပါ");
        }
        unloadLocked();

        String raw = readText(metaFile);
        JSONObject m = new JSONObject(raw);
        sampleRate = m.optInt("sample_rate", 24000);
        JSONArray c = m.getJSONArray("centers");
        centers = new double[c.length()];
        for (int i = 0; i < c.length(); i++) centers[i] = c.getDouble(i);
        JSONArray st = m.getJSONArray("styles");
        styles = new float[st.length()][];
        for (int i = 0; i < st.length(); i++) {
            JSONArray row = st.getJSONArray(i);
            float[] f = new float[row.length()];
            for (int j = 0; j < row.length(); j++) f[j] = (float) row.getDouble(j);
            styles[i] = f;
        }
        JSONObject vc = m.getJSONObject("vocab");
        vocab.clear();
        java.util.Iterator<String> it = vc.keys();
        while (it.hasNext()) {
            String k = it.next();
            vocab.put(k, vc.getInt(k));
        }

        int th = Math.max(2, Math.min(4, threads));
        if (cb != null) cb.onProgress(5, "encoder");
        env = OrtEnvironment.getEnvironment();

        OrtSession.SessionOptions encOpt = new OrtSession.SessionOptions();
        encOpt.setIntraOpNumThreads(th);
        encOpt.setInterOpNumThreads(1);
        encOpt.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        encoder = env.createSession(encFile.getAbsolutePath(), encOpt);

        if (cb != null) cb.onProgress(55, "decoder");
        OrtSession.SessionOptions decOpt = new OrtSession.SessionOptions();
        decOpt.setIntraOpNumThreads(th);
        decOpt.setInterOpNumThreads(1);
        decOpt.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        decoder = env.createSession(decFile.getAbsolutePath(), decOpt);

        voice = dir.getName();
        Log.i(TAG, "loaded voice " + voice + " sr=" + sampleRate + " styles=" + styles.length + " threads=" + th);
        if (cb != null) cb.onProgress(100, "ready");
    }

    public synchronized void unload() {
        unloadLocked();
    }

    private void unloadLocked() {
        try { if (encoder != null) encoder.close(); } catch (Throwable ignored) {}
        try { if (decoder != null) decoder.close(); } catch (Throwable ignored) {}
        encoder = null;
        decoder = null;
        voice = "";
    }

    private static String readText(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(b, 0, off, StandardCharsets.UTF_8);
        }
    }

    private float[] pickStyle(int count) {
        int best = 0;
        double bestDelta = Double.MAX_VALUE;
        for (int i = 0; i < centers.length; i++) {
            double d = Math.abs(centers[i] - count);
            if (d < bestDelta) { bestDelta = d; best = i; }
        }
        return styles[best];
    }

    /**
     * Runs one chunk: encoder -> duration expansion -> decoder.
     * @param tokens phoneme ids (without the leading/trailing 0 padding)
     * @param style  voice style vector, or null to pick by token count
     * @return 24 kHz mono float samples
     */
    public synchronized float[] runChunk(int[] tokens, float[] style) throws Exception {
        if (encoder == null || decoder == null) throw new IllegalStateException("TTS engine not loaded");
        int n = tokens.length;
        if (n <= 0) throw new IllegalArgumentException("empty tokens");
        if (n > 508) throw new IllegalArgumentException("too many phonemes");

        float[] st = style != null ? style : pickStyle(n);

        long[] ids = new long[n + 2];
        for (int i = 0; i < n; i++) ids[i + 1] = tokens[i] & 0xFFFFFFFFL;
        long[] tokShape = new long[]{1, ids.length};
        long[] styShape = new long[]{1, st.length};

        OnnxTensor tTok = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), tokShape);
        OnnxTensor tSty = OnnxTensor.createTensor(env, FloatBuffer.wrap(st), styShape);

        float[] prosody;
        float[] textOut;
        long[] durations;
        int frames;
        int cProsody;
        int cText;

        Map<String, OnnxTensor> encIn = new HashMap<>();
        encIn.put("tokens", tTok);
        encIn.put("style", tSty);
        try (OrtSession.Result res = encoder.run(encIn)) {
            OnnxTensor durT = (OnnxTensor) res.get("durations").orElseThrow(() -> new IllegalStateException("no durations output"));
            OnnxTensor proT = (OnnxTensor) res.get("prosody").orElseThrow(() -> new IllegalStateException("no prosody output"));
            OnnxTensor txtT = (OnnxTensor) res.get("text").orElseThrow(() -> new IllegalStateException("no text output"));
            long[] durShape = ((TensorInfo) durT.getInfo()).getShape();
            frames = (int) durShape[durShape.length - 1];
            durations = new long[frames];
            LongBuffer db = durT.getLongBuffer();
            for (int i = 0; i < frames; i++) durations[i] = db.get(db.position() + i);

            long[] proShape = ((TensorInfo) proT.getInfo()).getShape();
            cProsody = (int) proShape[1];
            FloatBuffer pb = proT.getFloatBuffer();
            prosody = new float[cProsody * frames];
            for (int i = 0; i < prosody.length; i++) prosody[i] = pb.get(pb.position() + i);

            long[] txtShape = ((TensorInfo) txtT.getInfo()).getShape();
            cText = (int) txtShape[1];
            FloatBuffer tb = txtT.getFloatBuffer();
            textOut = new float[cText * frames];
            for (int i = 0; i < textOut.length; i++) textOut[i] = tb.get(tb.position() + i);
        } finally {
            tTok.close();
            tSty.close();
        }

        long totalL = 0;
        long minDur = Long.MAX_VALUE;
        for (int i = 0; i < frames; i++) {
            long d = durations[i];
            if (d < minDur) minDur = d;
            totalL += d;
        }
        if (minDur < 1 || totalL < 1 || totalL > 20000) throw new IllegalStateException("invalid predicted duration");
        int total = (int) totalL;

        float[] expProsody = new float[cProsody * total];
        float[] expText = new float[cText * total];
        for (int c = 0; c < cProsody; c++) {
            int at = c * total;
            int row = c * frames;
            for (int t = 0; t < frames; t++) {
                int d = (int) durations[t];
                float v = prosody[row + t];
                for (int k = 0; k < d; k++) expProsody[at++] = v;
            }
        }
        for (int c = 0; c < cText; c++) {
            int at = c * total;
            int row = c * frames;
            for (int t = 0; t < frames; t++) {
                int d = (int) durations[t];
                float v = textOut[row + t];
                for (int k = 0; k < d; k++) expText[at++] = v;
            }
        }

        long[] pShape = new long[]{1, cProsody, total};
        long[] xShape = new long[]{1, cText, total};
        OnnxTensor tPro = OnnxTensor.createTensor(env, FloatBuffer.wrap(expProsody), pShape);
        OnnxTensor tTxt = OnnxTensor.createTensor(env, FloatBuffer.wrap(expText), xShape);
        OnnxTensor tSty2 = OnnxTensor.createTensor(env, FloatBuffer.wrap(st), styShape);

        Map<String, OnnxTensor> decIn = new HashMap<>();
        decIn.put("prosody", tPro);
        decIn.put("text", tTxt);
        decIn.put("style", tSty2);
        try (OrtSession.Result res = decoder.run(decIn)) {
            OnnxValueHolder h = firstOutput(res);
            FloatBuffer ab = h.tensor.getFloatBuffer();
            long[] ashape = ((TensorInfo) h.tensor.getInfo()).getShape();
            int len = 1;
            for (long s : ashape) len *= (int) s;
            float[] audio = new float[len];
            for (int i = 0; i < len; i++) audio[i] = ab.get(ab.position() + i);
            if (audio.length < 2400) throw new IllegalStateException("invalid audio produced");
            for (int i = 0; i < audio.length; i++) {
                if (!Float.isFinite(audio[i])) throw new IllegalStateException("invalid audio produced");
            }
            return audio;
        } finally {
            tPro.close();
            tTxt.close();
            tSty2.close();
        }
    }

    private static final class OnnxValueHolder {
        final OnnxTensor tensor;
        OnnxValueHolder(OnnxTensor t) { tensor = t; }
    }

    private static OnnxValueHolder firstOutput(OrtSession.Result res) {
        java.util.Iterator<Map.Entry<String, ai.onnxruntime.OnnxValue>> it = res.iterator();
        if (!it.hasNext()) throw new IllegalStateException("decoder produced no output");
        ai.onnxruntime.OnnxValue v = it.next().getValue();
        if (!(v instanceof OnnxTensor)) throw new IllegalStateException("decoder output is not a tensor");
        return new OnnxValueHolder((OnnxTensor) v);
    }
}
