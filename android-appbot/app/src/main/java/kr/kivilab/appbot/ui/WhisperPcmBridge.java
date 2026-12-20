package kr.kivilab.appbot.ui;

/** Internal bridge. The owning worker must serialize decode/close and verify every model before open. */
final class WhisperPcmBridge {
    private WhisperPcmBridge() {}
    static native long open(String verifiedPrivatePath);
    static native byte[] decode(long handle, short[] samples, int length);
    static native void cancel(long handle);
    static native void close(long handle);
    static native long openVad(String verifiedPrivatePath);
    static native float probability(long handle, short[] window);
    static native void resetVad(long handle);
    static native void closeVad(long handle);
}
