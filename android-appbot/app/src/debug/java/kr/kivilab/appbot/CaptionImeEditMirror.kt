package kr.kivilab.appbot

import java.text.BreakIterator
import java.util.Locale

/**
 * Local edit mirror for one just-inserted, verified caption. Ordinary InputConnection
 * success or an onUpdateSelection notification is never enough to attribute an edit.
 * Only the cooperating editor bridge and IME owner-key authority provide receipts.
 */
internal class CaptionImeEditMirror(
    private val visibility: CaptionImeVisibility,
    private val archive: Archive,
    private val cooperatingPackages: Set<String>,
    private val verifyInsert: (Editor, String, InsertAck) -> Boolean,
    private val verifyOwnerKey: (Editor, KeyEdit, Any) -> Boolean,
    private val verifyEditorAck: (Editor, KeyEdit, EditAck) -> Boolean,
    private val verifyBoundedView: (Editor, BoundedView) -> Boolean = { _, _ -> false },
    private val verifyExplicitMirrorTap: (ExplicitPrompt, Any) -> Boolean = { _, _ -> false },
) {
    class Session internal constructor(internal val archiveSession: FinalTranscriptStore.Session)
    class Track internal constructor()
    class Pending internal constructor()
    data class Preparation(val pending: Pending?, val needsExplicitLocalReview: Boolean)

    data class Range(val start: Int, val end: Int)
    data class Editor(
        val ime: CaptionImeInsertion.Editor,
        val documentIdentity: Any,
        val cooperatingEditor: Boolean,
        val noPersonalizedLearning: Boolean,
        val composing: Boolean,
        val selection: Range,
        val docRevision: Long,
    )

    data class InsertAck(
        val anchor: Range, val preRevision: Long, val postRevision: Long,
        val exactText: String, val receipt: Any,
    ) {
        override fun toString() = "InsertAck(text=<redacted>)"
    }

    data class InsertOutcome(val inserted: Boolean, val ack: InsertAck? = null)
    data class InsertResult(val inserted: Boolean, val track: Track?)

    enum class Key { REPLACE_SELECTION, BACKSPACE, DELETE_FORWARD }
    data class KeyEdit(val range: Range, val replacement: String, val key: Key) {
        override fun toString() = "KeyEdit(key=$key, replacement=<redacted>)"
    }

    data class EditAck(
        val revisedRange: Range, val preRevision: Long, val postRevision: Long,
        val revisedOwnSpan: String, val receipt: Any,
    ) {
        override fun toString() = "EditAck(text=<redacted>)"
    }

    /** Only a cooperating editor can furnish a locally requested, provenance-checked exact range. */
    data class BoundedView(val range: Range, val docRevision: Long, val exactText: String, val receipt: Any) {
        override fun toString() = "BoundedView(text=<redacted>)"
    }

    class ExplicitPrompt internal constructor(val displayedText: String) {
        override fun toString() = "ExplicitPrompt(text=<redacted>)"
    }

    data class Anchor(
        val immutable: FinalTranscriptStore.Final,
        val revision: Long,
        val lastMirroredText: String?,
    ) {
        override fun toString() = "Anchor(revision=$revision, text=<redacted>)"
    }

    interface Archive {
        /** Private exact-row lookup. No multi-row query, external editor ID or editor content. */
        fun readAnchor(row: CaptionImeInsertion.RowId): Anchor?

        /**
         * Transactionally verify the archived original+previous metadata revision and append/update
         * only local mirror sidecar. Never update original body, R1 approval or IME projection.
         * Store only stable row identity, revision and <=1024 units corrected text. No offsets,
         * SDK/editor IDs, receipt, package, transcript logs, export or glossary hook.
         */
        fun appendMirrorIfCurrent(expected: Anchor, nextRevision: Long, correctedText: String): Boolean
    }

    enum class Outcome { MIRRORED, NO_CHANGE, NO_TRACKING, NEEDS_EXPLICIT_LOCAL_REVIEW }

    private data class Active(
        val session: Session, val track: Track, val editor: Editor, val selected: CaptionImeInsertion.Row,
        val row: Anchor, val range: Range, val text: String, val docRevision: Long,
    ) {
        override fun toString() = "Active(<redacted>)"
    }

    private data class Awaiting(
        val pending: Pending, val active: Active, val edit: KeyEdit, val expectedWhole: String,
    ) {
        override fun toString() = "Awaiting(<redacted>)"
    }

    private var current: Session? = null
    private var active: Active? = null
    private var waiting: Awaiting? = null
    private var boundaryToken: Any = Any()
    private var reviewable: Active? = null
    private data class Explicit(val prompt: ExplicitPrompt, val previous: Active, val view: BoundedView)
    private var explicit: Explicit? = null

    @Synchronized
    fun beginLocalOptIn(archiveSession: FinalTranscriptStore.Session): Session? {
        if (current != null || archiveSession.id <= 0) return null
        return Session(archiveSession).also { current = it }
    }

    @Synchronized
    fun stopOrRevoke(session: Session): Boolean {
        if (current !== session) return false
        current = null
        invalidate()
        return true
    }

    /** Call on focus/editor/input-start/input-finish/hide/lock transition, even for a return to the same package. */
    @Synchronized
    fun editorBoundaryChanged() = invalidate()

    /** A new insertion, including an untrackable one, drops the previous copy. */
    @Synchronized
    fun insertAndTrack(
        session: Session?, imeEnabled: Boolean, editor: Editor, verifiedImeView: Boolean,
        choice: CaptionImeInsertion.Choice?, shown: CaptionImeInsertion.Row?,
        commitFromExplicitTap: (String) -> InsertOutcome,
    ): InsertResult {
        invalidate()
        val insertBoundary = boundaryToken
        var ack: InsertAck? = null
        val inserted = visibility.insert(imeEnabled, editor.ime, verifiedImeView, choice, shown) { text ->
            commitFromExplicitTap(text).let {
                if (it.inserted) ack = it.ack
                it.inserted
            }
        }
        if (!inserted || insertBoundary !== boundaryToken || session == null || current !== session || shown == null ||
            !eligibleEditor(editor) || editor.selection.start != editor.selection.end) return InsertResult(inserted, null)

        val committed = ack ?: return InsertResult(true, null)
        val trackable = boundedText(shown.finalText) && committed.exactText == shown.finalText &&
            committed.anchor.start == editor.selection.start &&
            committed.anchor.end.toLong() == committed.anchor.start.toLong() + shown.finalText.length &&
            validRange(committed.anchor) && adjacentRevision(editor.docRevision, committed.preRevision, committed.postRevision)
        if (!trackable || !verified { verifyInsert(editor, shown.finalText, committed) } ||
            insertBoundary !== boundaryToken || current !== session)
            return InsertResult(true, null)

        val row = archiveOrNull { archive.readAnchor(shown.id) } ?: return InsertResult(true, null)
        if (insertBoundary !== boundaryToken || current !== session || row.immutable.session != session.archiveSession || row.immutable.sequence != shown.id.sequence ||
            shown.id.sessionId != row.immutable.session.id || row.revision !in 0L until Long.MAX_VALUE ||
            (row.revision == 0L) != (row.lastMirroredText == null) ||
            (row.lastMirroredText != null && row.lastMirroredText != shown.finalText)
        ) return InsertResult(true, null)
        val token = Track()
        active = Active(session, token, editor, shown, row, committed.anchor, shown.finalText, committed.postRevision)
        return InsertResult(true, token)
    }

    /**
     * Call from owned, explicit key route BEFORE dispatching that key. This function does
     * not drive the editor or request surrounding text. Unknown provenance requests local review.
     */
    @Synchronized
    fun prepareOwnKey(track: Track, editor: Editor, edit: KeyEdit, ownerKeyReceipt: Any): Preparation {
        val now = active?.takeIf { it.track === track } ?: return Preparation(null, false)
        if (waiting != null || !matches(now, editor) || editor.docRevision != now.docRevision ||
            !within(edit.range, now.range) || !within(editor.selection, now.range) ||
            edit.replacement.length > MAX_REPLACEMENT || !verified { verifyOwnerKey(editor, edit, ownerKeyReceipt) } ||
            active !== now
        ) {
            invalidate()
            return Preparation(null, true)
        }

        val start = edit.range.start - now.range.start
        val end = edit.range.end - now.range.start
        val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(now.text) }
        val supported = boundaries.isBoundary(start) && boundaries.isBoundary(end) && when (edit.key) {
            Key.REPLACE_SELECTION -> editor.selection == edit.range
            Key.BACKSPACE -> edit.replacement.isEmpty() && editor.selection == Range(edit.range.end, edit.range.end) &&
                start < end && boundaries.preceding(end) == start
            Key.DELETE_FORWARD -> edit.replacement.isEmpty() && editor.selection == Range(edit.range.start, edit.range.start) &&
                start < end && boundaries.following(start) == end
        }
        if (!supported) { invalidate(); return Preparation(null, true) }
        val composed = now.text.replaceRange(start, end, edit.replacement)
        if (!boundedText(composed)) { invalidate(); return Preparation(null, true) }
        val pending = Pending().also { waiting = Awaiting(it, now, edit, composed) }
        return Preparation(pending, false)
    }

    /**
     * The cooperating editor must echo exactly the tracked span after its owned key
     * transaction. Guessing text from the cursor or reading an adjacent field is forbidden.
     */
    @Synchronized
    fun acceptOwnEdit(pending: Pending, editor: Editor, ack: EditAck): Outcome {
        val ready = waiting?.takeIf { it.pending === pending } ?: return Outcome.NO_TRACKING
        waiting = null
        val previous = ready.active
        if (active !== previous || !matches(previous, editor) ||
            !adjacentRevision(previous.docRevision, ack.preRevision, ack.postRevision) ||
            editor.docRevision != ack.postRevision || !validRange(ack.revisedRange) ||
            ack.revisedRange.start != previous.range.start ||
            ack.revisedRange.end.toLong() != previous.range.start.toLong() + ready.expectedWhole.length ||
            !within(editor.selection, ack.revisedRange) || editor.selection.start != editor.selection.end ||
            ack.revisedOwnSpan != ready.expectedWhole ||
            !verified { verifyEditorAck(editor, ready.edit, ack) } ||
            visibility.renderIme(true, editor.ime, true).singleOrNull {
                it.id == previous.selected.id
            } != previous.selected || active !== previous || current !== previous.session
        ) return ambiguous()

        if (ready.expectedWhole == previous.text) {
            active = previous.copy(range = ack.revisedRange, docRevision = ack.postRevision)
            return Outcome.NO_CHANGE
        }

        val version = previous.row.revision
        if (version == Long.MAX_VALUE || !verified {
                archive.appendMirrorIfCurrent(previous.row, version + 1, ready.expectedWhole)
            }) return ambiguous()
        active = previous.copy(row = previous.row.copy(revision = version + 1,
            lastMirroredText = ready.expectedWhole), range = ack.revisedRange,
            text = ready.expectedWhole, docRevision = ack.postRevision)
        return Outcome.MIRRORED
    }

    /** External app edit/selection/unknown callbacks must not carry text. Never collect an out-of-scope correction. */
    @Synchronized
    fun externalOrAmbiguousEdit(track: Track): Outcome {
        val old = active?.takeIf { it.track === track } ?: return Outcome.NO_TRACKING
        invalidate()
        reviewable = old // the tracked snapshot only; no content from the external event
        return Outcome.NEEDS_EXPLICIT_LOCAL_REVIEW
    }

    /**
     * Private local '수정 반영' preview request. Never call proactively. The input is not
     * Android surrounding text: a cooperating editor must prove this exact continued range.
     * Conservative explicit path does not accept a range extending outside the inserted span.
     */
    @Synchronized
    fun renderExplicitMirrorPreview(track: Track, editor: Editor, view: BoundedView): ExplicitPrompt? {
        explicit = null
        val previous = (reviewable ?: active)?.takeIf { it.track === track } ?: return null
        val fence = boundaryToken
        if (!matches(previous, editor) || editor.docRevision != view.docRevision ||
            view.docRevision <= previous.docRevision || !validRange(view.range) ||
            view.range.start != previous.range.start || view.range.end > previous.range.end ||
            view.range.end.toLong() != view.range.start.toLong() + view.exactText.length ||
            !within(editor.selection, view.range) || !boundedText(view.exactText) ||
            !verified { verifyBoundedView(editor, view) } || fence !== boundaryToken) return null
        active = null
        waiting = null
        reviewable = previous
        return ExplicitPrompt(view.exactText).also { explicit = Explicit(it, previous, view) }
    }

    @Synchronized
    fun confirmExplicitMirror(prompt: ExplicitPrompt, editor: Editor, ownerReceipt: Any): Outcome {
        val prepared = explicit?.takeIf { it.prompt === prompt } ?: return Outcome.NO_TRACKING
        explicit = null
        val previous = prepared.previous
        val fence = boundaryToken
        if (!matches(previous, editor) || prepared.view.docRevision != editor.docRevision ||
            !within(editor.selection, prepared.view.range) || !verified { verifyExplicitMirrorTap(prompt, ownerReceipt) } ||
            !verified { verifyBoundedView(editor, prepared.view) } || fence !== boundaryToken ||
            visibility.renderIme(true, editor.ime, true).singleOrNull {
                it.id == previous.selected.id
            } != previous.selected) return ambiguous()
        val corrected = prepared.view.exactText
        val revision = previous.row.revision
        if (corrected == previous.text) { invalidate(); return Outcome.NO_CHANGE }
        if (revision == Long.MAX_VALUE || !verified {
                archive.appendMirrorIfCurrent(previous.row, revision + 1, corrected)
            }) return ambiguous()
        invalidate() // one explicit confirmation; retries need a new insertion, not replay
        return Outcome.MIRRORED
    }

    private fun ambiguous(): Outcome {
        invalidate()
        return Outcome.NEEDS_EXPLICIT_LOCAL_REVIEW
    }

    private fun invalidate() {
        waiting = null
        active = null
        explicit = null
        reviewable = null
        boundaryToken = Any()
    }

    private fun matches(now: Active, live: Editor): Boolean =
        current === now.session && eligibleEditor(live) && live.documentIdentity === now.editor.documentIdentity &&
            live.ime.lease.let { lease -> now.editor.ime.lease.let { old ->
                lease.generation == old.generation && lease.packageName == old.packageName &&
                    lease.fieldId == old.fieldId && lease.connectionIdentity === old.connectionIdentity
            } }

    private fun eligibleEditor(e: Editor): Boolean =
        e.cooperatingEditor && e.ime.lease.packageName in cooperatingPackages && !e.noPersonalizedLearning && !e.composing &&
            e.ime.selectionOrComposition == (e.selection.start != e.selection.end) && e.docRevision in 0L until Long.MAX_VALUE &&
            validRange(e.selection) && e.ime.visible && e.ime.unlocked && !e.ime.privateHint &&
            e.ime.kind == CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT

    private fun adjacentRevision(expected: Long, old: Long, next: Long): Boolean =
        expected == old && old in 0L until Long.MAX_VALUE && next == old + 1

    private fun validRange(r: Range) = r.start >= 0 && r.end >= r.start
    private fun within(inner: Range, outer: Range) =
        validRange(inner) && inner.start >= outer.start && inner.end <= outer.end

    private fun boundedText(text: String) =
        text.length <= MAX_TEXT && CaptionImeVisibility.looksSafeForIme(text)

    private inline fun verified(block: () -> Boolean): Boolean =
        try { block() } catch (_: RuntimeException) { false }
    private inline fun <T> archiveOrNull(block: () -> T): T? =
        try { block() } catch (_: RuntimeException) { null }

    private companion object {
        const val MAX_TEXT = 1024
        const val MAX_REPLACEMENT = 96
    }
}
