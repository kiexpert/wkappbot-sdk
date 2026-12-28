package kr.kivilab.appbot.ui;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;

/** Reads real Korean wavs through DictationWindowNative: as they are, and as heard across an echoing, noisy room at a low level. */
public final class WindowProof {
    private static short[] read(String path) throws Exception {
        byte[] wav = Files.readAllBytes(new File(path).toPath());
        short[] pcm = new short[(wav.length - 44) / 2];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (short) ((wav[44 + 2 * i] & 0xff) | (wav[45 + 2 * i] << 8));
        return pcm;
    }

    /** Echo that fades 60 dB in 0.6 s and as strong as the voice itself, noise 10 dB below, about -39 dBFS. */
    private static short[] farRoom(short[] dry) {
        Random random = new Random(1);
        double[] tail = new double[6400];
        double energy = 0;
        for (int i = 0; i < tail.length; i++) {
            tail[i] = i < 160 ? 0 : random.nextGaussian() * Math.exp(-6.9 * i / 9600);
            energy += tail[i] * tail[i];
        }
        for (int i = 0; i < tail.length; i++) tail[i] /= Math.sqrt(energy);
        double[] wet = new double[dry.length];
        for (int i = 0; i < dry.length; i++) {
            if (dry[i] == 0) continue;
            wet[i] += dry[i];
            for (int j = 160; j < tail.length && i + j < wet.length; j++) wet[i + j] += dry[i] * tail[j];
        }
        double power = 0;
        for (double x : wet) power += x * x;
        double rms = Math.sqrt(power / wet.length), noise = rms / Math.sqrt(10), scale = 32768 * Math.pow(10, -39 / 20.0) / rms;
        short[] out = new short[wet.length];
        for (int i = 0; i < out.length; i++) out[i] = (short) Math.round((wet[i] + random.nextGaussian() * noise) * scale);
        return out;
    }

    private static String text(byte[] raw) {
        StringBuilder text = new StringBuilder();
        for (String line : new String(raw, StandardCharsets.UTF_8).split("\n")) {
            int tab = line.indexOf('\t');
            if (tab > 0) text.append(line.substring(tab + 1));
        }
        return text.toString().trim();
    }

    /** Letters of the shorter common subsequence. */
    private static int common(String a, String b) {
        int[][] n = new int[a.length() + 1][b.length() + 1];
        for (int i = 1; i <= a.length(); i++) for (int j = 1; j <= b.length(); j++)
            n[i][j] = a.charAt(i - 1) == b.charAt(j - 1) ? n[i - 1][j - 1] + 1 : Math.max(n[i - 1][j], n[i][j - 1]);
        return n[a.length()][b.length()];
    }

    public static void main(String[] args) throws Exception {
        long handle = DictationWindowNative.create(args[0] + "/model.int8.onnx", args[0] + "/tokens.txt", 2);
        if (handle == 0) throw new IllegalStateException("engine did not open");
        boolean ok = true;
        int letters = 0, kept = 0;
        for (int f = 1; f < args.length; f++) {
            short[] pcm = read(args[f]);
            pcm = Arrays.copyOf(pcm, Math.min(pcm.length, 16000 * 8));
            String clean = text(DictationWindowNative.decode(handle, pcm, pcm.length)).replace(" ", "");
            short[] far = farRoom(pcm);
            long at = System.nanoTime();
            String room = text(DictationWindowNative.decode(handle, far, far.length)).replace(" ", "");
            long spent = (System.nanoTime() - at) / 1_000_000;
            int first = 0;
            for (int n = 9600; n <= far.length && first == 0; n += 3200)
                if (!text(DictationWindowNative.decode(handle, far, n)).isEmpty()) first = n / 16;
            String said = text(DictationWindowNative.decode(handle, pcm, pcm.length));
            ok &= said.matches("(?s).*[.?!\u3002\uff1f\uff01]"); // a whole sentence ends with its mark
            letters += clean.length();
            kept += common(clean, room);
            System.out.printf("%s audio=%.2fs letters=%d far_room_same=%d first_words_by=%dms read=%dms%n",
                new File(args[f]).getName(), pcm.length / 16000.0, clean.length(), common(clean, room), first, spent);
            ok &= !clean.isEmpty() && !room.isEmpty() && (clean + room).indexOf('\uFFFD') < 0 && !(clean + room).contains("<|");
        }
        int silent = DictationWindowNative.decode(handle, new short[16000], 16000).length;
        DictationWindowNative.destroy(handle);
        System.out.println("one second of digital silence gives " + silent + " bytes");
        if (!ok || kept * 2 < letters) throw new AssertionError("a wav gave no words, showed a tag, or the far room kept under half the letters");
        System.out.println("PASS: whole-clip host proof on " + (args.length - 1) + " wavs, far room kept " + 100 * kept / letters + "% of the letters");
    }
}
