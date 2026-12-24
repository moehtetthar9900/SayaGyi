package app.sayagyi.voice;

import org.json.JSONObject;

/**
 * SayaGyi — on-device "My Voice" engine.
 *
 * Two halves, both pure DSP (no network, no extra model files):
 *   1. analyse(): measures a recording's median pitch (F0) and spectral centroid.
 *   2. apply(): re-voices a synthesised Nara Mini clip towards that profile —
 *      pitch + formant shift by resampling followed by WSOLA time-stretch,
 *      plus a high-shelf tilt for brightness.
 *
 * The result is a sound-alike adaptation of a preset voice (register, timbre
 * tilt, pace), not a neural speaker-embedding clone.
 */
public final class VoiceClone {

    private VoiceClone() {}

    public static final class Stats {
        public float f0 = 0f;        // median pitch, Hz (0 = unvoiced/unknown)
        public float centroid = 0f;  // spectral centroid, Hz
        public float rms = 0f;
    }

    // ------------------------------------------------------------------ analysis

    public static Stats analyse(float[] x, int sr) {
        Stats s = new Stats();
        if (x == null || x.length < sr / 5) return s;

        int frame = (int) (0.04f * sr);
        int hop = frame / 4;
        int minLag = Math.max(2, sr / 450);
        int maxLag = Math.min(frame - 1, sr / 60);

        // overall RMS
        double acc = 0;
        for (float v : x) acc += (double) v * v;
        s.rms = (float) Math.sqrt(acc / x.length);

        float[] f0s = new float[Math.max(1, x.length / hop)];
        int nF0 = 0;
        double cAcc = 0;
        int cCount = 0;

        for (int start = 0; start + frame <= x.length; start += hop) {
            double e = 0;
            for (int i = 0; i < frame; i++) e += (double) x[start + i] * x[start + i];
            double rms = Math.sqrt(e / frame);
            if (rms < Math.max(0.006, s.rms * 0.35)) continue;

            // normalised autocorrelation over all candidate lags
            int span = maxLag - minLag + 1;
            double[] r = new double[span];
            double best = 0;
            for (int lag = minLag; lag <= maxLag; lag++) {
                double num = 0, d1 = 0, d2 = 0;
                for (int i = 0; i < frame - lag; i += 2) {
                    float a = x[start + i];
                    float b = x[start + i + lag];
                    num += a * b;
                    d1 += a * a;
                    d2 += b * b;
                }
                double v = num / Math.sqrt(Math.max(1e-9, d1 * d2));
                r[lag - minLag] = v;
                if (v > best) best = v;
            }
            // Pick the shortest lag that is a local peak close to the global best:
            // avoids the octave-down (sub-harmonic) mistake of a plain argmax.
            int bestLag = 0;
            double thresh = best * 0.88;
            for (int lag = minLag + 1; lag < maxLag; lag++) {
                int k = lag - minLag;
                if (r[k] >= thresh && r[k] >= r[k - 1] && r[k] >= r[k + 1]) { bestLag = lag; break; }
            }
            if (bestLag == 0 && best > 0.55) {
                for (int k = 0; k < span; k++) if (r[k] == best) { bestLag = minLag + k; break; }
            }
            if (best > 0.55 && bestLag > 0) {
                float f = (float) sr / bestLag;
                if (nF0 < f0s.length) f0s[nF0++] = f;
            }

            // spectral centroid every other frame (cheap enough)
            if ((start / hop) % 2 == 0) {
                float c = centroid(x, start, Math.min(frame * 2, x.length - start), sr);
                if (c > 0) { cAcc += c; cCount++; }
            }
        }

        if (nF0 > 0) {
            java.util.Arrays.sort(f0s, 0, nF0);
            s.f0 = f0s[nF0 / 2];
        }
        if (cCount > 0) s.centroid = (float) (cAcc / cCount);
        return s;
    }

    private static float centroid(float[] x, int start, int len, int sr) {
        int n = 1;
        while (n < len) n <<= 1;
        if (n > 4096) n = 4096;
        if (start + n > x.length) return 0;
        float[] re = new float[n];
        float[] im = new float[n];
        for (int i = 0; i < n; i++) {
            double w = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (n - 1));
            re[i] = (float) (x[start + i] * w);
        }
        fft(re, im);
        double num = 0, den = 0;
        int half = n / 2;
        for (int k = 1; k < half; k++) {
            double mag = Math.sqrt(re[k] * re[k] + im[k] * im[k]);
            double f = (double) k * sr / n;
            num += mag * f;
            den += mag;
        }
        if (den < 1e-6) return 0;
        return (float) (num / den);
    }

    /** In-place iterative radix-2 FFT. */
    private static void fft(float[] re, float[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            float wr = (float) Math.cos(ang), wi = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float cr = 1f, ci = 0f;
                for (int j = 0; j < len / 2; j++) {
                    float ur = re[i + j], ui = im[i + j];
                    float vr = re[i + j + len / 2] * cr - im[i + j + len / 2] * ci;
                    float vi = re[i + j + len / 2] * ci + im[i + j + len / 2] * cr;
                    re[i + j] = ur + vr;
                    im[i + j] = ui + vi;
                    re[i + j + len / 2] = ur - vr;
                    im[i + j + len / 2] = ui - vi;
                    float ncr = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = ncr;
                }
            }
        }
    }

    // ------------------------------------------------------------------ transform

    /**
     * Re-voices {@code x} (mono, {@code sr}) using the profile.
     * semitones: pitch shift (also scales formants); brightnessDb: high-shelf gain;
     * speed: >1 faster.
     */
    public static float[] apply(float[] x, int sr, float semitones, float brightnessDb, float speed) {
        if (x == null || x.length == 0) return x;
        float p = (float) Math.pow(2.0, clamp(semitones, -8f, 8f) / 12.0);
        float s = clamp(speed <= 0 ? 1f : speed, 0.7f, 1.4f);
        float[] y = x;
        if (Math.abs(p - 1f) > 0.005f) {
            float[] r = resample(y, p);
            // after resampling by p the clip is 1/p as long; stretch by p/s to land on 1/s
            r = wsola(r, p / s);
            y = r;
        } else if (Math.abs(s - 1f) > 0.005f) {
            y = wsola(y, 1f / s);
        }
        if (Math.abs(brightnessDb) > 0.2f) y = shelf(y, sr, brightnessDb);
        return normalize(y, 0.92f);
    }

    private static float[] resample(float[] x, float factor) {
        int n = Math.max(1, (int) Math.floor(x.length / factor));
        float[] y = new float[n];
        for (int i = 0; i < n; i++) {
            double pos = i * (double) factor;
            int i0 = (int) pos;
            double fr = pos - i0;
            float a = x[Math.min(i0, x.length - 1)];
            float b = x[Math.min(i0 + 1, x.length - 1)];
            y[i] = (float) (a + (b - a) * fr);
        }
        return y;
    }

    /** Waveform-similarity overlap-add time stretch. Output length ≈ x.length * k. */
    private static float[] wsola(float[] x, float k) {
        if (x.length < 2048 || Math.abs(k - 1f) < 0.01f) return x;
        final int W = 1024;
        final int Hs = W / 2;
        final int delta = 256;
        int outLen = Math.max(1, (int) Math.round(x.length * k));
        float[] y = new float[outLen + W];
        float[] win = new float[W];
        for (int i = 0; i < W; i++) win[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (W - 1)));

        int outPos = 0;
        int inPos = 0;
        int prevIn = -1;
        while (outPos + W < y.length) {
            int chosen = inPos;
            if (prevIn >= 0) {
                // search for the frame whose first Hs samples best match the natural
                // continuation of the previously copied frame
                int target = prevIn + Hs;
                if (target + Hs < x.length) {
                    double best = -1e18;
                    int lo = Math.max(0, inPos - delta);
                    int hi = Math.min(x.length - W - 1, inPos + delta);
                    for (int cand = lo; cand <= hi; cand += 4) {
                        double c = 0;
                        for (int i = 0; i < Hs; i += 2) c += (double) x[target + i] * x[cand + i];
                        if (c > best) { best = c; chosen = cand; }
                    }
                }
            }
            chosen = Math.max(0, Math.min(chosen, x.length - W - 1));
            for (int i = 0; i < W; i++) y[outPos + i] += x[chosen + i] * win[i];
            prevIn = chosen;
            outPos += Hs;
            inPos += Math.max(1, Math.round(Hs / k));
            if (inPos + W >= x.length) break;
        }
        float[] out = new float[Math.min(outLen, y.length)];
        System.arraycopy(y, 0, out, 0, out.length);
        return out;
    }

    private static float[] shelf(float[] x, int sr, float db) {
        float g = (float) (Math.pow(10.0, db / 20.0) - 1.0);
        float fc = 2500f;
        float a = (float) (1.0 - Math.exp(-2.0 * Math.PI * fc / sr));
        float lp = 0f;
        float[] y = new float[x.length];
        for (int i = 0; i < x.length; i++) {
            lp += a * (x[i] - lp);
            y[i] = x[i] + g * (x[i] - lp);
        }
        return y;
    }

    private static float[] normalize(float[] x, float peak) {
        float max = 0f;
        for (float v : x) max = Math.max(max, Math.abs(v));
        if (max < 1e-5f) return x;
        float g = peak / max;
        float[] y = new float[x.length];
        int fade = Math.min(240, x.length / 4);
        for (int i = 0; i < x.length; i++) {
            float v = x[i] * g;
            if (i < fade) v *= (float) i / fade;
            if (i >= x.length - fade) v *= (float) (x.length - 1 - i) / fade;
            y[i] = Math.max(-1f, Math.min(1f, v));
        }
        return y;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ------------------------------------------------------------------ profile math

    /** Pitch shift in semitones that moves a preset voice's F0 to the user's F0. */
    public static float semitonesFor(float presetF0, float userF0) {
        if (presetF0 <= 0 || userF0 <= 0) return 0f;
        double st = 12.0 * Math.log(userF0 / presetF0) / Math.log(2.0);
        return clamp((float) st, -7f, 7f);
    }

    /** High-shelf gain (dB) that moves the preset's spectral centroid to the user's. */
    public static float brightnessFor(float presetCentroid, float userCentroid) {
        if (presetCentroid <= 0 || userCentroid <= 0) return 0f;
        double ratio = userCentroid / presetCentroid;
        double db = 12.0 * Math.log(ratio) / Math.log(2.0); // ±octave -> ±12 dB
        return clamp((float) db, -6f, 6f);
    }

    public static JSONObject profileJson(String id, String name, float userF0, float userCentroid,
                                         float presetF0, float presetCentroid, float semitones,
                                         float brightnessDb, float speed, String baseVoice) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("userF0", round1(userF0));
        o.put("userCentroid", round1(userCentroid));
        o.put("presetF0", round1(presetF0));
        o.put("presetCentroid", round1(presetCentroid));
        o.put("semitones", round2(semitones));
        o.put("brightnessDb", round2(brightnessDb));
        o.put("speed", round2(speed));
        o.put("baseVoice", baseVoice == null ? "" : baseVoice);
        o.put("createdAt", System.currentTimeMillis());
        return o;
    }

    private static float round1(float v) { return Math.round(v * 10f) / 10f; }
    private static float round2(float v) { return Math.round(v * 100f) / 100f; }
}
