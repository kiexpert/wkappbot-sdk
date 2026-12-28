package kr.kivilab.appbot.ui

/** Research-only acoustic valley cue. No speech classification, hard cut, or lexical score.
 * A candidate decline requires all relevant interior bands to fall across consecutive hops,
 * followed by a fresh rise. Even that evidence is only an ambiguous reset hypothesis. */
internal class FallingConsensus {
    enum class Cue { NONE, DECLINE_PENDING, AMBIGUOUS_RESTART }
    private val floor=DoubleArray(8)
    private val previous=DoubleArray(8)
    private var initialized=false
    private var mask=0
    private var fallRun=0
    private var pending=0
    private var pendingMask=0
    private val reference=DoubleArray(8)

    fun observe(energy:DoubleArray):Cue {
        require(energy.size==8 && energy.all{it.isFinite() && it>=0.0})
        if(!initialized) {
            energy.copyInto(floor);energy.copyInto(previous);initialized=true
            return Cue.NONE
        }
        // Edge bands 0/7 are not linguistic evidence. Absent or near-floor interior bands
        // must not veto a consensus among actually active bands.
        var active=0
        val strongest=(1..6).maxOf { previous[it] }
        for(b in 1..6) if(previous[b]>4*maxOf(floor[b],1e-7) && previous[b]>=strongest*.02)
            active=active or (1 shl b)
        var cue=Cue.NONE
        if(pending>0) {
            // A delayed reflection can also satisfy this: forbid credible/confirmed output.
            val fresh=(1..6).count { b -> pendingMask and (1 shl b)!=0 &&
                energy[b]>4*maxOf(floor[b],1e-7) && energy[b]>1.8*maxOf(previous[b],1e-7) &&
                energy[b]>.10*reference[b] }>=2
            pending--
            if(fresh) { cue=Cue.AMBIGUOUS_RESTART; pending=0; mask=0; fallRun=0 }
        } else {
            if(fallRun==0) { mask=active; previous.copyInto(reference) }
            val relevant=Integer.bitCount(mask)
            // During a descent preserve initial active group; once near floor, no
            // additional percentage decrease is demanded of that already-quiet band.
            val allFall=(1..6).all { b -> mask and (1 shl b)==0 ||
                (energy[b]<=previous[b]*.82 && previous[b]>1e-7) ||
                (fallRun>0 && energy[b]<=floor[b]*1.2 && previous[b]<=floor[b]*1.2) }
            // New rising active band during the same valley breaks consensus.
            val competing=(1..6).any { b -> energy[b]>4*maxOf(floor[b],1e-7) && energy[b]>1.25*maxOf(previous[b],1e-7) }
            if(relevant>=2 && allFall && !competing) {
                fallRun++
                if(fallRun>=2) { pending=12;pendingMask=mask; cue=Cue.DECLINE_PENDING;fallRun=0;mask=0 }
            } else { fallRun=0;mask=0 }
        }
        for(b in 0..7) floor[b]+=(energy[b]-floor[b])*(if(energy[b]<floor[b]) .18 else .005)
        energy.copyInto(previous)
        return cue
    }
    /** Credible independent boundary supersedes valley hypotheses, not ambient floor. */
    fun clearPending(){mask=0;fallRun=0;pending=0;pendingMask=0;reference.fill(0.0)}
    fun reset(){floor.fill(0.0);previous.fill(0.0);initialized=false;clearPending()}
}
