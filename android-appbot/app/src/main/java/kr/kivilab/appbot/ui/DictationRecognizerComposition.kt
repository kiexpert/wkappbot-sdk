package kr.kivilab.appbot.ui

/**
 * The shipped dictation recognizer seam for the capture worker.
 * Keeping the composition in one pure place lets tests prove that the
 * wkhush-only path has no external ASR decode, probe, preview or live-text hook at all.
 */
internal object DictationRecognizerComposition {
    /**
     * The one shipped composition: WkHush physical-rhythm boundaries and the non-linguistic live
     * acoustic glyph. An utterance that ends is decoded with the pure-token wkhush syllable
     * decoder ([decoder]) when a `.wkdec` package is loaded: its Hangul syllables become the live
     * text and the final text. With no package (`decoder == null`) an utterance returns
     * [OfflineDictationPipeline.Observation.Discard] exactly as before: no text is produced, no
     * final is queued and no external model is ever asked. There is deliberately no external ASR
     * decode, probe or sentence-model parameter to pass here.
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
        decoder: WkhushUtteranceDecoder? = null,
    ): BoundedOfflineUtterance {
        val rhythm = RhythmAcousticDetector(vadMetric)
        val detector = wrapDetector?.invoke(rhythm) ?: rhythm
        // Pure wkhush token decode of the utterance audio; null when no .wkdec package is loaded.
        // final=true: the archived sentence decode; the live preview below passes final=false so
        // its repeated reads move only the separate preview counter.
        val wkhushText: ((ShortArray, Int, Boolean) -> String)? = decoder?.let { d ->
            { pcm, count, final -> d.decodeUtterance(pcm, count, final) }
        }
        return BoundedOfflineUtterance(
            detector = detector,
            decode = { pcm, count ->
                val text = try { wkhushText?.invoke(pcm, count, true).orEmpty() } catch (_: RuntimeException) { "" }
                if (text.isNotEmpty())
                    OfflineDictationPipeline.Observation.Endpoint(text, OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
                else OfflineDictationPipeline.Observation.Discard
            },
            probe = null,
            retainLeadingAudio = retainLeadingAudio,
            onWeakCandidate = onWeakCandidate,
            onProgress = onProgress,
            livePreview = wkhushText?.let { decode ->
                // Same-worker preview of the current utterance: pure-token syllables only, no archive.
                LiveWordPreviewCadence(
                    decode = { pcm, count ->
                        try { decode(pcm, count, false).takeIf { it.isNotEmpty() } } catch (_: RuntimeException) { null }
                    },
                    canAttempt = { true },
                )
            },
            liveStream = null,
            deferFinals = false,
            onLiveTail = null,
            onVoice = onVoice,
            lateWords = null,
            onVadProbability = onVadProbability,
        )
    }
}
