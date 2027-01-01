package kr.kivilab.appbot.ui

/**
 * The shipped dictation recognizer seam for the capture worker.
 * Keeping the composition in one pure place lets tests prove that the
 * wkhush-only path has no ASR decode, probe, preview or live-text hook at all.
 */
internal object DictationRecognizerComposition {
    /**
     * The one shipped composition: WkHush physical-rhythm boundaries and the non-linguistic live
     * acoustic glyph only. An utterance that ends returns
     * [OfflineDictationPipeline.Observation.Discard]: no text is produced, no final is queued
     * and no external model is ever asked. There is deliberately no decode, probe, preview or
     * live-text parameter to pass here.
     *
     * [vadMetric] is an optional Silero VAD detector used ONLY for its probability metric
     * (recorded, null when absent/failing); its speech boolean never sets the boundary —
     * [RhythmAcousticDetector] decides from the frame's own physical amplitude rhythm.
     */
    fun wkhushOnly(
        vadMetric: BoundedOfflineUtterance.Detector? = null,
        retainLeadingAudio: Boolean = true,
        onWeakCandidate: (() -> Unit)? = null,
        onProgress: ((DictationLiveProgress?) -> Unit)? = null,
        onVoice: ((ShortArray, Boolean) -> Unit)? = null,
        onVadProbability: ((Float) -> Unit)? = null,
        wrapDetector: ((BoundedOfflineUtterance.Detector) -> BoundedOfflineUtterance.Detector)? = null,
    ): BoundedOfflineUtterance {
        val rhythm = RhythmAcousticDetector(vadMetric)
        val detector = wrapDetector?.invoke(rhythm) ?: rhythm
        return BoundedOfflineUtterance(
            detector = detector,
            decode = { _, _ -> OfflineDictationPipeline.Observation.Discard },
            probe = null,
            retainLeadingAudio = retainLeadingAudio,
            onWeakCandidate = onWeakCandidate,
            onProgress = onProgress,
            livePreview = null,
            liveStream = null,
            deferFinals = false,
            onLiveTail = null,
            onVoice = onVoice,
            lateWords = null,
            onVadProbability = onVadProbability,
        )
    }
}
