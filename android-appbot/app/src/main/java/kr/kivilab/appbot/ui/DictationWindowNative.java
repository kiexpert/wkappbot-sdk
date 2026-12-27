package kr.kivilab.appbot.ui;

/** JNI over the sherpa-onnx offline C API (src/main/cpp/dictation-stream/window.cpp). One thread per handle. */
final class DictationWindowNative {
    private DictationWindowNative() {}

    /** 0 when the model files cannot be opened. */
    static native long create(String model, String tokens, int threads);

    /** UTF-8 lines "startSeconds\ttoken\n" for the first {@code count} samples; empty when there is no speech. */
    static native byte[] decode(long handle, short[] pcm, int count);

    static native void destroy(long handle);
}
