// Review fixture: synthetic metadata only. No PCM, permissions, sensor acquisition or product wiring.
final class TimedMonoEvidence {
    enum Clock { BOOTTIME, CALLBACK_ARRIVAL, UNKNOWN }
    record Audio(long generation, long sequence, long midpointNs, Clock clock, int strength, boolean gap) {}
    record Pose(long baselineGeneration, long timeNs, Clock clock, float x,float y,float z,float w) {}
    record Sample(Audio audio, Pose pose) {}
    record Change(int beforeStrength, int afterStrength, double relativeTurnDegrees) {}
    private static final long MAX_AGE=250_000_000L, MAX_SKEW=25_000_000L,
        MIN_STEP=50_000_000L, MAX_STEP=150_000_000L;
    private Sample previous;
    private long lastNow=-1;

    /** Returns a pair of anonymous sample observations, never a source association.
     * A bounded temporal comparison is not simultaneous stereo or a localization result.
     */
    Change observe(Audio a, Pose p, long now) {
        if (now<0 || now<lastNow) { reset(); return null; }
        lastNow=now;
        if (!valid(a,p,now)) { previous=null; return null; }
        Sample current=new Sample(a,p);
        Sample old=previous;
        previous=current;
        if (old==null) return null;
        long step=a.midpointNs-old.audio.midpointNs;
        if (a.generation!=old.audio.generation || p.baselineGeneration!=old.pose.baselineGeneration ||
            old.audio.sequence==Long.MAX_VALUE || a.sequence!=old.audio.sequence+1 ||
            step<MIN_STEP || step>MAX_STEP || p.timeNs<=old.pose.timeNs ||
            !valid(old.audio,old.pose,now)) return null;
        double dot=Math.abs((p.x*old.pose.x+p.y*old.pose.y+p.z*old.pose.z+p.w*old.pose.w)/(norm(p)*norm(old.pose)));
        return new Change(old.audio.strength,a.strength,Math.toDegrees(2*Math.acos(Math.min(1,dot))));
    }

    void reset() { previous=null; lastNow=-1; }
    private static boolean fresh(long t,long now) { return t>0 && t<=now && now-t<=MAX_AGE; }
    private static boolean valid(Audio a,Pose p,long now) {
        return a!=null && p!=null && a.clock==Clock.BOOTTIME && p.clock==Clock.BOOTTIME
            && !a.gap && a.strength>0 && a.strength<=4 && a.generation>0 && a.sequence>=0 && p.baselineGeneration>0
            && fresh(a.midpointNs,now) && fresh(p.timeNs,now)
            && Math.abs(a.midpointNs-p.timeNs)<=MAX_SKEW
            && Double.isFinite(norm(p)) && Math.abs(norm(p)-1)<.03;
    }
    private static double norm(Pose p) {
        return Math.sqrt((double)p.x*p.x+(double)p.y*p.y+(double)p.z*p.z+(double)p.w*p.w);
    }
}
