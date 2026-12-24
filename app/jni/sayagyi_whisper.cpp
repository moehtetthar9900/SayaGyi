// SayaGyi — whisper.cpp JNI bridge (offline speech-to-text, 16 kHz mono PCM16 input).
// Statically links whisper.cpp + ggml; only the JNI entry points are exported.

#include <jni.h>
#include <android/log.h>

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "whisper.h"

#define TAG "Rpay2ASR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

std::string jstr_to_utf8(JNIEnv * env, jstring s) {
    if (!s) return "";
    const jchar * p = env->GetStringChars(s, nullptr);
    jsize n = env->GetStringLength(s);
    std::string out;
    out.reserve((size_t) n * 3);
    for (jsize i = 0; i < n; i++) {
        uint32_t c = p[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n) {
            uint32_t c2 = p[i + 1];
            if (c2 >= 0xDC00 && c2 <= 0xDFFF) {
                c = 0x10000 + ((c - 0xD800) << 10) + (c2 - 0xDC00);
                i++;
            }
        }
        if (c < 0x80) out.push_back((char) c);
        else if (c < 0x800) {
            out.push_back((char) (0xC0 | (c >> 6)));
            out.push_back((char) (0x80 | (c & 0x3F)));
        } else if (c < 0x10000) {
            out.push_back((char) (0xE0 | (c >> 12)));
            out.push_back((char) (0x80 | ((c >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (c & 0x3F)));
        } else {
            out.push_back((char) (0xF0 | (c >> 18)));
            out.push_back((char) (0x80 | ((c >> 12) & 0x3F)));
            out.push_back((char) (0x80 | ((c >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (c & 0x3F)));
        }
    }
    env->ReleaseStringChars(s, p);
    return out;
}

// UTF-8 (standard) -> Java String. NewStringUTF expects modified UTF-8, so decode to UTF-16 first.
jstring utf8_to_jstring(JNIEnv * env, const std::string & s) {
    std::vector<jchar> out;
    out.reserve(s.size());
    size_t i = 0, n = s.size();
    while (i < n) {
        unsigned char c = (unsigned char) s[i];
        uint32_t cp = 0xFFFD;
        size_t len = 1;
        if (c < 0x80) { cp = c; len = 1; }
        else if ((c & 0xE0) == 0xC0 && i + 1 < n) { cp = ((c & 0x1F) << 6) | ((unsigned char) s[i + 1] & 0x3F); len = 2; }
        else if ((c & 0xF0) == 0xE0 && i + 2 < n) { cp = ((c & 0x0F) << 12) | (((unsigned char) s[i + 1] & 0x3F) << 6) | ((unsigned char) s[i + 2] & 0x3F); len = 3; }
        else if ((c & 0xF8) == 0xF0 && i + 3 < n) { cp = ((c & 0x07) << 18) | (((unsigned char) s[i + 1] & 0x3F) << 12) | (((unsigned char) s[i + 2] & 0x3F) << 6) | ((unsigned char) s[i + 3] & 0x3F); len = 4; }
        i += len;
        if (cp >= 0x10000) {
            cp -= 0x10000;
            out.push_back((jchar) (0xD800 + (cp >> 10)));
            out.push_back((jchar) (0xDC00 + (cp & 0x3FF)));
        } else {
            out.push_back((jchar) cp);
        }
    }
    return env->NewString(out.data(), (jsize) out.size());
}

std::string trim(const std::string & s) {
    size_t a = 0, b = s.size();
    while (a < b && (s[a] == ' ' || s[a] == '\n' || s[a] == '\r' || s[a] == '\t')) a++;
    while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\n' || s[b - 1] == '\r' || s[b - 1] == '\t')) b--;
    return s.substr(a, b - a);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_app_sayagyi_voice_NativeEngine_asrLoad(JNIEnv * env, jclass, jstring jpath) {
    std::string path = jstr_to_utf8(env, jpath);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    cp.flash_attn = false;
    whisper_context * ctx = whisper_init_from_file_with_params(path.c_str(), cp);
    if (!ctx) {
        LOGE("whisper load failed: %s", path.c_str());
        return 0;
    }
    LOGI("whisper loaded: %s", path.c_str());
    return (jlong) (uintptr_t) ctx;
}

JNIEXPORT void JNICALL
Java_app_sayagyi_voice_NativeEngine_asrFree(JNIEnv *, jclass, jlong h) {
    auto * ctx = (whisper_context *) (uintptr_t) h;
    if (ctx) whisper_free(ctx);
}

// pcm: 16 kHz mono int16 samples. lang: "" / "auto" for detection, or a whisper language code
// such as "my" or "en". Returns the transcript, or null on failure.
JNIEXPORT jstring JNICALL
Java_app_sayagyi_voice_NativeEngine_asrTranscribe(JNIEnv * env, jclass, jlong h, jshortArray jpcm,
                                             jint n_samples, jstring jlang, jint n_threads) {
    auto * ctx = (whisper_context *) (uintptr_t) h;
    if (!ctx || !jpcm || n_samples <= 0) return nullptr;

    std::vector<jshort> raw((size_t) n_samples);
    env->GetShortArrayRegion(jpcm, 0, n_samples, raw.data());
    std::vector<float> pcm((size_t) n_samples);
    for (int i = 0; i < n_samples; i++) pcm[(size_t) i] = (float) raw[(size_t) i] / 32768.0f;

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.print_special = false;
    params.translate = false;
    params.no_context = true;
    params.no_timestamps = true;
    params.single_segment = false;
    params.n_threads = n_threads > 0 ? n_threads : 4;
    params.temperature = 0.0f;
    params.temperature_inc = 0.2f;

    std::string lang = jstr_to_utf8(env, jlang);
    if (lang.empty() || lang == "auto") {
        params.language = nullptr;
        params.detect_language = false;
    } else {
        params.language = lang.c_str();
        params.detect_language = false;
    }

    const int rc = whisper_full(ctx, params, pcm.data(), n_samples);
    if (rc != 0) {
        LOGE("whisper_full failed rc=%d", rc);
        return nullptr;
    }

    std::string out;
    const int n_seg = whisper_full_n_segments(ctx);
    for (int i = 0; i < n_seg; i++) {
        const char * text = whisper_full_get_segment_text(ctx, i);
        if (!text) continue;
        std::string seg = trim(text);
        if (seg.empty()) continue;
        if (!out.empty()) out += " ";
        out += seg;
    }
    return utf8_to_jstring(env, out);
}

}  // extern "C"
