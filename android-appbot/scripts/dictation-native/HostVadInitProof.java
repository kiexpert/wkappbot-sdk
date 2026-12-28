package kr.kivilab.appbot.ui;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/** Opt-in host JNI proof, using the pinned Silero model and only a synthetic or public fixture.
 * A fresh streaming VAD must match explicit zero-state initialization, even after prior allocations. */
public final class HostVadInitProof {
    private static final String VAD_SHA = "2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987";
    private static final int CYCLES = 24;
    private static short[] fixture(String path) throws Exception {
        if (path != null) {
            byte[] data = Files.readAllBytes(Path.of(path));
            if (data.length == 0 || data.length > 576_000 || data.length % 2 != 0)
                throw new AssertionError("Expected bounded public mono 16k PCM16LE");
            short[] result = new short[data.length / 2];
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(result);
            return result;
        }
        short[] result = new short[5 * 16000];
        for (int i = 0; i < result.length; ++i) {
            double t = i / 16000.0;
            double gain = Math.sin(2 * Math.PI * .8 * t);
            result[i] = (short) (3000 * gain * (Math.sin(2 * Math.PI * 173 * t) + .3 * Math.sin(2 * Math.PI * 519 * t)));
        }
        return result;
    }
    private static float[] scores(long ctx, short[] data) {
        float[] output = new float[data.length / 512];
        short[] frame = new short[512];
        for (int i = 0; i < output.length; ++i) {
            System.arraycopy(data, i * 512, frame, 0, 512);
            output[i] = WhisperPcmBridge.probability(ctx, frame);
            if (!(output[i] >= 0 && output[i] <= 1)) throw new AssertionError("Invalid native probability");
        }
        return output;
    }
    private static long open(String model) {
        long ctx = WhisperPcmBridge.openVad(model);
        if (ctx == 0) throw new AssertionError("VAD open failed");
        return ctx;
    }
    private static float[] afterPriorUse(String model, short[] speech, short[] data, boolean reset) {
        long prior = open(model);
        try { WhisperPcmBridge.resetVad(prior); scores(prior, speech); }
        finally { WhisperPcmBridge.closeVad(prior); }
        long ctx = open(model);
        try { if (reset) WhisperPcmBridge.resetVad(ctx); return scores(ctx, data); }
        finally { WhisperPcmBridge.closeVad(ctx); }
    }
    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3)
            throw new IllegalArgumentException("HostVadInitProof HOST_JNI_LIBRARY PINNED_VAD_MODEL [PUBLIC_PCM16LE]");
        Path model = Path.of(args[1]).toAbsolutePath();
        if (Files.size(model) != 885098 || !VAD_SHA.equals(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(model)))))
            throw new AssertionError("Model pin mismatch");
        System.load(Path.of(args[0]).toAbsolutePath().toString());
        short[] speech = fixture(args.length == 3 ? args[2] : null);
        short[] data = new short[8192 + speech.length + 16384];
        System.arraycopy(speech, 0, data, 8192, speech.length);
        float[] reference = afterPriorUse(model.toString(), speech, data, true);
        for (int i = 0; i < CYCLES; ++i) {
            float[] fresh = afterPriorUse(model.toString(), speech, data, false);
            if (!Arrays.equals(reference, fresh)) throw new AssertionError("Fresh VAD diverged from explicit reset, cycle " + i);
            for (int j = 0; j < 16; ++j)
                if (fresh[j] >= .5f) throw new AssertionError("Leading silence triggered VAD");
        }
        System.out.println("VAD_INIT_PROOF_PASS cycles=" + CYCLES + " fresh_equals_explicit_reset=true leading_silence_false=0");
    }
}
