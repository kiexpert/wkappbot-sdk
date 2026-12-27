package kr.kivilab.appbot.ui;

/** JNI over the sherpa-onnx streaming C API (src/main/cpp/dictation-stream/bridge.cpp). One thread per handle. */
final class DictationStreamNative {
    private DictationStreamNative() {}

    /** 0 when the model files cannot be opened. */
    static native long create(String encoder, String decoder, String joiner, String tokens, int threads, float blankPenalty);

    /** UTF-8 lines "startSeconds\ttoken\n" for every token of the current utterance. */
    static native byte[] feed(long handle, short[] pcm, int offset, int count);

    /** The tokens after the tail is flushed; no more {@link #feed} until {@link #reset}. */
    static native byte[] finish(long handle);

    static native void reset(long handle);

    static native void destroy(long handle);
}
