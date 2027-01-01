package kr.kivilab.appbot.ui

/**
 * 속삭속기 experimental review overlay. RAM-only, no archive/IME write API.
 * Default advisory analysis begins only inside an already owner-authorized capture.
 * No microphone start, archive write or IME eligibility is provided here.
 */
internal class WhisperReviewStore(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    enum class Mode { OFF, NEXT_CAPTURE, ACTIVE }
    class JamoShortlist private constructor(val startMs: Int, val endMs: Int, val candidates: List<String>) {
        companion object {
            private val medials = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
            /** Call only with an actually aligned acoustic extractor's shortlist, not text decomposition. */
            fun aligned(startMs: Int, endMs: Int, spanMs: Int, candidates: List<String>): JamoShortlist? {
                if (spanMs !in 1..18_000 || startMs < 0 || endMs <= startMs || endMs > spanMs ||
                    candidates.size !in 1..3 || candidates.distinct().size != candidates.size ||
                    candidates.any { it.length != 1 || it[0] !in medials }) return null
                return JamoShortlist(startMs, endMs, candidates.toList())
            }
        }
    }
    data class View(
        val key: DeferredRecognitionQueue.Key,
        val meanTokenP: Double?,
        val lexicalTokens: Int?,
        val uncertain: Boolean,
        val shortlist: JamoShortlist? = null,
        val retryText: String? = null,
        internal val retryDeadline: Long = 0,
        val noiseHint: WhisperSoundCode.Hint? = null,
        val tokenDistribution: RetryDecoderEvidence.Distribution? = null,
        // Decoder input span at 16kHz, in whole milliseconds, not wall-clock or token timestamps.
        val decoderSpanMs: Int? = null,
        val rankReview: Rank15AdvisoryContract.Metadata? = null,
        /** Live SenseVoice text kept beside a doubtful Whisper final (RAM only, [DictationFusion] alt text). */
        val altText: String? = null,
        internal val altDeadline: Long = 0,
    )
    private var armed = false
    private var active: Capture? = null
    private var acousticCandidates = 0
    private val rows = LinkedHashMap<DeferredRecognitionQueue.Key, View>()
    @Synchronized fun mode(): Mode = when {
        active != null -> Mode.ACTIVE
        armed -> Mode.NEXT_CAPTURE
        else -> Mode.OFF
    }
    @Synchronized fun armNext(): Boolean {
        if (active != null) return false
        armed = true
        return true
    }
    @Synchronized fun off() {
        armed = false; active = null; rows.clear(); acousticCandidates = 0
    }
    @Synchronized fun begin(authorized: () -> Boolean): Capture? {
        if (!armed || active != null || !runCatching(authorized).getOrDefault(false)) return null
        armed = false
        return Capture(this, authorized).also { active = it; rows.clear(); acousticCandidates = 0 }
    }
    /** Product path: the existing owner-authorized recording is enough.
     * A fresh, valid capture is still required; no permission or recording starts here. */
    @Synchronized fun beginAuthorizedDefault(authorized: () -> Boolean): Capture? {
        if (active != null || !runCatching(authorized).getOrDefault(false)) return null
        armed = false
        return Capture(this, authorized).also { active = it; rows.clear(); acousticCandidates = 0 }
    }
    @Synchronized private fun live(capture: Capture): Boolean {
        if (active !== capture) return false
        if (!runCatching(capture.authorized).getOrDefault(false)) {
            off()
            return false
        }
        return true
    }
    /** Count only acoustic candidates, not recognized speech or speaker identities. */
    @Synchronized private fun noteCandidate(c: Capture) {
        if (live(c) && acousticCandidates < Int.MAX_VALUE) acousticCandidates++
    }
    @Synchronized fun candidateCount(): Int {
        val c = active ?: return 0
        return if (live(c)) acousticCandidates else 0
    }
    @Synchronized private fun record(c: Capture, key: DeferredRecognitionQueue.Key, evidence: RetryDecoderEvidence?, threshold: Double, spanSamples: Int?, altText: String? = null): Boolean {
        if (!live(c) || key.session.isBlank() || key.sequence < 0 || key.spokenAt < 0 ||
            !threshold.isFinite() || threshold !in 0.0..1.0) return false
        // The capture caller publishes only after the original archive transaction succeeds.
        // Ignore repeated/stale keys; the original is never replaced.
        if (key in rows) return false
        // Same short RAM lifetime as a retry candidate: reviewed text is never kept for the whole capture.
        val alt = altText?.takeIf { it.isNotBlank() && it.length <= 4_000 && it.none { c -> c.isISOControl() } }
        rows[key] = View(key, evidence?.geometricMean, evidence?.tokenCount,
            evidence != null && evidence.geometricMean < threshold,
            tokenDistribution = evidence?.distribution,
            decoderSpanMs = spanSamples?.takeIf { it in 1..288_000 }?.let { it / 16 },
            altText = alt, altDeadline = if (alt != null) clock() + ALT_TTL_MS else 0)
        while (rows.size > 9) rows.remove(rows.keys.first())
        return true
    }
    /** Only the enum survives the borrowed PCM callback. No interior vector,
     * power, audio, persisted value, score fusion or text mutation. */
    @Synchronized private fun noise(c: Capture, key: DeferredRecognitionQueue.Key, hint: WhisperSoundCode.Hint) {
        if (!live(c)) return
        val row = rows[key]?.takeIf { it.uncertain && it.noiseHint == null } ?: return
        rows[key] = row.copy(noiseHint = hint)
    }
    @Synchronized private fun rank(c: Capture, key: DeferredRecognitionQueue.Key, metadata: Rank15AdvisoryContract.Metadata) {
        if (!live(c)) return
        val row = rows[key]?.takeIf { it.uncertain && it.rankReview == null } ?: return
        rows[key] = row.copy(rankReview = metadata)
    }

    @Synchronized private fun jamo(c: Capture, key: DeferredRecognitionQueue.Key, shortlist: JamoShortlist) {
        if (!live(c)) return
        val row = rows[key]?.takeIf { it.uncertain } ?: return
        rows[key] = row.copy(shortlist = shortlist)
    }
    @Synchronized private fun retry(c: Capture, key: DeferredRecognitionQueue.Key, candidate: DeferredRecognitionQueue.ReviewOnlyCandidate) {
        if (!live(c) || key != candidate.key || clock() >= candidate.deadline) return
        val row = rows[key]?.takeIf { it.uncertain } ?: return
        if (candidate.text.isBlank() || candidate.text.length > 4000 || candidate.text.any { it == '\u0000' }) return
        rows[key] = row.copy(retryText = candidate.text, retryDeadline = candidate.deadline)
    }
    /** UI poll: snapshot only when this exact capture is still authorized. */
    @Synchronized fun snapshot(): List<View> {
        val c = active ?: return emptyList()
        if (!live(c)) return emptyList()
        val now = clock()
        for ((key, row) in rows.toMap()) {
            var next = row
            if (next.retryText != null && now >= next.retryDeadline) next = next.copy(retryText = null, retryDeadline = 0)
            if (next.altText != null && now >= next.altDeadline) next = next.copy(altText = null, altDeadline = 0)
            if (next !== row) rows[key] = next
        }
        return rows.values.toList()
    }
    @Synchronized private fun clear(c: Capture) { if (active === c) { rows.clear(); acousticCandidates = 0 } }
    @Synchronized private fun end(c: Capture) { if (active === c) off() }

    internal class Capture internal constructor(private val owner: WhisperReviewStore, internal val authorized: () -> Boolean) : AutoCloseable {
        fun isCurrent() = owner.live(this)
        fun noteAcousticCandidate() = owner.noteCandidate(this)
        fun recordArchived(key: DeferredRecognitionQueue.Key, evidence: RetryDecoderEvidence?, threshold: Double,
            spanSamples: Int? = null, altText: String? = null) = owner.record(this, key, evidence, threshold, spanSamples, altText)
        fun showNoiseHint(key: DeferredRecognitionQueue.Key, hint: WhisperSoundCode.Hint) = owner.noise(this, key, hint)
        fun showRankReview(key: DeferredRecognitionQueue.Key, metadata: Rank15AdvisoryContract.Metadata) = owner.rank(this,key,metadata)
        /** Reserved for aligned candidate provider; none in ordinary production Whisper. */
        fun showAligned(key: DeferredRecognitionQueue.Key, shortlist: JamoShortlist) = owner.jamo(this, key, shortlist)
        /** The caller must first pass DeferredRecognitionQueue.mayShow for its own queue. */
        fun showRetry(candidate: DeferredRecognitionQueue.ReviewOnlyCandidate) = owner.retry(this, candidate.key, candidate)
        fun clearRoute() = owner.clear(this)
        override fun close() = owner.end(this)
    }

    companion object {
        /** A kept alternative text lives this long in the RAM-only review overlay, same as a retry candidate. */
        const val ALT_TTL_MS = 30_000L
        /** No disk preferences, original transcript copies, or PCM. Optional retry text is ephemeral review only. */
        val current = WhisperReviewStore()
        fun forUneditedRow(rows: List<View>, session: String, sequence: Long, spokenAt: Long, revision: Long): View? =
            if (revision != 0L) null else rows.singleOrNull {
                it.key.session == session && it.key.sequence == sequence && it.key.spokenAt == spokenAt
            }
    }
}


/** A pure formatter for the review-only UI; never returns text for archive or IME. */
internal object WhisperReviewPresentation {
    /**
     * Only exact unedited, visible archive rows matched by the caller are admitted here.
     * These are spectral hints, not confirmed noise or speaker identities. This single
     * advisory summary is display-only: it must not replace or promote any text.
     * Only exact digital silence folds automatically; the owner may explicitly
     * fold other matched advisory rows, and can expand all originals.
     */
    fun noiseCandidateKeys(matchedRows: List<WhisperReviewStore.View>): Set<DeferredRecognitionQueue.Key> =
        matchedRows.asSequence()
            .filter { it.uncertain && it.noiseHint != null && it.noiseHint != WhisperSoundCode.Hint.NONE }
            .map { it.key }.toSet()

    // Only the exact all-zero input proof can auto-fold. Spectral hints may
    // include speech (especially quiet whispers) and remain expanded by default.
    fun digitalSilenceKeys(matchedRows: List<WhisperReviewStore.View>): Set<DeferredRecognitionQueue.Key> =
        matchedRows.asSequence().filter { it.uncertain && it.noiseHint == WhisperSoundCode.Hint.SILENT }
            .map { it.key }.toSet()

    enum class FoldMode { AUTO, EXPANDED, OWNER_FOLDED }
    fun hiddenNoiseKeys(matchedRows: List<WhisperReviewStore.View>, mode: FoldMode): Set<DeferredRecognitionQueue.Key> =
        when (mode) {
            FoldMode.AUTO -> digitalSilenceKeys(matchedRows)
            FoldMode.EXPANDED -> emptySet()
            FoldMode.OWNER_FOLDED -> noiseCandidateKeys(matchedRows)
        }

    fun noiseSummary(matchedRows: List<WhisperReviewStore.View>): String? {
        val count = noiseCandidateKeys(matchedRows).size
        val silent = digitalSilenceKeys(matchedRows).size
        val possible = count - silent
        return listOfNotNull("디지털 무음 ${silent}건".takeIf { silent > 0 },
            "잡음 가능성 ${possible}건".takeIf { possible > 0 })
            .takeIf { it.isNotEmpty() }?.joinToString(" · ")?.plus(" (원문 유지)")
    }

    /** The supplied exact keys determine display folding only, never archive
     * or IME eligibility. Non-silence hints require an explicit owner fold. */
    fun <T> afterOwnerFold(rows: List<T>, candidateKeys: Set<DeferredRecognitionQueue.Key>,
        folded: Boolean, exactUneditedKey: (T) -> DeferredRecognitionQueue.Key?): List<T> =
        if (!folded) rows else rows.filterNot { exactUneditedKey(it)?.let(candidateKeys::contains) == true }

    fun details(view: WhisperReviewStore.View): String {
        val mean = view.meanTokenP
        return buildString {
            append("속삭속기 · 검토용")
            if (mean != null) {
                append("\n전체 발화 토큰 평균(기하): ")
                append(java.lang.String.format(java.util.Locale.ROOT, "%.3f", mean))
                append(" · "); append(view.lexicalTokens); append("개")
                view.tokenDistribution?.let { distribution ->
                    append("\n디코더 원시 토큰 점수 최저: ")
                    append(java.lang.String.format(java.util.Locale.ROOT, "%.3f", distribution.minimum))
                    append(" · 구간별 개수(<.25/.25–<.50/.50–<.75/≥.75): ")
                    append(distribution.belowQuarter); append('/'); append(distribution.quarterToHalf)
                    append('/'); append(distribution.halfToThreeQuarters); append('/'); append(distribution.atLeastThreeQuarters)
                }
                append("\n정답 확률이나 글자별 신뢰도가 아니에요.")
            } else append("\n이 발화의 토큰 측정값 없음")
            view.decoderSpanMs?.let { append("\n디코더 입력 구간: "); append(it); append("ms (토큰 시각 아님)") }
            val noise = when (view.noiseHint) {
                WhisperSoundCode.Hint.LOW_TONE -> "저주파 톤"
                WhisperSoundCode.Hint.HIGH_TONE -> "고주파 톤"
                WhisperSoundCode.Hint.DIFFUSE -> "광대역 성분"
                WhisperSoundCode.Hint.TRANSIENT -> "순간 성분"
                WhisperSoundCode.Hint.SILENT -> "디지털 무음"
                else -> null
            }
            if (noise != null) {
                append("\n잡음 가능성 · "); append(noise); append(" (음성 판정이나 삭제 기준은 아니에요.)")
            }
            val shortlist = view.shortlist
            if (shortlist != null) {
                append("\n정렬된 음향 모음 후보 ("); append(shortlist.startMs); append("–"); append(shortlist.endMs); append("ms): ")
                append(shortlist.candidates.joinToString(" / "))
                append(" · 검토 전용")
            } else append("\n음향 자모 후보 없음 (정렬된 측정값 없음)")
            val retry = view.retryText
            if (retry != null) {
                append("\n재인식 후보 (미확정): "); append(retry.take(240))
                if (retry.length > 240) append("…")
            }
            val alt = view.altText
            if (alt != null) {
                append("\n라이브 원문 (미확정): "); append(alt.take(240))
                if (alt.length > 240) append("…")
            }
        }
    }
}
