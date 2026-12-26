package kr.kivilab.appbot.ui

/** Order of the stereo input requests, free of Android types so host tests can use fake sources.
 * A source handed back here has passed the metadata gate only; stereo is claimed later, from
 * frames, by [StereoCaptureContract.ChannelEvidence]. */
internal object StereoSourceSelection {
    enum class Source { MIC, UNPROCESSED, PREFERRED_MIC, PREFERRED_UNPROCESSED }

    /** One stereo request. [selected] is null when rejected, and [failure] then says why. */
    data class Attempt<S>(val selected: S?, val failure: StereoCaptureContract.Failure)
    data class Selection<S>(val selected: S?, val failure: StereoCaptureContract.Failure)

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
        fun attempt(source: Source, preferred: P?) {
            if (!sources.authorized()) return
            val result = sources.attempt(source, preferred)
            selected = result.selected
            if (result.selected == null) failure = result.failure
        }
        fun rawSupported() = sources.rawSupport() == StereoCaptureContract.RawSourceSupport.SUPPORTED
        fun pending() = selected == null && sources.authorized()

        attempt(Source.MIC, null)
        var raw = false
        if (pending() && StereoCaptureContract.mayTryAlternate(failure)) {
            raw = rawSupported()
            if (raw) attempt(Source.UNPROCESSED, null)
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
        return Selection(selected, failure)
    }
}
