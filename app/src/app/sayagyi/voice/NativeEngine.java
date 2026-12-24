package app.sayagyi.voice;

/** JNI entry points for the on-device speech recogniser (whisper.cpp). */
public final class NativeEngine {
    static {
        System.loadLibrary("c++_shared");
        System.loadLibrary("sayagyiwhisper");
    }

    private NativeEngine() {}

    // ---- ASR (whisper.cpp) ----
    public static native long asrLoad(String path);
    public static native void asrFree(long handle);
    public static native String asrTranscribe(long handle, short[] pcm, int nSamples, String lang, int nThreads);
}
