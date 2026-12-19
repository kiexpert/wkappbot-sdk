package kr.kivilab.appbot

import java.util.UUID

/** Only the local IME renderer receives eligible row IDs/text; private review IDs never cross it. */
internal class CaptionImeVisibility(
    private val store: Store,
    private val runtimeVerified: (Runtime, FinalTranscriptStore.Final, AcousticEvidence, Any) -> Boolean,
    private val ownerTapVerified: (OwnerPrompt, Any) -> Boolean,
) {
    class Runtime internal constructor(val session: FinalTranscriptStore.Session, internal val stamp: String)

    data class AcousticEvidence(
        val calibrationId: Int, val spanStable: Boolean, val finalized: Boolean, val ghost: Boolean,
        val fullCoverage: Boolean, val minimumSpanScore: Int, val uncertainSpans: Int,
    )

    class OwnerPrompt internal constructor(
        internal val original: FinalTranscriptStore.Final,
        internal val reviewRevision: Long?,
        val displayedText: String,
    ) {
        override fun toString() = "OwnerPrompt(text=<redacted>)"
    }

    data class Eligibility(val runtime: Runtime?, val ownerEntries: Boolean)

    interface Store : TranscriptReviewPolicy.LocalRows {
        /** CAS against the immutable original and review revision in one writer transaction. */
        fun saveImeEligibility(original: FinalTranscriptStore.Final, runtime: Runtime?, revision: Long?,
            displayedText: String?): Boolean

        fun removeAutomaticOrQuarantine(original: FinalTranscriptStore.Final, runtime: Runtime, knownGhost: Boolean)
        fun isQuarantined(key: TranscriptReviewPolicy.RowKey): Boolean

        /** Filtering occurs in storage BEFORE the nine-row limit; do not expose the archive. */
        fun eligibleImeRows(eligibility: Eligibility): List<CaptionImeInsertion.Row>
    }

    private var active: Runtime? = null
    private var pendingPrompt: OwnerPrompt? = null

    /** Called only by the local UI after starting the opted-in capture session. Verifier is mandatory on each final. */
    @Synchronized
    fun openRuntimeAfterConsent(session: FinalTranscriptStore.Session): Runtime? {
        if (active != null || session.id <= 0) return null
        return Runtime(session, UUID.randomUUID().toString()).also { active = it }
    }

    @Synchronized
    fun closeRuntime(runtime: Runtime): Boolean {
        if (active !== runtime) return false
        active = null
        pendingPrompt = null
        return true
    }

    @Synchronized
    fun classifyFinal(runtime: Runtime, final: FinalTranscriptStore.Final, evidence: AcousticEvidence, receipt: Any): Boolean {
        if (active !== runtime || final.session != runtime.session || final.sequence < 0 ||
            !verified { runtimeVerified(runtime, final, evidence, receipt) }) return false
        if (final.text.isBlank() || !looksSafeForIme(final.text) || evidence.calibrationId <= 0 ||
            !evidence.spanStable || !evidence.finalized || evidence.ghost || !evidence.fullCoverage ||
            evidence.minimumSpanScore !in 930..1000 || evidence.uncertainSpans != 0
        ) {
            store.removeAutomaticOrQuarantine(final, runtime, knownGhost = evidence.ghost && evidence.finalized)
            return false
        }
        return store.saveImeEligibility(final, runtime, null, null)
    }

    /**
     * Private AppBot UI only. Opening this view or closing it without an explicit approval
     * performs no write. Any unresolved span prevents even creating an approval prompt.
     */
    @Synchronized
    fun renderOwnerPrompt(key: TranscriptReviewPolicy.RowKey): OwnerPrompt? {
        pendingPrompt = null
        if (store.isQuarantined(key)) return null
        val original = store.readFinal(key) ?: return null
        val review = store.readReview(key)
        val text = ownerApprovedText(original, review)?.takeIf(::looksSafeForIme) ?: return null
        return OwnerPrompt(original, review?.revision, text).also { pendingPrompt = it }
    }

    @Synchronized
    fun abandonOwnerPrompt() { pendingPrompt = null }

    @Synchronized
    fun acceptExplicitOwnerPrompt(prompt: OwnerPrompt, uiReceipt: Any): Boolean {
        if (prompt !== pendingPrompt) return false
        pendingPrompt = null // one-shot; a stale/double tap must render again
        if (!verified { ownerTapVerified(prompt, uiReceipt) }) return false
        return store.saveImeEligibility(prompt.original, null, prompt.reviewRevision, prompt.displayedText)
    }

    @Synchronized
    fun renderIme(
        enabled: Boolean, editor: CaptionImeInsertion.Editor?, confirmedLocalImeView: Boolean,
    ): List<CaptionImeInsertion.Row> {
        if (!enabled || !confirmedLocalImeView || editor == null || !editor.visible || !editor.unlocked ||
            editor.privateHint || editor.selectionOrComposition || editor.lease.generation <= 0 ||
            editor.lease.packageName.isBlank() || editor.kind != CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT
        ) return emptyList()
        return try {
            store.eligibleImeRows(Eligibility(active, ownerEntries = true))
                .takeIf { rows -> rows.size <= 9 && rows.all { looksSafeForIme(it.finalText) } }.orEmpty()
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    /** Re-query and require exact match so stale approval/body changes cannot turn an old tap into a new text. */
    @Synchronized
    fun insert(
        enabled: Boolean, editor: CaptionImeInsertion.Editor?, confirmedLocalImeView: Boolean,
        choice: CaptionImeInsertion.Choice?, expectedRenderedRow: CaptionImeInsertion.Row?,
        commitLocalText: (String) -> Boolean,
    ): Boolean {
        if (choice == null || expectedRenderedRow == null || choice.selected != expectedRenderedRow.id) return false
        val now = renderIme(enabled, editor, confirmedLocalImeView)
        if (now.singleOrNull { it.id == expectedRenderedRow.id } != expectedRenderedRow) return false
        return CaptionImeInsertion.insert(enabled, choice, editor, now, commitLocalText)
    }

    private inline fun verified(block: () -> Boolean): Boolean =
        try { block() } catch (_: RuntimeException) { false }

    companion object {
        /** Rebuilt in SQLite transaction from the exact saved final plus explicit span decisions. */
        fun ownerApprovedText(
            original: FinalTranscriptStore.Final, review: TranscriptReviewPolicy.Record?,
        ): String? {
            if (!looksSafeForIme(original.text)) return null
            if (review == null) return original.text
            if (review.row != TranscriptReviewPolicy.RowKey(original.session, original.sequence) ||
                review.spans.isEmpty() || review.spans.size > 24 ||
                review.spans.any { it.ownerChoice == null }) return null
            var cursor = 0
            val out = StringBuilder(original.text.length)
            for (span in review.spans) {
                val range = span.id.range
                if (span.id.row != review.row || range.start < cursor || range.endExclusive > original.text.length ||
                    range.start >= range.endExclusive) return null
                out.append(original.text, cursor, range.start)
                val text = if (span.ownerChoice == TranscriptReviewPolicy.Choice.ACCEPT_PROPOSAL)
                    span.proposal?.replacement ?: return null
                else original.text.substring(range.start, range.endExclusive)
                out.append(text)
                cursor = range.endExclusive
            }
            out.append(original.text, cursor, original.text.length)
            return out.toString().takeIf(::looksSafeForIme)
        }

        // Pure text visibility guard only. This is not a hallucination detector or replacement for ASR verification.
        fun looksSafeForIme(text: String): Boolean {
            if (text.length !in 1..4096) return false
            var hasLetters = false
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (cp in 0xD800..0xDFFF || cp == 0xFFFD || Character.isISOControl(cp) ||
                    Character.getType(cp) == Character.FORMAT.toInt()) return false
                hasLetters = hasLetters || Character.isLetterOrDigit(cp)
                i += Character.charCount(cp)
            }
            return hasLetters
        }
    }
}
