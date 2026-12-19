package kr.kivilab.appbot

import java.text.BreakIterator
import java.util.Locale

/**
 * Text-only review metadata adjacent to immutable FinalTranscriptStore rows.
 * No model, capture, transcript rewrite, Editor/IME, export, or network capability.
 */
internal class TranscriptReviewPolicy(
    private val store: LocalRows,
    private val trustedCalibrations: Set<Int>,
) {
    class Lease internal constructor(
        internal val archiveSession: FinalTranscriptStore.Session,
        internal val allowsCaptureEvidence: Boolean,
    )

    data class RowKey(val session: FinalTranscriptStore.Session, val sequence: Long)
    data class Range(val start: Int, val endExclusive: Int)
    data class SpanId(val row: RowKey, val range: Range)
    data class Estimate(val calibration: Int, val permille: Int)
    data class CandidateMark(val range: Range, val estimate: Estimate, val competingHypotheses: Boolean)
    enum class Initial { REJECTED, CONFIDENCE_UNKNOWN, NO_UNCLEAR_SPANS, FLAGGED, EXISTING_JOB }
    enum class Display { CONFIDENCE_UNKNOWN, FLAGGED_FOR_LOCAL_REVIEW, OWNER_REVIEWED }
    enum class Choice { KEEP_ORIGINAL, ACCEPT_PROPOSAL }

    data class Alternative(val replacement: String, val estimate: Estimate) {
        override fun toString() = "Alternative(replacement=<redacted>, estimate=$estimate)"
    }

    data class Span(
        val id: SpanId,
        val originalEstimate: Estimate,
        val competingHypotheses: Boolean,
        val proposal: Alternative? = null,
        val ownerChoice: Choice? = null,
    )

    enum class JobState { PENDING, NEEDS_USER, RESOLVED }
    data class JobId(val value: String)
    data class JobRef(val id: JobId, val state: JobState)

    data class Record(
        val row: RowKey, val revision: Long, val spans: List<Span>, val followUpFinished: Boolean = false,
    ) {
        val jobId get() = JobId("R1-" + row.session.id.toString(36) + "-" + row.sequence.toString(36))
        val state get() = when {
            spans.none { it.ownerChoice == null } -> JobState.RESOLVED
            followUpFinished || spans.any { it.proposal != null || it.ownerChoice != null } -> JobState.NEEDS_USER
            else -> JobState.PENDING
        }
    }

    /** Input can be created by a verified local UI only after rendering the selected current span. */
    data class OwnerTap(val id: SpanId, val renderedRevision: Long, val choice: Choice)

    interface LocalRows {
        fun readFinal(key: RowKey): FinalTranscriptStore.Final?
        fun readReview(key: RowKey): Record?

        /**
         * One atomic operation: assert the unmodified matching original exists, compare the
         * expected metadata revision (null=absent), and write the next record. Do not insert
         * or change the final text row. Implement in its app-private noBackupFilesDir DB,
         * preferably a new child table with ON DELETE CASCADE in the same transaction.
         * No plaintext alternatives in logs, export, clipboard, cloud or backup.
         */
        fun writeReviewIfCurrent(original: FinalTranscriptStore.Final, expected: Long?, next: Record): Boolean
    }

    private var active: Lease? = null

    @Synchronized
    fun beginCaptureAfterLocalConsent(archiveSession: FinalTranscriptStore.Session): Lease? =
        begin(archiveSession, true)

    /** Old rows may be reviewed later, but this lease cannot receive ASR confidence or re-decode proposals. */
    @Synchronized
    fun beginOwnerReviewAfterLocalConsent(archiveSession: FinalTranscriptStore.Session): Lease? =
        begin(archiveSession, false)

    private fun begin(archiveSession: FinalTranscriptStore.Session, evidence: Boolean): Lease? {
        if (archiveSession.id <= 0 || active != null) return null
        return Lease(archiveSession, evidence).also { active = it }
    }

    @Synchronized
    fun stop(lease: Lease): Boolean {
        if (active !== lease) return false
        active = null
        return true
    }

    /** Only token/phrase estimates covering exact rendered final ranges are accepted. */
    @Synchronized
    fun markUnclear(
        lease: Lease,
        finalized: FinalTranscriptStore.Final,
        evidence: List<CandidateMark>?,
        calibratedFullCoverage: Boolean,
    ): Initial {
        val row = RowKey(finalized.session, finalized.sequence)
        if (!lease.allowsCaptureEvidence || !owns(lease, row) || store.readFinal(row) != finalized) return Initial.REJECTED
        if (store.readReview(row)?.row == row) return Initial.EXISTING_JOB
        if (evidence == null || evidence.isEmpty() || evidence.size > MAX_ESTIMATES ||
            finalized.text.length > MAX_FINAL
        ) return Initial.CONFIDENCE_UNKNOWN

        val ranges = evidence.sortedBy { it.range.start }
        var previousEnd = 0
        for (mark in ranges) {
            if (!valid(mark.estimate) || !validRange(finalized.text, mark.range) ||
                mark.range.start < previousEnd) return Initial.CONFIDENCE_UNKNOWN
            previousEnd = mark.range.endExclusive
        }

        val unclear = ranges.filter { it.estimate.permille < MARK_BELOW || it.competingHypotheses }
        if (unclear.isEmpty()) {
            // The caller is responsible for proving calibrated coverage of the final. Partial
            // evidence never becomes a high-confidence verdict just because no low score arrived.
            return if (calibratedFullCoverage && coversText(finalized.text, ranges))
                Initial.NO_UNCLEAR_SPANS else Initial.CONFIDENCE_UNKNOWN
        }
        if (unclear.size > MAX_UNCLEAR) return Initial.CONFIDENCE_UNKNOWN
        val report = Record(row, 0L, unclear.map {
            Span(SpanId(row, it.range), it.estimate, it.competingHypotheses)
        })
        return if (store.writeReviewIfCurrent(finalized, null, report)) Initial.FLAGGED
        else if (store.readFinal(row) == finalized && store.readReview(row)?.row == row) Initial.EXISTING_JOB
        else Initial.REJECTED
    }

    @Synchronized
    fun display(lease: Lease, row: RowKey): Display {
        if (!owns(lease, row) || store.readFinal(row) == null) return Display.CONFIDENCE_UNKNOWN
        val stored = store.readReview(row)?.takeIf { it.row == row && it.spans.isNotEmpty() }
            ?: return Display.CONFIDENCE_UNKNOWN
        return if (stored.spans.any { it.ownerChoice == null }) Display.FLAGGED_FOR_LOCAL_REVIEW
        else Display.OWNER_REVIEWED
    }

    @Synchronized
    fun flagged(lease: Lease, row: RowKey): Record? {
        if (display(lease, row) != Display.FLAGGED_FOR_LOCAL_REVIEW) return null
        return store.readReview(row)?.takeIf { it.row == row }?.let { record ->
            record.copy(spans = record.spans.filter { it.ownerChoice == null })
        }
    }

    @Synchronized
    fun jobRef(lease: Lease, row: RowKey): JobRef? {
        if (!owns(lease, row) || store.readFinal(row) == null) return null
        return store.readReview(row)?.takeIf { it.row == row && it.spans.isNotEmpty() }?.let {
            JobRef(it.jobId, it.state)
        }
    }

    /** Metadata for already-visible rows in this lease's session; never read older rows or edit their text. */
    @Synchronized
    fun latestNineJobRefs(lease: Lease, snapshot: RecentUtterances.Snapshot): Map<RowKey, JobRef> {
        if (snapshot.finalized.size > 9) return emptyMap()
        return buildMap {
            snapshot.finalized.forEach { final ->
                val key = RowKey(final.session, final.sequence)
                if (owns(lease, key) && store.readFinal(key) == final) {
                    jobRef(lease, key)?.let { put(key, it) }
                }
            }
        }
    }

    /** Verified active scheduler ran out of safe work. Repeat callbacks cannot reopen or duplicate the job. */
    @Synchronized
    fun markFollowUpNeedsOwner(lease: Lease, row: RowKey, job: JobId, expectedRevision: Long): Boolean {
        if (!lease.allowsCaptureEvidence || !owns(lease, row) ||
            expectedRevision !in 0L until Long.MAX_VALUE) return false
        val original = store.readFinal(row) ?: return false
        val stored = store.readReview(row)?.takeIf {
            it.row == row && it.jobId == job && it.revision == expectedRevision && it.state == JobState.PENDING
        } ?: return false
        return store.writeReviewIfCurrent(original, expectedRevision,
            stored.copy(revision = expectedRevision + 1, followUpFinished = true))
    }

    /**
     * Accept only output from the trusted same-span local re-decode, never from a generative
     * rewrite/grammar assistant. Better score is a candidate for review, not proof or approval.
     */
    @Synchronized
    fun suggestFromSameSpanRedecode(
        lease: Lease, id: SpanId, expectedRevision: Long, candidate: Alternative,
    ): Boolean = update(lease, id, expectedRevision, requireFollowUpOpen = true) { original, current ->
        if (!lease.allowsCaptureEvidence || !valid(candidate.estimate) || candidate.estimate.calibration != current.originalEstimate.calibration ||
            candidate.estimate.permille < PROPOSE_AT_LEAST ||
            candidate.estimate.permille - current.originalEstimate.permille < MIN_IMPROVEMENT ||
            current.proposal?.let { candidate.estimate.permille <= it.estimate.permille } == true ||
            !plainAlternative(candidate.replacement) ||
            candidate.replacement == original.text.substring(id.range.start, id.range.endExclusive)
        ) null else current.copy(proposal = candidate)
    }

    @Synchronized
    fun confirmOnExplicitLocalTap(lease: Lease, tap: OwnerTap): Boolean =
        update(lease, tap.id, tap.renderedRevision) { _, current ->
            if (tap.choice == Choice.ACCEPT_PROPOSAL && current.proposal == null) null
            else current.copy(ownerChoice = tap.choice,
                proposal = current.proposal.takeIf { tap.choice == Choice.ACCEPT_PROPOSAL })
        }

    private fun update(
        lease: Lease, id: SpanId, expectedRevision: Long, requireFollowUpOpen: Boolean = false,
        mutate: (FinalTranscriptStore.Final, Span) -> Span?,
    ): Boolean {
        if (!owns(lease, id.row) || expectedRevision !in 0L until Long.MAX_VALUE) return false
        val original = store.readFinal(id.row) ?: return false
        val report = store.readReview(id.row)?.takeIf { it.row == id.row && it.revision == expectedRevision }
            ?: return false
        if (requireFollowUpOpen && report.followUpFinished) return false
        val current = report.spans.singleOrNull { it.id == id && it.ownerChoice == null } ?: return false
        if (!validRange(original.text, id.range)) return false
        val revised = mutate(original, current) ?: return false
        return store.writeReviewIfCurrent(original, expectedRevision,
            report.copy(revision = expectedRevision + 1, spans = report.spans.map {
                if (it.id == id) revised else it
            }))
    }

    private fun owns(lease: Lease, row: RowKey): Boolean =
        active === lease && row.session == lease.archiveSession && row.sequence >= 0

    private fun valid(x: Estimate) = x.calibration in trustedCalibrations && x.permille in 0..1000

    private fun plainAlternative(s: String) =
        s.length in 1..MAX_ALTERNATIVE && s == s.trim() &&
            s.any { it.isLetterOrDigit() } && PLAIN.matches(s)

    private fun coversText(s: String, ranges: List<CandidateMark>): Boolean {
        var end = 0
        for (mark in ranges) {
            if (hasWords(s, end, mark.range.start)) return false
            end = mark.range.endExclusive
        }
        return !hasWords(s, end, s.length)
    }

    private fun hasWords(s: String, start: Int, end: Int): Boolean {
        var i = start
        while (i < end) {
            val codePoint = s.codePointAt(i)
            if (Character.isLetterOrDigit(codePoint)) return true
            i += Character.charCount(codePoint)
        }
        return false
    }

    private fun validRange(s: String, range: Range): Boolean {
        if (s.length > MAX_FINAL || range.start !in 0 until s.length ||
            range.endExclusive !in (range.start + 1)..s.length) return false
        val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(s) }
        return characters.isBoundary(range.start) && characters.isBoundary(range.endExclusive) &&
            s.substring(range.start, range.endExclusive).isNotBlank()
    }

    private companion object {
        const val MAX_FINAL = 4096
        const val MAX_ESTIMATES = 256
        const val MAX_UNCLEAR = 24
        const val MAX_ALTERNATIVE = 120
        const val MARK_BELOW = 750
        const val PROPOSE_AT_LEAST = 900
        const val MIN_IMPROVEMENT = 120
        // Plain letters/marks/digits plus generic token separators; not linkifiable URLs.
        val PLAIN = Regex("[\\p{L}\\p{M}\\p{N} _'’\\-]+")
    }
}
