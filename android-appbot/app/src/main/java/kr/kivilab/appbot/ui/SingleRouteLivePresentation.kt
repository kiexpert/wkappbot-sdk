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
    /** The utterance the recognizer just ended, for [hold]. */
    private var ended: Current<R>? = null
    private val waiting = LinkedHashMap<Any, Pair<R, DictationLiveRows.Row>>()
    private var waitingRows = emptyList<Pair<R, DictationLiveRows.Row>>()

    /** The sentence awaits its decode: keep it as its own row, in spoken order, with its last live words. */
    @Synchronized fun hold(key: Any, route: R, view: LocalCaptionPreview.View?) {
        if (stopped) return
        val last = ended?.takeIf { it.route === route }
        ended = null
        val ordinal = last?.ordinal ?: ++nextOrdinal
        val shown = (view ?: last?.view)?.tagged(ordinal)
        val text = shown?.let { it.stable + it.tentative }.orEmpty()
        val words = shown?.words.orEmpty()
        val correcting = if (words.isEmpty()) LocalCaptionPreview.View("", if (text.isBlank()) CORRECTING else "$text $CORRECTING")
            else LocalCaptionPreview.View(shown!!.stable, "${shown.tentative} $CORRECTING",
                words + words.last().copy(text = CORRECTING, stable = false))
        waiting[key] = route to DictationLiveRows.Row(null, correcting, null, DictationLiveRows.SourceState.ACTIVE,
            utteranceOrdinal = ordinal)
        waitingRows = waiting.values.toList()
    }

    /** That exact sentence was archived or discarded. */
    @Synchronized fun release(key: Any) {
        if (waiting.remove(key) != null) waitingRows = waiting.values.toList()
    }

    private fun LocalCaptionPreview.View.tagged(ordinal: Long) =
        if (words.isEmpty()) this else copy(words = words.map { it.copy(utterance = ordinal) })

    /** The same list instance until a row is added or removed. */
    @Synchronized fun held(): List<Pair<R, DictationLiveRows.Row>> = waitingRows

    // Read the genuine producer ordinal for this exact final key, only while held.
    @Synchronized fun heldOrdinal(key: Any): Long? = waiting[key]?.second?.utteranceOrdinal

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
        if (ordinal == null && old?.ordinal != null) ended = old
        publish(Current(route, ordinal, view, evidence))
    }

    /** Called immediately after this actual worker advance. Text already passed
     * OfflineDictationResults.partial; accept it only for our active utterance. */
    @Synchronized fun advanced(waiting: R?, preview: Pair<R, LocalCaptionPreview.View>?) {
        if (stopped) return
        val route = waiting ?: preview?.first
        if (route == null) { state = null; return }
        val old = state?.takeIf { it.route === route }
        val view = preview?.takeIf { it.first === route && old?.ordinal != null }?.second?.tagged(old!!.ordinal!!)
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
    @Synchronized fun stop() {
        stopped = true; state = null; ended = null; waiting.clear(); waitingRows = emptyList()
    }

    companion object { const val CORRECTING = "(교정중...)" }
}
