package kr.kivilab.appbot.ui;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/** Host JNI timing of the real bridge.cpp on public fixtures. Prints numbers and digests only, never recognized text.
 * Arguments: JNI library, pinned ASR model, then mono 16 kHz PCM16LE clips. */
public final class DecodeSpeedProof {
    public static void main(String[] arg) throws Exception {
        System.load(Path.of(arg[0]).toAbsolutePath().toString());
        long handle = WhisperPcmBridge.open(arg[1]);
        if (handle == 0) throw new AssertionError("model not opened");
        try {
            for (int i = 2; i < arg.length; i++) {
                byte[] raw = Files.readAllBytes(Path.of(arg[i]));
                short[] pcm = new short[raw.length / 2];
                ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
                long[] before = counts(handle);
                float[] lexical = new float[WhisperPcmBridge.LEXICAL_METADATA_SIZE];
                long start = System.nanoTime();
                byte[] text = WhisperPcmBridge.decodeWithLexicalProbabilities(handle, pcm, pcm.length, lexical);
                long ms = (System.nanoTime() - start) / 1_000_000;
                long[] after = counts(handle);
                // Recognized-token identity: the text bytes and every lexical token probability.
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                if (text != null) {
                    digest.update(text);
                    ByteBuffer values = ByteBuffer.allocate(lexical.length * 4);
                    values.asFloatBuffer().put(lexical);
                    digest.update(values.array());
                }
                System.out.println(Path.of(arg[i]).getFileName() + " audio_ms=" + pcm.length / 16 + " wall_ms=" + ms
                    + " passes=" + (before == null ? -1 : after[1] - before[1])
                    + " bytes=" + (text == null ? 0 : text.length)
                    + " digest=" + HexFormat.of().formatHex(Arrays.copyOf(digest.digest(), 8)));
            }
        } finally { WhisperPcmBridge.close(handle); }
    }

    /** Null on a library built before the counter existed (the baseline side). */
    private static long[] counts(long handle) {
        try { return WhisperPcmBridge.passCounts(handle); } catch (UnsatisfiedLinkError missing) { return null; }
    }
}
