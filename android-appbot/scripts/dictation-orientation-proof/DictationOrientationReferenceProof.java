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
        check(identity.length==32, "only sixteen graphic grid points");
        check(!Arrays.equals(identity,yaw), "yaw changes reference");
        float[] roll=DictationOrientationReference.project(0,0,half,full);
        check(!Arrays.equals(identity,roll), "roll changes reference");
        check(!Arrays.equals(identity,pitch), "pitch changes reference");
        check(Arrays.equals(yaw,DictationOrientationReference.project(0,-half,0,-full)), "q and -q equivalent");
        check(DictationOrientationReference.project(0,0,0,0)==null,"unavailable/zero orientation");
        check(DictationOrientationReference.project(Float.NaN,0,0,1)==null,"nonfinite");
        check(DictationOrientationReference.project(0,0,0,2)==null,"invalid norm");
        for(float[] view:new float[][]{identity,yaw,pitch,roll})
            for(float v:view) check(Float.isFinite(v) && Math.abs(v)<=1,"bounded graphic");
        check(near(identity[0],-identity[30]) && near(identity[1],-identity[31]),"initial centered symmetric plane");
        check(Math.abs(pitch[1]-pitch[25]) < Math.abs(identity[1]-identity[25]),"pitch foreshortens plane height");
        check(DictationOrientationReference.project(0,(float)Math.sqrt(.5),0,(float)Math.sqrt(.5))==null,"edge-on hides");
        check(DictationOrientationReference.project((float)Math.sqrt(.5),0,0,(float)Math.sqrt(.5))==null,"upright views ground edge-on");
        check(DictationOrientationReference.edgeCount()==8,"only border and off-center subdivision lines");
        System.out.println("Dictation orientation reference proof PASS (neutral geometry only)");
    }
}
