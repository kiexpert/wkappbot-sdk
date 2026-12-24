package kr.kivilab.appbot.ui;

import java.util.Arrays;

public final class DictationOrientationReferenceProof {
    static void check(boolean truth, String reason) {
        if (!truth) throw new AssertionError(reason);
    }
    static boolean near(float a, float b) { return Math.abs(a-b)<1e-6f; }
    public static void main(String[] args) {
        float[] identity = DictationOrientationReference.project(0,0,0,1);
        float half=(float)Math.sin(Math.PI/8), full=(float)Math.cos(Math.PI/8);
        float[] yaw=DictationOrientationReference.project(0,half,0,full);
        float[] pitch=DictationOrientationReference.project(half,0,0,full);
        check(identity.length==16, "only eight graphic corners");
        check(!Arrays.equals(identity,yaw), "yaw changes reference");
        float[] roll=DictationOrientationReference.project(0,0,half,full);
        check(!Arrays.equals(identity,roll), "roll changes reference");
        check(!Arrays.equals(identity,pitch), "pitch changes reference");
        check(Arrays.equals(yaw,DictationOrientationReference.project(0,-half,0,-full)), "q and -q equivalent");
        check(DictationOrientationReference.project(0,0,0,0)==null,"unavailable/zero orientation");
        check(DictationOrientationReference.project(Float.NaN,0,0,1)==null,"nonfinite");
        check(DictationOrientationReference.project(0,0,0,2)==null,"invalid norm");
        for(float[] view:new float[][]{identity,yaw,pitch})
            for(float v:view) check(Float.isFinite(v) && Math.abs(v)<=1,"bounded graphic");
        check(DictationOrientationReference.edgeCount()==12,"no separate target line");
        System.out.println("Dictation orientation reference proof PASS (neutral geometry only)");
    }
}
