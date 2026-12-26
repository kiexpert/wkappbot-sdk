package kr.kivilab.appbot.ui

/** Worker-owned real VAD utterance lifecycle. One immutable observation prevents
 * independently read text and acoustic progress from crossing utterance boundaries.
 * No PCM, speaker inference, archive or IME admission occurs here. */
internal class SingleRouteLivePresentation<R : Any> {
    data class Current<R : Any>(
        val route: R, val ordinal: Long? = null,
        val view: LocalCaptionPreview.View? = null,
        val progress: DictationLiveProgress? = null,
    ) {
        fun row(): DictationLiveRows.Row? = ordinal?.let {
            DictationLiveRows.Row(null, view ?: LocalCaptionPreview.View("", ""),
                progress, DictationLiveRows.SourceState.ACTIVE, utteranceOrdinal = it)
        }
    }

    private var state: Current<R>? = null
    private var nextOrdinal = 0L
    private var stopped = false

    /** The real BoundedOfflineUtterance first COLLECTING update follows VAD acceptance.
     * Unknown acoustic noise/ordinary waiting never allocates an utterance ordinal. */
    @Synchronized fun progress(route: R?, evidence: DictationLiveProgress?) {
        if (stopped) return
        if (route == null) { state = null; return }
        val old = state?.takeIf { it.route === route }
        val ordinal = when (evidence?.stage) {
            DictationLiveProgress.Stage.COLLECTING -> old?.ordinal ?: ++nextOrdinal
            DictationLiveProgress.Stage.DECODING -> old?.ordinal
            DictationLiveProgress.Stage.UNCLASSIFIED, null -> null
        }
        // null is the recognizer's actual end/reset callback. Never attach an old
        // prefix to later weak/unclassified signal or to a different route.
        val view = old?.view?.takeIf { ordinal != null && old?.ordinal == ordinal }
        publish(Current(route, ordinal, view, evidence))
    }

    /** Called immediately after this actual worker advance. Text already passed
     * OfflineDictationResults.partial; accept it only for our active utterance. */
    @Synchronized fun advanced(waiting: R?, preview: Pair<R, LocalCaptionPreview.View>?) {
        if (stopped) return
        val route = waiting ?: preview?.first
        if (route == null) { state = null; return }
        val old = state?.takeIf { it.route === route }
        val view = preview?.takeIf { it.first === route && old?.ordinal != null }?.second
        publish(Current(route, old?.ordinal, view, old?.progress))
    }

    /** No-op worker advances preserve reference identity for bounded readers. */
    private fun publish(next: Current<R>) {
        val old = state
        if (old == null || old.route !== next.route || old.ordinal != next.ordinal ||
            old.view != next.view || old.progress != next.progress) state = next
    }

    @Synchronized fun current(): Current<R>? = state
    @Synchronized fun isCurrent(observed: Current<R>?): Boolean = !stopped && state === observed

    /** Revocation wins even if a late worker callback reaches this adapter. */
    @Synchronized fun stop() { stopped = true; state = null }
}
