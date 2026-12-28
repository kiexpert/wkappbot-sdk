package kr.kivilab.appbot.ui

/**
 * Keyboard display metadata only. It deliberately returns neither transcript text
 * nor session/source IDs, candidate text, jamo or inferred speaker labels.
 * Only exact unedited archive keys may contribute; no archive/IME write access.
 */
internal data class WhisperImeReviewHint(
    val pendingCount: Int = 0,
    val markedPositions: Set<Int> = emptySet(),
) {
    data class Key(val session: String, val sequence: Long, val spokenAt: Long)
    data class Row(val key: Key, val revision: Long, val eligible: Boolean, val corrected: Boolean)
    data class Fact(val key: Key, val uncertain: Boolean)

    fun header(): String = when {
        pendingCount > 0 -> "속삭속기 · 검토 대기 ${pendingCount}개 (앱봇에서 확인)"
        markedPositions.isNotEmpty() -> "속삭속기 · ⓘ 검토 표시"
        else -> "AppBot IME active"
    }

    /** Label only, never the string passed to InputConnection. */
    fun label(position: Int, approvedText: String): String {
        // Delimit by whitespace only; keep punctuation, Hangul jamo, emoji and
        // combining characters intact rather than truncating UTF-16 code units.
        val trimmed = approvedText.trimEnd()
        val lastWord = trimmed.substring(trimmed.indexOfLast { it.isWhitespace() } + 1)
        val compact = "…$lastWord"
        return if (position in markedPositions) "ⓘ $compact" else compact
    }

    companion object {
        fun project(eligibleRows: List<Row>, recentRows: List<Row>, facts: List<Fact>): WhisperImeReviewHint {
            // Duplicate facts are ambiguous: do not trust either.
            val exact = facts.takeLast(9).groupBy { it.key }.filterValues { it.size == 1 }.mapValues { it.value.single() }
            val pending = recentRows.take(9).distinctBy { it.key }.count { row ->
                row.revision == 0L && !row.eligible && !row.corrected && row.key in exact
            }
            val marked = eligibleRows.take(9).mapIndexedNotNull { index, row ->
                index.takeIf {
                    row.revision == 0L && row.eligible && !row.corrected && exact[row.key]?.uncertain == true
                }
            }.toSet()
            return WhisperImeReviewHint(pending, marked)
        }
    }
}

/**
 * Future-only speaker button projection. The caller must provide actual session-
 * scoped source facts from a verified capture/diarization producer; text similarity,
 * list position or a guessed identity is not such a fact. Not wired to today's mono
 * IME: with no genuine source facts every approved record remains its own button.
 *
 * The returned records must still be re-read from the archive and checked against
 * the active editor at tap time. No text, identities or audio are persisted here.
 */
internal object SpeakerImeButtonProjection {
    data class ProducerFact(
        val key: WhisperImeReviewHint.Key,
        val revision: Long,
        val sourceId: String,
    )
    private data class Source(val session: String, val id: String)

    fun select(
        rows: List<WhisperImeReviewHint.Row>,
        verifiedFacts: List<ProducerFact>,
    ): List<WhisperImeReviewHint.Row> {
        // An ambiguous or stale record/fact is never allowed to stand for a source.
        // Identical duplicate archive rows are harmless, but conflicting versions
        // of the same archive key cannot be selected without a fresh archive read.
        val exactFacts = verifiedFacts.groupBy { it.key }
        val seenSources = mutableSetOf<Source>()
        return rows.groupBy { it.key }.values
            .mapNotNull { it.distinct().singleOrNull() }
            .filter { it.eligible || it.corrected }
            .sortedWith(compareByDescending<WhisperImeReviewHint.Row> { it.key.spokenAt }
                .thenBy { it.key.session }.thenByDescending { it.key.sequence })
            .filter { row ->
                val fact = exactFacts[row.key]?.singleOrNull()
                    ?.takeIf { it.revision == row.revision && it.sourceId.isNotBlank() }
                // Unknown remains an independent record, not a fake speaker.
                fact == null || seenSources.add(Source(row.key.session, fact.sourceId))
            }
            .take(9)
    }
}
