package kr.kivilab.appbot.ui;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Locale;

/** Actual JNI/model entry point, only for public mono 16kHz PCM16 clips.
 * Run with arguments absolute-library verified-model clip.pcm [clip.pcm ...].
 * No audio or transcripts printed/saved; comparison uses byte arrays in memory. */
public final class WhisperLexicalProbeHost {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        check(args.length >= 3, "library, model, PCM required");
        System.load(args[0]);
        long h = WhisperPcmBridge.open(args[1]);
        check(h != 0, "model open");
        try {
            for (int i = 2; i < args.length; ++i) {
                byte[] raw = Files.readAllBytes(Paths.get(args[i]));
                check(raw.length > 0 && raw.length <= 576000 && raw.length % 2 == 0, "PCM cap");
                short[] pcm = new short[raw.length/2];
                ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
                Arrays.fill(raw, (byte)0);
                // warm one run; alternate order. No transcript emitted.
                byte[] warm = WhisperPcmBridge.decode(h,pcm,pcm.length,0);
                check(warm != null && warm.length > 0, "warm decode");
                float[] m = new float[WhisperPcmBridge.LEXICAL_METADATA_SIZE];
                // A passed time limit gives no text and leaves the decoder usable; a limit not reached changes nothing.
                long limited = System.nanoTime();
                check(WhisperPcmBridge.decode(h,pcm,pcm.length,100)==null, "time limit ends the decode");
                check(WhisperPcmBridge.decodeWithLexicalProbabilities(h,pcm,pcm.length,m,100)==null && m[0]==-1f, "time limit rejects metadata");
                System.out.printf("two decodes with a 100 ms limit: %.0f ms%n", (System.nanoTime()-limited)/1e6);
                byte[] roomy = WhisperPcmBridge.decode(h,pcm,pcm.length,600_000);
                check(roomy != null && Arrays.equals(roomy,warm), "an unreached limit keeps the text");
                Arrays.fill(roomy,(byte)0);
                Arrays.fill(warm,(byte)0);
                for (int round=0; round<2; ++round) {
                    byte[] baseline, probe;
                    long begin = System.nanoTime(), baseNs, probeNs;
                    if (round == 0) {
                        baseline = WhisperPcmBridge.decode(h,pcm,pcm.length,0);
                        baseNs = System.nanoTime()-begin;
                        begin=System.nanoTime();
                        probe=WhisperPcmBridge.decodeWithLexicalProbabilities(h,pcm,pcm.length,m,0);
                        probeNs=System.nanoTime()-begin;
                    } else {
                        probe=WhisperPcmBridge.decodeWithLexicalProbabilities(h,pcm,pcm.length,m,0);
                        probeNs=System.nanoTime()-begin;
                        begin=System.nanoTime();
                        baseline=WhisperPcmBridge.decode(h,pcm,pcm.length,0);
                        baseNs=System.nanoTime()-begin;
                    }
                    check(baseline != null && baseline.length > 0 && Arrays.equals(baseline,probe), "UTF-8 mismatch");
                    int n = (int)m[0];
                    check(n>0 && n< m.length && n==m[0], "lexical count");
                    double sum=0;
                    float min=1;
                    int low=0;
                    for (int t=1; t<=n; ++t) {
                        float p=m[t];
                        check(Float.isFinite(p) && p>=0 && p<=1, "invalid p");
                        sum+=Math.log(p);
                        min=Math.min(min,p);
                        if (p<.55f) ++low;
                    }
                    System.out.printf(Locale.ROOT,"clip=%d samples=%d round=%d equal=true count=%d geometricMean=%.6f min=%.6f lowP055=%d baselineMs=%.3f probeMs=%.3f%n",
                        i-1,pcm.length,round+1,n,Math.exp(sum/n),min,low,baseNs/1e6,probeNs/1e6);
                    Arrays.fill(baseline,(byte)0); Arrays.fill(probe,(byte)0); Arrays.fill(m,0);
                }
                check(WhisperPcmBridge.decodeWithLexicalProbabilities(h,pcm,pcm.length,new float[1],0)==null,"bad metadata size");
                Arrays.fill(m,.5f);
                check(WhisperPcmBridge.decodeWithLexicalProbabilities(h,pcm,0,m,0)==null && m[0]==-1f && m[1]==0,"invalid decode clears metadata");
                Arrays.fill(pcm,(short)0);
            }
            WhisperPcmBridge.cancel(h);
            float[] m = new float[WhisperPcmBridge.LEXICAL_METADATA_SIZE];
            check(WhisperPcmBridge.decodeWithLexicalProbabilities(h,new short[512],512,m,0)==null && m[0]==-1f, "stop rejects metadata");
        } finally {
            WhisperPcmBridge.close(h);
        }
    }
}
