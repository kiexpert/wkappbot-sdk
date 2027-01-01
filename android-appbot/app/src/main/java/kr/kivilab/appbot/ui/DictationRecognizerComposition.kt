package kr.kivilab.appbot.ui

/**
 * The shipped dictation recognizer seam for the capture worker.
 * Keeping the composition in one pure place lets tests prove that the
 * wkhush-only path has no ASR decode, probe, preview or live-text hook at all.
 */
internal object DictationRecognizerComposition {
    /**
     * The one shipped composition: VAD boundaries and the non-linguistic live acoustic glyph
     * only. An utterance that ends returns [OfflineDictationPipeline.Observation.Discard]: no
     * text is produced, no final is queued and no external model is ever asked. There is
     * deliberately no decode, probe, preview or live-text parameter to pass here.
     *
     * [onVadProbability] records the Silero VAD score as a metric only; it does not gate frames.
     */
    fun wkhushOnly(
        detector: BoundedOfflineUtterance.Detector,
        retainLeadingAudio: Boolean = true,
        onWeakCandidate: (() -> Unit)? = null,
        onProgress: ((DictationLiveProgress?) -> Unit)? = null,
        onVoice: ((ShortArray, Boolean) -> Unit)? = null,
        onVadProbability: ((Float) -> Unit)? = null,
    ): BoundedOfflineUtterance = BoundedOfflineUtterance(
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
