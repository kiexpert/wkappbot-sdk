package kr.kivilab.appbot.ui

/** One recording-session probe. Only verified stereo frames reach this observer.
 * All DSP runs on the capture worker; UI sees capability, not location or identity.
 * Never persist samples, scores, speaker-like identifiers, or audio metadata. */
internal class StereoDirectionProbe : StereoPcmObserver {
    private var estimator: StereoPhaseEstimator? = null
    @Volatile private var state = State(false, false)
    data class State(val verifiedStereo: Boolean, val directionCandidate: Boolean)
    fun snapshot(): State = state
    override fun onFrames(interleaved: ShortArray, frames: Int) {
        if (frames == 0) return
        val engine = estimator ?: StereoPhaseEstimator().also { estimator = it }
        val result = engine.offer(interleaved, frames)
        state = State(true, result?.let { it.status == StereoPhaseEstimator.Status.CANDIDATE } ?: state.directionCandidate)
    }
    override fun onDiscontinuity() {
        estimator?.reset()
        estimator = null
        state = State(false, false)
    }
}
