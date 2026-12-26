package kr.kivilab.appbot.ui

import java.util.Locale

/** Order of the stereo input requests, free of Android types so host tests can use fake sources.
 * A source handed back here has passed the metadata gate only; stereo is claimed later, from
 * frames, by [StereoCaptureContract.ChannelEvidence]. */
internal object StereoSourceSelection {
    enum class Source(val wire: String, val korean: String) {
        MIC("mic", "기본 마이크"), UNPROCESSED("unprocessed", "무처리"),
        PREFERRED_MIC("preferred_mic", "내장 마이크"),
        PREFERRED_UNPROCESSED("preferred_unprocessed", "내장 마이크 무처리"),
        VOICE_RECOGNITION("voice_recognition", "음성 인식용"),
    }

    /** One source and what became of it: a fixed category, never a device identity or audio. */
    data class Tried(val source: Source, val outcome: String)
    const val CHECKING = "checking_channels"
    const val VERIFIED = "verified_stereo"

    /** Replace the passed source's outcome once frames prove or disprove it. */
    fun settle(tried: List<Tried>, outcome: String): List<Tried> =
        tried.map { if (it.outcome == CHECKING || it.outcome == VERIFIED) it.copy(outcome = outcome) else it }

    fun displayKorean(tried: List<Tried>): String =
        "스테레오 시도 · " + tried.joinToString(" · ") { "${it.source.korean}: ${it.outcome}" }

    /** One stereo request. [selected] is null when rejected, and [failure] then says why. */
    data class Attempt<S>(val selected: S?, val failure: StereoCaptureContract.Failure)
    data class Selection<S>(val selected: S?, val failure: StereoCaptureContract.Failure,
        val tried: List<Tried> = emptyList())

    interface Sources<S : Any, P : Any> {
        fun authorized(): Boolean
        fun rawSupport(): StereoCaptureContract.RawSourceSupport
        fun preferred(): P?
        fun samePreferred(first: P, second: P): Boolean
        fun attempt(source: Source, preferred: P?): Attempt<S>
    }

    fun <S : Any, P : Any> select(sources: Sources<S, P>): Selection<S> {
        var failure = StereoCaptureContract.Failure.OPEN_BUILD
        var selected: S? = null
        val tried = mutableListOf<Tried>()
        fun attempt(source: Source, preferred: P?) {
            if (!sources.authorized()) return
            val result = sources.attempt(source, preferred)
            selected = result.selected
            if (result.selected == null) failure = result.failure
            tried += Tried(source, if (result.selected != null) CHECKING else result.failure.name.lowercase(Locale.ROOT))
        }
        var support: StereoCaptureContract.RawSourceSupport? = null
        fun rawSupported(): Boolean {
            val read = sources.rawSupport()
            support = read
            return read == StereoCaptureContract.RawSourceSupport.SUPPORTED
        }
        fun pending() = selected == null && sources.authorized()

        attempt(Source.MIC, null)
        var raw = false
        if (pending() && StereoCaptureContract.mayTryAlternate(failure)) {
            raw = rawSupported()
            if (raw) attempt(Source.UNPROCESSED, null)
            else tried += Tried(Source.UNPROCESSED,
                if (support == StereoCaptureContract.RawSourceSupport.UNSUPPORTED) "unsupported" else "support_unknown")
        }
        if (pending() && StereoCaptureContract.mayPreferBuiltIn(failure)) {
            val preferred = sources.preferred()
            if (preferred != null) {
                attempt(Source.PREFERRED_MIC, preferred)
                if (raw && pending() && StereoCaptureContract.mayTryAlternate(failure) && rawSupported()) {
                    // Re-enumerate immediately before a fresh preferred request. A
                    // hot-unplug or newly ambiguous catalog must not reuse a stale input.
                    val current = sources.preferred()
                    if (current != null && sources.samePreferred(preferred, current))
                        attempt(Source.PREFERRED_UNPROCESSED, current)
                }
            }
        }
        // The source Android recommends for recognition, when the raw one is unavailable or
        // its channels are not independent. Last, so the earlier requests are unchanged.
        val mapping = StereoCaptureContract.Failure.MAPPING.name.lowercase(Locale.ROOT)
        val rawUnusable = (support != null && support != StereoCaptureContract.RawSourceSupport.SUPPORTED) ||
            tried.any { (it.source == Source.UNPROCESSED || it.source == Source.PREFERRED_UNPROCESSED) &&
                it.outcome == mapping }
        if (rawUnusable && pending() && StereoCaptureContract.mayTryAlternate(failure))
            attempt(Source.VOICE_RECOGNITION, null)
        return Selection(selected, failure, tried.toList())
    }

    /** Capture frames proved the passed source duplicates one channel: ask voice recognition,
     * once per session, before mono. Any other failure, or lost permission, goes straight to mono. */
    fun <S : Any> afterDuplicate(failure: StereoCaptureContract.Failure?, tried: List<Tried>,
        authorized: () -> Boolean, voice: () -> Attempt<S>): Selection<S> {
        val reason = failure ?: StereoCaptureContract.Failure.OPEN_BUILD
        if (reason != StereoCaptureContract.Failure.DUPLICATE_CHANNELS ||
            tried.any { it.source == Source.VOICE_RECOGNITION } || !authorized())
            return Selection(null, reason, tried)
        val result = voice()
        val outcome = if (result.selected != null) CHECKING else result.failure.name.lowercase(Locale.ROOT)
        return Selection(result.selected, if (result.selected != null) reason else result.failure,
            tried + Tried(Source.VOICE_RECOGNITION, outcome))
    }
}
