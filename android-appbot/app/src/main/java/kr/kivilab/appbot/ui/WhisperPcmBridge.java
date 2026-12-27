package kr.kivilab.appbot.ui;

/** Internal bridge. The owning worker must serialize decode/close and verify every model before open. */
final class WhisperPcmBridge {
    private WhisperPcmBridge() {}
    static native long open(String verifiedPrivatePath);
    static native byte[] decode(long handle, short[] samples, int length);
    static native byte[] decodeLivePrefix(long handle, short[] samples, int length, int budgetMillis);
    /** Advisory metadata from the same primary decode. First float is lexical count
     * (or -1 unavailable), then completed-state probabilities in lexical-token order.
     * A null text result invalidates all metadata. No timestamps; whole VAD span only. */
    static final int LEXICAL_METADATA_SIZE = 2049;
    static native byte[] decodeWithLexicalProbabilities(long handle, short[] samples, int length, float[] metadata);
    /** {final decodes, temperature passes, most passes in one decode}; counters only, never audio or text. */
    static native long[] passCounts(long handle);
    static native void cancel(long handle);
    static native void close(long handle);
    static native long openVad(String verifiedPrivatePath);
    static native float probability(long handle, short[] window);
    static native void resetVad(long handle);
    static native void closeVad(long handle);
}
