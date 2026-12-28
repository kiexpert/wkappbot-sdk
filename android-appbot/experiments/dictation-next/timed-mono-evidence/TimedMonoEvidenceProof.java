final class TimedMonoEvidenceProof {
    static final long T=1_000_000_000L, STEP=100_000_000L;
    static final TimedMonoEvidence.Clock BOOT=TimedMonoEvidence.Clock.BOOTTIME;
    static void ok(boolean v,String reason) { if(!v)throw new AssertionError(reason); }
    static TimedMonoEvidence.Audio audio(long t,long seq,long gen,int level,boolean gap) {
        return new TimedMonoEvidence.Audio(gen,seq,t,BOOT,level,gap);
    }
    static TimedMonoEvidence.Pose pose(long t,long baseline,double angle) {
        return new TimedMonoEvidence.Pose(baseline,t,BOOT,0,(float)Math.sin(angle/2),0,(float)Math.cos(angle/2));
    }
    static TimedMonoEvidence seeded() {
        var e=new TimedMonoEvidence();
        ok(e.observe(audio(T,1,1,2,false),pose(T,1,0),T)==null,"first sample has no comparison");
        return e;
    }
    public static void main(String[] args) {
        var e=seeded();
        var change=e.observe(audio(T+STEP,2,1,4,false),pose(T+STEP,1,Math.PI/2),T+STEP);
        ok(change!=null && Math.abs(change.relativeTurnDegrees()-90)<.001,"same-time valid motion comparison");
        ok(change.beforeStrength()==2 && change.afterStrength()==4,"reported strength only");
        var staticPair=seeded().observe(audio(T+STEP,2,1,3,false),pose(T+STEP,1,0),T+STEP);
        ok(staticPair!=null && staticPair.relativeTurnDegrees()==0,"static orientation does not fabricate motion");
        ok(seeded().observe(audio(T+STEP,2,1,2,false),pose(T+STEP-26_000_000,1,0),T+STEP)==null,"sensor skew");
        ok(seeded().observe(audio(T+STEP,2,2,2,false),pose(T+STEP,1,0),T+STEP)==null,"route reset");
        ok(seeded().observe(audio(T+STEP,2,1,2,false),pose(T+STEP,2,0),T+STEP)==null,"baseline reset");
        ok(seeded().observe(audio(T+STEP,3,1,2,false),pose(T+STEP,1,0),T+STEP)==null,"sequence gap");
        ok(seeded().observe(audio(T+STEP,2,1,2,true),pose(T+STEP,1,0),T+STEP)==null,"reported capture gap");
        ok(seeded().observe(audio(T+STEP,2,1,0,false),pose(T+STEP,1,0),T+STEP)==null,"silence");
        ok(seeded().observe(audio(T+STEP,2,1,2,false),pose(T+STEP,1,0),T+4*STEP)==null,"stale");
        ok(seeded().observe(audio(T+STEP,2,1,2,false),pose(T+STEP+1,1,0),T+STEP)==null,"future timestamp");
        ok(seeded().observe(audio(T+STEP,2,1,2,false),pose(T+STEP,1,0),T-1)==null,"clock rollback");
        var arrival=new TimedMonoEvidence.Audio(1,2,T+STEP,TimedMonoEvidence.Clock.CALLBACK_ARRIVAL,1,false);
        ok(seeded().observe(arrival,pose(T+STEP,1,0),T+STEP)==null,"read callback != capture timestamp");
        var invalid=new TimedMonoEvidence.Pose(1,T+STEP,BOOT,0,Float.NaN,0,0);
        ok(seeded().observe(audio(T+STEP,2,1,2,false),invalid,T+STEP)==null,"invalid pose");
        e.reset();
        ok(e.observe(audio(T+2*STEP,3,1,2,false),pose(T+2*STEP,1,0),T+2*STEP)==null,"explicit reset");
        System.out.println("Timed mono evidence PASS; no bearings, positions, source association or stereo output.");
    }
}
