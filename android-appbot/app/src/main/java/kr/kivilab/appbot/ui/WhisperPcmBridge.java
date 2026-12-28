package kr.kivilab.appbot.ui;

/** Internal bridge. The owning worker must serialize decode/close and verify every model before open. */
final class WhisperPcmBridge {
    private WhisperPcmBridge() {}
    static native long open(String verifiedPrivatePath);
    /** limitMillis: time limit of this final decode, 0 = none. Ends only this decode, not the decoder. */
    static native byte[] decode(long handle, short[] samples, int length, int limitMillis);
    static native byte[] decodeLivePrefix(long handle, short[] samples, int length, int budgetMillis);
    /** Advisory metadata from the same primary decode. First float is lexical count
     * (or -1 unavailable), then completed-state probabilities in lexical-token order.
     * A null text result invalidates all metadata. No timestamps; whole VAD span only. */
    static final int LEXICAL_METADATA_SIZE = 2049;
    static native byte[] decodeWithLexicalProbabilities(long handle, short[] samples, int length, float[] metadata, int limitMillis);
    static native void cancel(long handle);
    static native void close(long handle);
    static native long openVad(String verifiedPrivatePath);
    static native float probability(long handle, short[] window);
    static native void resetVad(long handle);
    static native void closeVad(long handle);
}
