package kr.kivilab.appbot.ui

import java.security.MessageDigest

/**
 * Fixed host adapter of `wkhush-decoder-abi/1` over a parsed `WK15GAL1` gallery.
 *
 * Pure wkhush tokens only: the inputs are the 15-bit Rank15 span codes (base15, bits 14..0) and an
 * optional 5-bit `"cc h vv"` ortho string. No external ASR, sentence LM, dictionary or corrector is
 * referenced here. The score is the fixed integer 1/48 unit (`dtw24 + ortho_pen_units +
 * length_pen_units`) with exact tie comparison and `(score_units ASC, label UTF-8 ASC)` order, so
 * the same gallery/config gives the same result everywhere.
 *
 * Statuses: `exact`, `tied_blank`, `approx`, `rejected_far`, `shortlist_overflow`, `no_candidate`,
 * `empty`.
 */
internal class WkhushSpanDecoder(
    val gallery: Wk15Gallery,
    val config: WkhushDecoderContract.Config = WkhushDecoderContract.Config(),
) {
    data class Candidate(
        val label: String,
        val scoreUnits: Int,
        val distanceNorm: Double?,
        val orthoPenalty: Double,
    )

    data class SpanResult(
        val status: String,
        val label: String?,
        val exact: Boolean,
        val topTied: Boolean,
        val distanceNorm: Double?,
        val orthoUsed: Boolean,
        val candidates: List<Candidate>,
    )

    data class DecodeResult(
        val text: String,
        val syllables: List<SpanResult>,
        val nDecoded: Int,
        val nBlank: Int,
        val nTied: Int,
        val nExact: Int,
    ) {
        /** The only UI form of this result: Hangul syllables, schema + text. */
        fun uiText(): String = WkhushDecoderContract.uiTextOrNull(text) ?: WkhushDecoderContract.refuse("ui_text_rejected")
    }

    private val c = WkhushDecoderContract
    private val nLabels = gallery.nLabels
    private val labelOfRef = IntArray(gallery.nRefs) { gallery.refs[it].labelId }
    private val refLen = IntArray(gallery.nRefs) { gallery.refs[it].codes.size }
    private val orthoMode: IntArray = IntArray(nLabels) { -1 }
    private val exactIndex: Map<String, IntArray>
    private val r8: Array<IntArray>
    private val r24: Array<IntArray>

    init {
        if (nLabels < 1 || gallery.nRefs < 1) c.refuse("gallery_invalid")
        for (label in gallery.labels) if (!c.isHangulSyllable(label)) c.refuse("label_invalid")

        // Exact index: sha256 over the u16le base15 code sequence -> sorted label ids.
        val exact = HashMap<String, MutableSet<Int>>()
        for (ref in gallery.refs) exact.getOrPut(sequenceSha256(ref.codes)) { sortedSetOf() }.add(ref.labelId)
        exactIndex = exact.mapValues { it.value.toIntArray() }

        // Per-label ortho mode: most frequent ortho among refs, ties by the smallest word.
        val counts = HashMap<Int, HashMap<Int, Int>>()
        for (ref in gallery.refs) {
            if (ref.ortho == c.GALLERY_ORTHO_NONE) continue
            counts.getOrPut(ref.labelId) { HashMap() }.merge(ref.ortho, 1, Int::plus)
        }
        for ((labelId, byOrtho) in counts) {
            var bestOrtho = -1
            var bestCount = -1
            for ((ortho, count) in byOrtho.entries.sortedBy { it.key }) {
                if (count > bestCount) { bestOrtho = ortho; bestCount = count }
            }
            orthoMode[labelId] = bestOrtho
        }

        val drop7 = config.codec == "drop7"
        r8 = Array(gallery.nRefs) { ref ->
            val seq = codecSequence(gallery.refs[ref].codes, drop7)
            sampled(seq, 8)
        }
        r24 = Array(gallery.nRefs) { ref ->
            val seq = codecSequence(gallery.refs[ref].codes, drop7)
            sampled(seq, 24)
        }
    }

    /** One syllable span (`codes` = base15 sequence for this span). */
    fun decodeSpan(codesIn: IntArray, orthoBits: String? = null): SpanResult {
        val maxFrames = config.maxSpanFrames
        val size = minOf(codesIn.size, maxFrames)
        if (size == 0) return SpanResult("empty", null, false, false, null, false, emptyList())
        val codes = IntArray(size) { codesIn[it] and 0x7FFF }
        val qOrtho = c.parseOrtho(orthoBits) ?: -1

        if (config.exact) {
            val hits = exactIndex[sequenceSha256(codes)]
            if (hits != null && hits.isNotEmpty()) {
                var orthoUsed = false
                val cands = ArrayList<Candidate>(hits.size)
                for (labelId in hits) {
                    var penHalf = 0
                    if (qOrtho in 0..31 && config.orthoLambdaBp > 0) {
                        val refOrtho = orthoMode[labelId]
                        if (refOrtho in 0..31) {
                            penHalf = c.orthoPenaltyHalf(qOrtho, refOrtho)
                            if (penHalf > 0) orthoUsed = true
                        }
                    }
                    val units = c.orthoPenUnits(penHalf, config.orthoLambdaBp)
                    cands.add(Candidate(gallery.labels[labelId], units, 0.0, penHalf / 2.0))
                }
                cands.sortWith { a, b -> compareCandidates(a, b) }
                val tied = cands.size > 1 && cands[0].scoreUnits == cands[1].scoreUnits
                val top = cands.take(config.topK)
                val blank = tied && config.tiePolicy == "blank"
                return SpanResult(if (blank) "tied_blank" else "exact", if (blank) null else top[0].label,
                    exact = true, topTied = tied, distanceNorm = 0.0, orthoUsed = orthoUsed, candidates = top)
            }
        }
        if (config.exactOnly) return SpanResult("no_candidate", null, false, false, null, false, emptyList())

        val seq = codecSequence(codes, config.codec == "drop7")
        val q8 = sampled(seq, 8)
        val q24 = sampled(seq, 24)

        val coarse = IntArray(nLabels) { c.DTW_INF }
        for (ref in 0 until gallery.nRefs) {
            var d = 0
            val ref8 = r8[ref]
            for (i in 0 until 8) d += Integer.bitCount(ref8[i] xor q8[i])
            val label = labelOfRef[ref]
            if (d < coarse[label]) coarse[label] = d
        }
        val kth = minOf(config.shortlist, nLabels) - 1
        val ordered = coarse.clone()
        ordered.sort()
        val cutoff = ordered[kth]
        val selected = BooleanArray(nLabels) { coarse[it] <= cutoff }
        var selectedCount = 0
        for (s in selected) if (s) selectedCount++
        if (selectedCount > config.shortlistCap) {
            return SpanResult("shortlist_overflow", null, false, false, null, false, emptyList())
        }

        val fine = IntArray(nLabels) { -1 }
        val nq = codes.size
        for (ref in 0 until gallery.nRefs) {
            val label = labelOfRef[ref]
            if (!selected[label]) continue
            var d = dtw24(q24, r24[ref])
            if (config.lengthLambdaBp > 0) {
                val nr = refLen[ref]
                val denom = maxOf(1, maxOf(nq, nr)).toLong()
                val diff = Math.abs(nq - nr).toLong()
                d += c.roundHalfEvenDiv(48L * config.lengthLambdaBp * diff, 10000L * denom).toInt()
            }
            if (fine[label] < 0 || d < fine[label]) fine[label] = d
        }

        var orthoUsed = false
        val cands = ArrayList<Candidate>()
        for (labelId in 0 until nLabels) {
            val d = fine[labelId]
            if (d < 0) continue
            var penHalf = 0
            if (qOrtho in 0..31 && config.orthoLambdaBp > 0) {
                val refOrtho = orthoMode[labelId]
                if (refOrtho in 0..31) {
                    penHalf = c.orthoPenaltyHalf(qOrtho, refOrtho)
                    if (penHalf > 0) orthoUsed = true
                }
            }
            val units = d + c.orthoPenUnits(penHalf, config.orthoLambdaBp)
            cands.add(Candidate(gallery.labels[labelId], units, round6(d / 48.0), penHalf / 2.0))
        }
        if (cands.isEmpty()) return SpanResult("no_candidate", null, false, false, null, orthoUsed, emptyList())
        cands.sortWith { a, b -> compareCandidates(a, b) }
        val tied = cands.size >= 2 && cands[0].scoreUnits == cands[1].scoreUnits
        val top = cands.take(config.topK)
        val reject = config.rejectDistanceNorm
        if (reject != null && cands[0].distanceNorm!! > reject) {
            return SpanResult("rejected_far", null, false, tied, cands[0].distanceNorm, orthoUsed, top)
        }
        if (tied && config.tiePolicy == "blank") {
            return SpanResult("tied_blank", null, false, true, cands[0].distanceNorm, orthoUsed, top)
        }
        return SpanResult("approx", cands[0].label, false, tied, cands[0].distanceNorm, orthoUsed, top)
    }

    /** Token stream → syllable spans (bit 15 = 0 opens a syllable span; bit 15 = 1 is resonance). */
    fun segmentStream(
        tokens: IntArray,
        orphanPolicy: String = config.orphanPolicy,
        minOrphanFrames: Int = config.minOrphanFrames,
    ): List<IntArray> {
        if (orphanPolicy != "drop" && orphanPolicy != "span") c.refuse("bad_request")
        if (minOrphanFrames !in 1..64) c.refuse("bad_request")
        val spans = ArrayList<IntArray>()
        var current: MutableList<Int>? = null
        var orphan: MutableList<Int>? = null
        for (token in tokens) {
            val base = token and 0x7FFF
            val resonance = (token and 0x8000) != 0
            if (resonance) {
                if (current != null) current.add(base)
                else {
                    if (orphan == null) orphan = ArrayList()
                    orphan.add(base)
                }
            } else {
                current?.let { spans.add(it.toIntArray()) }
                if (orphan != null && orphanPolicy == "span" && orphan.size >= minOrphanFrames) {
                    spans.add(orphan.toIntArray())
                }
                orphan = null
                current = ArrayList<Int>().also { it.add(base) }
            }
        }
        current?.let { spans.add(it.toIntArray()) }
        if (orphan != null && orphanPolicy == "span" && orphan.size >= minOrphanFrames) {
            spans.add(orphan.toIntArray())
        }
        return spans
    }

    /** Token stream → decoded utterance (text, per-span results, counters). */
    fun decodeStream(tokens: IntArray, ortho: List<String?>? = null): DecodeResult {
        val spans = segmentStream(tokens, config.orphanPolicy, config.minOrphanFrames)
        val text = StringBuilder()
        val syllables = ArrayList<SpanResult>(spans.size)
        var nDecoded = 0
        var nBlank = 0
        var nTied = 0
        var nExact = 0
        for ((i, codes) in spans.withIndex()) {
            val o = if (ortho != null && i < ortho.size) ortho[i] else null
            val r = decodeSpan(codes, o)
            syllables.add(r)
            if (r.label != null) { text.append(r.label); nDecoded++ } else nBlank++
            if (r.topTied) nTied++
            if (r.exact) nExact++
        }
        val result = DecodeResult(text.toString(), syllables, nDecoded, nBlank, nTied, nExact)
        if (!c.isUiText(result.text)) c.refuse("decode_text_invalid")
        return result
    }

    /** Gallery first reference must decode to its own label as `exact` (host-derived probe). */
    fun hostProbe(): Boolean {
        val ref = gallery.refs[0]
        val tokens = tokensOfSpan(ref.codes)
        val ortho = if (ref.ortho == c.GALLERY_ORTHO_NONE) null else listOf(formatOrtho(ref.ortho))
        val result = decodeStream(tokens, ortho)
        val first = result.syllables.firstOrNull() ?: return false
        return result.text == gallery.labels[ref.labelId] && first.status == "exact" &&
            first.label == gallery.labels[ref.labelId]
    }

    private fun compareCandidates(a: Candidate, b: Candidate): Int = when {
        a.scoreUnits != b.scoreUnits -> a.scoreUnits.compareTo(b.scoreUnits)
        a.label == b.label -> 0
        c.candidateBefore(a.scoreUnits, a.label, b.scoreUnits, b.label) -> -1
        else -> 1
    }

    private fun codecSequence(codes: IntArray, drop7: Boolean): IntArray =
        if (!drop7) IntArray(codes.size) { codes[it] and 0x7FFF }
        else IntArray(codes.size) { drop7Base15(codes[it] and 0x7FFF) }

    /** u16le base15 sequence sha256 (the gallery `frames_sha256`). */
    private fun sequenceSha256(codes: IntArray): String {
        val bytes = ByteArray(codes.size * 2)
        for (i in codes.indices) {
            val v = codes[i] and 0x7FFF
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    companion object {
        private const val INF = 30000

        /** First token is t0 (bit 15 = 0), the rest are resonance frames (bit 15 = 1). */
        fun tokensOfSpan(codes: IntArray): IntArray {
            if (codes.isEmpty()) return IntArray(0)
            return IntArray(codes.size) { i -> tokenPack(codes[i] and 0x7FFF, i != 0) }
        }

        /** Packs base15 + resonance flag as an int16 value (negative when resonance is set). */
        fun tokenPack(base15: Int, resonance: Boolean): Int {
            val w = (base15 and 0x7FFF) or (if (resonance) 0x8000 else 0)
            return if (w >= 0x8000) w - 0x10000 else w
        }

        fun formatOrtho(ortho: Int): String = Integer.toBinaryString(ortho and 31).padStart(5, '0')

        /** `B2_drop7_rank`: drop zero band slots and left-pack the remaining 3-bit slots. */
        fun drop7Base15(code: Int): Int {
            var v = 0
            var kept = 0
            for (k in 0 until 5) {
                val slot = (code shr (12 - 3 * k)) and 7
                if (slot != 0) { v = (v shl 3) or slot; kept++ }
            }
            while (kept < 5) { v = v shl 3; kept++ }
            return v
        }

        /** Deterministic uniform sampling `round((n-1)*i/(count-1))` with round-half-even. */
        fun sampled(seq: IntArray, count: Int): IntArray {
            val n = seq.size
            if (n == 0) return IntArray(count)
            return IntArray(count) { i ->
                seq[Math.rint((n - 1).toDouble() * i / (count - 1)).toInt()]
            }
        }

        /** ±4-band symmetric weighted Hamming DTW over 24 samples (weight 48 per full path). */
        fun dtw24(q: IntArray, ref: IntArray): Int {
            require(q.size == 24 && ref.size == 24)
            var prev = IntArray(25) { INF }
            var cur = IntArray(25) { INF }
            prev[0] = 0
            for (i in 1..24) {
                cur.fill(INF)
                for (j in maxOf(1, i - 4)..minOf(24, i + 4)) {
                    val cost = Integer.bitCount(q[i - 1] xor ref[j - 1])
                    cur[j] = if (i == 1 && j == 1) 2 * cost else
                        minOf(prev[j - 1] + 2 * cost, prev[j] + cost, cur[j - 1] + cost)
                }
                val tmp = prev; prev = cur; cur = tmp
            }
            return prev[24]
        }

        private fun round6(v: Double): Double = Math.round(v * 1_000_000.0) / 1_000_000.0

        private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append("0123456789abcdef"[v shr 4])
                append("0123456789abcdef"[v and 0xF])
            }
        }
    }
}
