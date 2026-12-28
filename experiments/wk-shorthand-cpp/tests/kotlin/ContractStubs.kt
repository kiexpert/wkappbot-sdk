package kr.kivilab.appbot.ui

// Host-only minimal stubs for the two contract dependencies that live in the
// Android worker graph (AsyncDictationPump.kt).  The live-row contract files
// themselves (DictationLiveRows.kt, LocalCaptionPreview.kt, DictationFeedOrder.kt,
// DictationStatusTimeline.kt, CompactAcousticDisplayCodec.kt) are compiled as-is.
internal class DictationWorkerTiming {
    enum class Stage { VAD, PLAIN_ASR, LEXICAL_ASR, LIVE_PREVIEW, ACOUSTIC_HINT, ARCHIVE }
    fun activeStage(): Stage? = null
}

internal object DictationBacklogMonitor {
    enum class Level { KEEPING_UP, BEHIND, LOST }
}

// OfflineDictationPipeline.kt pulls the whole recognizer graph; only its Observation.Partial
// shape is used by LiveWordStream.kt, so the host compile stubs just that shape.
internal class OfflineDictationPipeline {
    sealed interface Observation {
        data class Partial(val text: String, val words: List<LiveWord> = emptyList()) : Observation
    }
}
