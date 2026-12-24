package app.sayagyi.voice;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * SayaGyi — VIP voice engine (v1.3).
 *
 * Nara Mini v1 speech (24 kHz) → 22.05 kHz → magnitude STFT → OpenVoice V2 tone-colour
 * converter (ONNX, INT8) conditioned on a 256-float speaker embedding from ref_encoder.onnx.
 * Port of MHT Movie Recap Studio's cpu-vip/dsp.mjs + lite/worker.mjs pipeline.
 *
 * Assets (app/assets/vip/): converter.onnx (~31 MB), ref_encoder.onnx (~0.8 MB), profiles.json.
 */
public class VipEngine {

    private static final String TAG = "SayaVIP";
    public static final int SR = 22050;

    private static final int N_FFT = 1024;
    private static final int HOP = 256;
    private static final int PAD = 384;
    private static final int BINS = 513;
    private static final int NOISE_CH = 192;
    private static final int EMB = 256;

    static {
        System.loadLibrary("c++_shared");
        System.loadLibrary("onnxruntime");
    }

    private OrtEnvironment env;
    private OrtSession refEncoder;
    private OrtSession converter;
    private final Map<String, float[]> embeddings = new HashMap<>();
    private final Map<String, String> baseVoices = new HashMap<>();
    private String loadedDir = "";

    public synchronized boolean isLoaded() {
        return converter != null && refEncoder != null;
    }

    public synchronized String loadedDir() {
        return loadedDir;
    }

    public synchronized int profileCount() {
        return embeddings.size();
    }

    /** Loads converter.onnx, ref_encoder.onnx and profiles.json from {@code dir}. */
    public synchronized void load(File dir, int threads) throws Exception {
        File convFile = new File(dir, "converter.onnx");
        File refFile = new File(dir, "ref_encoder.onnx");
        File profFile = new File(dir, "profiles.json");
        if (!convFile.isFile() || !refFile.isFile() || !profFile.isFile()) {
            throw new IllegalStateException("VIP engine ဖိုင်များ မပြည့်စုံပါ");
        }
        if (isLoaded() && dir.getAbsolutePath().equals(loadedDir)) return;
        unloadLocked();

        int th = Math.max(2, Math.min(4, threads));
        env = OrtEnvironment.getEnvironment();

        OrtSession.SessionOptions opt = new OrtSession.SessionOptions();
        opt.setIntraOpNumThreads(th);
        opt.setInterOpNumThreads(1);
        opt.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        refEncoder = env.createSession(refFile.getAbsolutePath(), opt);

        OrtSession.SessionOptions opt2 = new OrtSession.SessionOptions();
        opt2.setIntraOpNumThreads(th);
        opt2.setInterOpNumThreads(1);
        opt2.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        converter = env.createSession(convFile.getAbsolutePath(), opt2);

        String raw = readText(profFile);
        JSONObject root = new JSONObject(raw);
        JSONObject profiles = root.getJSONObject("profiles");
        embeddings.clear();
        baseVoices.clear();
        Iterator<String> it = profiles.keys();
        while (it.hasNext()) {
            String id = it.next();
            JSONObject p = profiles.getJSONObject(id);
            JSONArray em = p.getJSONArray("embedding");
            if (em.length() != EMB) continue;
            float[] f = new float[EMB];
            for (int i = 0; i < EMB; i++) f[i] = (float) em.getDouble(i);
            embeddings.put(id, f);
            baseVoices.put(id, p.optString("baseVoice", "shoon"));
        }
        loadedDir = dir.getAbsolutePath();
        Log.i(TAG, "VIP engine loaded: profiles=" + embeddings.size() + " threads=" + th
                + " refIn=" + refEncoder.getInputNames() + " convIn=" + converter.getInputNames()
                + " convOut=" + converter.getOutputNames());
    }

    public synchronized void unload() {
        unloadLocked();
    }

    private void unloadLocked() {
        try { if (refEncoder != null) refEncoder.close(); } catch (Throwable ignored) {}
        try { if (converter != null) converter.close(); } catch (Throwable ignored) {}
        refEncoder = null;
        converter = null;
        loadedDir = "";
    }

    public synchronized boolean has(String id) {
        return embeddings.containsKey(id);
    }

    public synchronized String baseVoiceOf(String id) {
        return baseVoices.get(id);
    }

    public synchronized float[] embedding(String id) {
        return embeddings.get(id);
    }

    /**
     * Converts Nara speech (mono float, {@code srcRate} Hz) into the target VIP timbre.
     * @return mono float samples at {@link #SR} (22050 Hz), clamped to [-1, 1]
     */
    public synchronized float[] convert(float[] samples, int srcRate, float[] target) throws Exception {
        if (!isLoaded()) throw new IllegalStateException("VIP engine not loaded");
        if (target == null || target.length != EMB) throw new IllegalStateException("VIP embedding မမှန်ပါ");

        float[] audio = resample(samples, srcRate, SR);
        Spec spec = spectrogram(audio);

        float[] srcEmb;
        OnnxTensor tSpecRef = OnnxTensor.createTensor(env, FloatBuffer.wrap(spec.timeMajor),
                new long[]{1, spec.frames, BINS});
        try (OrtSession.Result res = refEncoder.run(Collections.singletonMap("spec", tSpecRef))) {
            OnnxTensor out = firstTensor(res);
            srcEmb = readFloats(out);
        } finally {
            tSpecRef.close();
        }
        if (srcEmb.length < EMB) throw new IllegalStateException("ref_encoder output size " + srcEmb.length);

        float[] noise = normalNoise(NOISE_CH * spec.frames, 297);

        OnnxTensor tSpec = OnnxTensor.createTensor(env, FloatBuffer.wrap(spec.data),
                new long[]{1, BINS, spec.frames});
        OnnxTensor tNoise = OnnxTensor.createTensor(env, FloatBuffer.wrap(noise),
                new long[]{1, NOISE_CH, spec.frames});
        OnnxTensor tSrc = OnnxTensor.createTensor(env, FloatBuffer.wrap(srcEmb),
                new long[]{1, EMB, 1});
        OnnxTensor tTgt = OnnxTensor.createTensor(env, FloatBuffer.wrap(target),
                new long[]{1, EMB, 1});
        Map<String, OnnxTensor> in = new HashMap<>();
        in.put("spec", tSpec);
        in.put("noise", tNoise);
        in.put("src_se", tSrc);
        in.put("tgt_se", tTgt);
        float[] out;
        try (OrtSession.Result res = converter.run(in)) {
            out = readFloats(firstTensor(res));
        } finally {
            tSpec.close();
            tNoise.close();
            tSrc.close();
            tTgt.close();
        }
        if (out.length == 0) throw new IllegalStateException("VIP အသံ ဗလာထွက်လာပါတယ်");
        float peak = 0f;
        for (int i = 0; i < out.length; i++) {
            float v = out[i];
            if (!Float.isFinite(v)) throw new IllegalStateException("VIP output not finite");
            float a = Math.abs(v);
            if (a > peak) peak = a;
        }
        if (peak < 1e-5f) throw new IllegalStateException("VIP အသံ ဗလာထွက်လာပါတယ် (peak " + peak + ")");
        for (int i = 0; i < out.length; i++) {
            float v = out[i];
            out[i] = v > 1f ? 1f : (v < -1f ? -1f : v);
        }
        return out;
    }

    // ------------------------------------------------------------------ ORT helpers

    private static OnnxTensor firstTensor(OrtSession.Result res) {
        Iterator<Map.Entry<String, OnnxValue>> it = res.iterator();
        if (!it.hasNext()) throw new IllegalStateException("no output tensor");
        OnnxValue v = it.next().getValue();
        if (!(v instanceof OnnxTensor)) throw new IllegalStateException("output is not a tensor");
        return (OnnxTensor) v;
    }

    private static float[] readFloats(OnnxTensor t) {
        FloatBuffer fb = t.getFloatBuffer();
        int n = fb.remaining();
        float[] out = new float[n];
        for (int i = 0; i < n; i++) out[i] = fb.get(fb.position() + i);
        return out;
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

    // ------------------------------------------------------------------ DSP (dsp.mjs port)

    /** Windowed-sinc resampler, same as cpu-vip/dsp.mjs resample(). */
    static float[] resample(float[] input, int from, int to) {
        if (from == to) return input.clone();
        int outLen = (int) Math.round(input.length * (double) to / from);
        float[] out = new float[outLen];
        double cutoff = Math.min(1.0, (double) to / from);
        int radius = 16;
        for (int i = 0; i < outLen; i++) {
            double pos = (double) i * from / to;
            int center = (int) Math.floor(pos);
            double sum = 0, weight = 0;
            for (int j = center - radius + 1; j <= center + radius; j++) {
                if (j < 0 || j >= input.length) continue;
                double d = pos - j;
                if (Math.abs(d) >= radius) continue;
                double x = Math.PI * d * cutoff;
                double sinc = Math.abs(x) < 1e-10 ? 1.0 : Math.sin(x) / x;
                double w = sinc * (0.5 + 0.5 * Math.cos(Math.PI * d / radius));
                sum += input[j] * w;
                weight += w;
            }
            out[i] = (float) (weight != 0 ? sum / weight : 0);
        }
        return out;
    }

    private static final class Spec {
        float[] data;       // [BINS][frames]
        float[] timeMajor;  // [frames][BINS]
        int frames;
    }

    /** Magnitude STFT: periodic Hann, n_fft=1024, hop=256, pad=384 with reflect. */
    static Spec spectrogram(float[] input) {
        if (input.length < 512) throw new IllegalStateException("အသံအပိုင်း တိုလွန်းပါတယ်");
        int n = N_FFT, hop = HOP, pad = PAD;
        int frames = 1 + (int) Math.floor((input.length + pad * 2 - n) / (double) hop);
        if (frames < 1) throw new IllegalStateException("အသံအပိုင်း တိုလွန်းပါတယ်");
        Spec s = new Spec();
        s.frames = frames;
        s.data = new float[BINS * frames];
        s.timeMajor = new float[frames * BINS];

        float[] window = new float[n];
        for (int i = 0; i < n; i++) window[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / n));
        double[] real = new double[n];
        double[] imag = new double[n];
        int len = input.length;
        for (int frame = 0; frame < frames; frame++) {
            for (int i = 0; i < n; i++) {
                int at = frame * hop + i - pad;
                if (at < 0) at = -at;
                if (at >= len) at = 2 * len - at - 2;
                if (at < 0) at = 0;
                if (at >= len) at = len - 1;
                real[i] = (float) (input[at] * window[i]);
                imag[i] = 0;
            }
            fft(real, imag);
            for (int f = 0; f <= 512; f++) {
                float v = (float) Math.sqrt(real[f] * real[f] + imag[f] * imag[f] + 1e-6);
                s.data[f * frames + frame] = v;
                s.timeMajor[frame * BINS + f] = v;
            }
        }
        return s;
    }

    private static void fft(double[] real, double[] imag) {
        int n = real.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double t = real[i]; real[i] = real[j]; real[j] = t;
                t = imag[i]; imag[i] = imag[j]; imag[j] = t;
            }
        }
        for (int length = 2; length <= n; length <<= 1) {
            double angle = -2 * Math.PI / length;
            double wr = Math.cos(angle), wi = Math.sin(angle);
            int half = length / 2;
            for (int start = 0; start < n; start += length) {
                double ar = 1, ai = 0;
                for (int j = 0; j < half; j++) {
                    int a = start + j, b = a + half;
                    double br = real[b] * ar - imag[b] * ai;
                    double bi = real[b] * ai + imag[b] * ar;
                    real[b] = real[a] - br;
                    imag[b] = imag[a] - bi;
                    real[a] += br;
                    imag[a] += bi;
                    double next = ar * wr - ai * wi;
                    ai = ar * wi + ai * wr;
                    ar = next;
                }
            }
        }
    }

    /** Deterministic xorshift32 + Box-Muller noise, same seed/PRNG as dsp.mjs normalNoise(). */
    static float[] normalNoise(int length, int seed) {
        int state = seed;
        float[] out = new float[length];
        for (int i = 0; i < length; i += 2) {
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            double u1 = ((state & 0xFFFFFFFFL) + 1) / 4294967297.0;
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            double u2 = ((state & 0xFFFFFFFFL) + 1) / 4294967297.0;
            double r = Math.sqrt(-2 * Math.log(u1));
            double angle = 2 * Math.PI * u2;
            out[i] = (float) (r * Math.cos(angle));
            if (i + 1 < length) out[i + 1] = (float) (r * Math.sin(angle));
        }
        return out;
    }
}
