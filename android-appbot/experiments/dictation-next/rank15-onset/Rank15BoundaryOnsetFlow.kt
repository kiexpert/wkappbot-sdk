package kr.kivilab.appbot.ui

/** Research-only acoustic boundary and onset flow. No segmentation, text confirmation,
 * PCM retention or speech deletion; canonical rank15 and original rise-only path preserved. */
internal class Rank15BoundaryOnsetFlow {
    /** External cues are independent evidence. A word/valley/beat hint is AMBIGUOUS;
     * CREDIBLE is reserved for externally verified boundaries, not this detector. */
    enum class Boundary { NONE, AMBIGUOUS, CREDIBLE }
    data class Frame(
        val primary: Rank15BandOnset.Frame,
        val alternative: Rank15BandOnset.Frame?,
        val boundaryCue: FallingConsensus.Cue,
        val externalBoundary: Boundary,
        val continuity: Double?,
    )
    private val principal=Rank15BandOnset.Detector()
    private val alternate=Rank15BandOnset.Detector()
    private val falling=FallingConsensus()
    private var remaining=0
    private var priorRise:Int?=null
    private var active=true

    /** Worker-owned overlapping 512-sample windows; advance by 160 samples. One FFT,
     * all branches consume the same borrowed eight band energy values synchronously. */
    fun observe(pcm:ShortArray, offset:Int, boundary:Boundary=Boundary.NONE):Frame {
        check(active) { "flow stopped; reset required" }
        return principal.withBandEnergies(pcm, offset) { energies -> observeEnergies(energies,boundary) }
    }

    /** Deterministic energy-level test seam; no global VAD or hidden thresholds in token scoring. */
    internal fun observeEnergies(energy:DoubleArray, boundary:Boundary=Boundary.NONE):Frame {
        check(active) { "flow stopped; reset required" }
        val cue=falling.observe(energy)
        when {
            boundary==Boundary.CREDIBLE -> {
                principal.clearLandmarkHistory(); alternate.reset(); remaining=0
                // A credible independent segment boundary supersedes the pending acoustic
                // hypothesis; retain adaptive noise floor in both detectors.
                falling.clearPending()
            }
            (boundary==Boundary.AMBIGUOUS || cue==FallingConsensus.Cue.AMBIGUOUS_RESTART) && remaining==0 -> {
                alternate.copyHistoryFrom(principal); alternate.clearLandmarkHistory(); remaining=12
            }
        }
        val p=principal.observeEnergies(energy)
        val a=if(remaining>0) {
            val result=alternate.observeEnergies(energy)
            remaining--
            if(remaining==0) alternate.reset()
            result
        } else null
        // Weighted overlap of consecutive nonzero rising profiles is an uncalibrated
        // continuity hint only; never part of primary onset or boundary state selection.
        val continuity=if(p.onset!=0) priorRise?.let { overlap(it,p.onset) } else null
        if(p.onset!=0) priorRise=p.onset
        return Frame(p,a,cue,boundary,continuity)
    }
    private fun overlap(a:Int,b:Int):Double {
        var low=0;var high=0
        for(i in 0 until 8) {
            val x=(a ushr (i*4)) and 15;val y=(b ushr (i*4)) and 15
            low+=minOf(x,y);high+=maxOf(x,y)
        }
        return if(high==0)0.0 else low.toDouble()/high
    }
    private fun clear() {
        principal.reset();alternate.reset();falling.reset();remaining=0;priorRise=null
    }
    fun stop() { clear();active=false }
    fun reset() { clear();active=true }
}
