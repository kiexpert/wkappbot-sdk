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
    private val ordinals = HashMap<Any, Long>()
    /** Route of every sentence that awaits its decode; a key leaves when its final text came, so late live words never replace it. */
    private val open = HashMap<Any, R>()
    /** Late words that came before [hold] of their utterance. */
    private var early: Pair<Long, LocalCaptionPreview.View>? = null

    /** The sentence awaits its decode: keep it as its own row, in spoken order, with its last live words.
     * A sentence that ended without any live word has nothing to show, so it gets no row. */
    @Synchronized fun hold(key: Any, route: R, view: LocalCaptionPreview.View?) {
        if (stopped) return
        val last = ended?.takeIf { it.route === route }
        ended = null
        val ordinal = last?.ordinal ?: ++nextOrdinal
        ordinals[key] = ordinal
        open[key] = route
        val late = early?.takeIf { it.first == ordinal }?.second
        early = null
        show(key, route, ordinal, (late ?: view ?: last?.view)?.tagged(ordinal))
    }

    private fun show(key: Any, route: R, ordinal: Long, shown: LocalCaptionPreview.View?) {
        val text = shown?.let { it.stable + it.tentative }.orEmpty()
        val words = shown?.words.orEmpty()
        if (words.isEmpty() && text.isBlank()) return
        val waitingView = when {
            words.isEmpty() -> LocalCaptionPreview.View("", if (REVIEWER_ON) "$text $CORRECTING" else text)
            REVIEWER_ON -> LocalCaptionPreview.View(shown!!.stable, "${shown.tentative} $CORRECTING",
                words + words.last().copy(text = CORRECTING, stable = false))
            else -> shown!!
        }
        waiting[key] = route to DictationLiveRows.Row(null, waitingView, null, DictationLiveRows.SourceState.ACTIVE,
            utteranceOrdinal = ordinal, finished = true)
        waitingRows = waiting.values.toList()
    }

    /** Ask while the utterance is current: the receiver of its words that are read only after it ended. */
    @Synchronized fun lateWords(): (OfflineDictationPipeline.Observation.Partial) -> Unit {
        val ordinal = state?.ordinal ?: return {}
        return { late(ordinal, it.words) }
    }

    /** All words of an ended utterance. They go to its own row only, also when it had none, and never over its final text. */
    @Synchronized private fun late(ordinal: Long, words: List<LiveWord>) {
        if (stopped || words.isEmpty()) return
        val text = words.joinToString(" ") { it.text }
        val split = words.takeWhile { it.stable }.joinToString(" ") { it.text }.length
        val view = LocalCaptionPreview.View(text.substring(0, split), text.substring(split), words)
        val key = ordinals.entries.firstOrNull { it.value == ordinal }?.key
        if (key != null) open[key]?.let { show(key, it, ordinal, view.tagged(ordinal)) }
        else if (ended?.ordinal == ordinal || state?.ordinal == ordinal) early = ordinal to view
    }

    /** The utterance number of a sentence that still awaits its decode, also when it had no live word. */
    @Synchronized fun ordinalOf(key: Any): Long? = ordinals[key]

    /** That exact sentence was archived or discarded. */
    @Synchronized fun release(key: Any) {
        ordinals.remove(key)
        open.remove(key)
        if (waiting.remove(key) != null) waitingRows = waiting.values.toList()
    }

    /** The words the waiting row of that sentence shows now, late live words included; null when none.
     * Read before a final text replaces them, so a fallback entry never saves a shorter prefix. */
    @Synchronized fun waitingText(key: Any): String? {
        val view = waiting[key]?.second?.view ?: return null
        val words = view.words.filterNot { it.text == CORRECTING && !it.stable }
        val text = if (words.isNotEmpty()) words.joinToString(" ") { it.text }
            else (view.stable + view.tentative).removeSuffix(" $CORRECTING").trim()
        return text.takeIf { it.isNotBlank() }
    }

    /** The final text of that exact sentence replaces its preview words on the same utterance row. Other rows are untouched,
     * and a blank or unknown final changes nothing, so no recognized word vanishes in between. */
    @Synchronized fun finalized(key: Any, text: String) {
        if (stopped) return
        val spoken = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (spoken.isEmpty()) return
        open.remove(key)
        val (route, row) = waiting[key] ?: return
        // Keep each live word's input-channel lane when the final has the same word count; otherwise centre it.
        val lanes = row.view.words.map { it.lane }.takeIf { it.size == spoken.size }
        val words = spoken.mapIndexed { i, word ->
            LiveWord(word, true, lane = lanes?.get(i) ?: LiveWordLane.CENTER, utterance = row.utteranceOrdinal ?: 0)
        }
        waiting[key] = route to row.copy(view = LocalCaptionPreview.View(spoken.joinToString(" "), "", words))
        waitingRows = waiting.values.toList()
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
        stopped = true; state = null; ended = null; waiting.clear(); waitingRows = emptyList(); ordinals.clear()
        open.clear(); early = null
    }

    companion object {
        const val CORRECTING = "(교정중...)"
        // No language model reviews sentences yet, so the label is not drawn. Set true when a reviewer exists.
        const val REVIEWER_ON = false
    }
}
