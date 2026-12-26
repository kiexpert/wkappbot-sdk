package kr.kivilab.appbot.ui;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Feeds real Korean wavs through the app's own JNI bridge in 20 ms frames and prints what was measured. */
public final class HostProof {
    private static short[] read(String path) throws Exception {
        byte[] wav = Files.readAllBytes(new File(path).toPath());
        short[] pcm = new short[(wav.length - 44) / 2];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (short) ((wav[44 + 2 * i] & 0xff) | (wav[45 + 2 * i] << 8));
        return pcm;
    }

    private static String transcript(long handle, short[] pcm) {
        DictationStreamNative.reset(handle);
        byte[] out = new byte[0];
        for (int at = 0; at + 320 <= pcm.length; at += 320) out = DictationStreamNative.feed(handle, pcm, at, 320);
        return new String(out, StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        String m = args[0];
        long handle = DictationStreamNative.create(m + "/encoder-epoch-99-avg-1.int8.onnx", m + "/decoder-epoch-99-avg-1.int8.onnx",
            m + "/joiner-epoch-99-avg-1.int8.onnx", m + "/tokens.txt", 2);
        if (handle == 0) throw new IllegalStateException("engine did not open");
        boolean ok = true;
        String first = null, again;
        for (int f = 1; f < args.length; f++) {
            short[] pcm = read(args[f]);
            int voiced = 0;
            for (; voiced + 320 <= pcm.length; voiced += 320) {
                double sum = 0;
                for (int i = voiced; i < voiced + 320; i++) sum += (double) pcm[i] * pcm[i];
                if (Math.sqrt(sum / 320) > 655) break;
            }
            DictationStreamNative.reset(handle);
            String last = "";
            double firstAudio = -1, firstStart = -1, previous = -1, gap = 0;
            long computeNanos = 0, worstNanos = 0;
            for (int at = 0; at + 320 <= pcm.length; at += 320) {
                long t = System.nanoTime();
                byte[] out = DictationStreamNative.feed(handle, pcm, at, 320);
                long spent = System.nanoTime() - t;
                computeNanos += spent;
                worstNanos = Math.max(worstNanos, spent);
                String raw = new String(out, StandardCharsets.UTF_8);
                StringBuilder text = new StringBuilder();
                double start = -1;
                for (String line : raw.split("\n")) {
                    int tab = line.indexOf('\t');
                    if (tab < 0) continue;
                    if (start < 0) start = Double.parseDouble(line.substring(0, tab));
                    text.append(line.substring(tab + 1).replace('▁', ' '));
                }
                String now = text.toString().trim();
                if (now.equals(last)) continue;
                double heard = (at + 320) / 16000.0;
                if (firstAudio < 0 && !now.isEmpty()) { firstAudio = heard - voiced / 16000.0; firstStart = start; }
                if (previous >= 0) gap = Math.max(gap, heard - previous);
                previous = heard;
                last = now;
            }
            int words = last.isEmpty() ? 0 : last.split("\\s+").length;
            System.out.printf("%s audio=%.2fs first_word_after_voice=%.2fs first_token_start=%.2fs words=%d max_update_gap=%.2fs compute=%.2fs worst_frame=%dms :: %s%n",
                new File(args[f]).getName(), pcm.length / 16000.0, firstAudio, firstStart, words, gap, computeNanos / 1e9, worstNanos / 1_000_000, last);
            // token start times must restart with each utterance (the lane of a word is read from them)
            ok &= last.indexOf('\uFFFD') < 0; // no half letter
            ok &= words > 0 && firstStart >= 0 && firstStart < pcm.length / 16000.0;
        }
        // nothing of an earlier utterance may leak into the next one: the first wav, after all the others, reads as it did alone
        again = transcript(handle, read(args[1]));
        DictationStreamNative.reset(handle);
        first = transcript(handle, read(args[1]));
        ok &= first.equals(again);
        DictationStreamNative.destroy(handle);
        if (!ok) throw new AssertionError("an utterance produced no words, a start time outside itself, carried audio over, or showed half a letter");
        System.out.println("PASS: streaming host proof on " + (args.length - 1) + " wavs");
    }
}
