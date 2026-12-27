package kr.kivilab.appbot.ui;

/**
 * JNI over the sherpa-onnx speaker embedding C API (src/main/cpp/dictation-stream/speaker.cpp), in libwk_dictation_stream.so.
 * Audio is mono PCM16 at 16000 Hz, at most 60 seconds a call. One thread per handle.
 * Failures return 0 (create) or null (embed); lastError() gives the reason.
 */
final class SpeakerEmbeddingNative {
    private SpeakerEmbeddingNative() {}

    static native long create(String modelPath, int threads);

    /** The embedding of pcm[offset .. offset+count), dim(handle) floats. */
    static native float[] embed(long handle, short[] pcm, int offset, int count, int sampleRate);

    static native int dim(long handle);

    static native void destroy(long handle);

    /** The reason for the last failure on the calling thread, or an empty string. */
    static native String lastError();
}
