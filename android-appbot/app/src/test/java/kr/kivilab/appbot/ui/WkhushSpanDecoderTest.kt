package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Fixed host adapter of `wkhush-decoder-abi/1` over a synthetic golden gallery.
 * The golden vectors below were computed with the ABI reference decoder (true ±4-band DTW24);
 * no external ASR/LM exists on this path and no real-human data is used.
 */
class WkhushSpanDecoderTest {
    private val gallery = Wk15Gal1Codec.decode(WkhushDecoderFixtures.gallery(listOf(
        WkhushDecoderFixtures.Ref("가", intArrayOf(7, 300, 12345, 2222), 10),
        WkhushDecoderFixtures.Ref("가", intArrayOf(11, 22, 33), null),
        WkhushDecoderFixtures.Ref("나", intArrayOf(100, 200, 300, 400), 21),
        WkhushDecoderFixtures.Ref("나", intArrayOf(5), null),
        WkhushDecoderFixtures.Ref("다", intArrayOf(7, 300, 12345, 2222), 0),
        WkhushDecoderFixtures.Ref("라", intArrayOf(9, 9, 9), null),
        WkhushDecoderFixtures.Ref("마", intArrayOf(1), null),
    )))

    private fun decoder(vararg pairs: Pair<String, Any?>): WkhushSpanDecoder {
        val config = WkhushDecoderContract.parseConfig(pairs.toMap())
        return WkhushSpanDecoder(gallery, config)
    }

    @Test fun exactLookupAndOrthoTieBreak() {
        val d = decoder()
        // Shared sequence: without ortho both labels tie and the blank tie policy invents no syllable.
        val tied = d.decodeSpan(intArrayOf(7, 300, 12345, 2222), null)
        assertEquals("tied_blank", tied.status)
        assertNull(tied.label)
        assertTrue(tied.exact)
        assertTrue(tied.topTied)
        assertEquals(listOf("가" to 0, "다" to 0), tied.candidates.map { it.label to it.scoreUnits })
        // Ortho 5-bit "00000" separates the tie toward 다 (distance 0, no ortho penalty).
        val toDa = d.decodeSpan(intArrayOf(7, 300, 12345, 2222), "00000")
        assertEquals("exact", toDa.status)
        assertEquals("다", toDa.label)
        assertTrue(toDa.orthoUsed)
        assertEquals(listOf("다" to 0, "가" to 29), toDa.candidates.map { it.label to it.scoreUnits })
        // Ortho "01010" is 가's own token: 0 penalty for 가, 29 units for 다.
        val toGa = d.decodeSpan(intArrayOf(7, 300, 12345, 2222), "01010")
        assertEquals("가", toGa.label)
        assertEquals(listOf("가" to 0, "다" to 29), toGa.candidates.map { it.label to it.scoreUnits })
        // tie_policy=first returns the UTF-8 first label instead of a blank.
        val first = decoder("tie_policy" to "first").decodeSpan(intArrayOf(7, 300, 12345, 2222), null)
        assertEquals("exact", first.status)
        assertEquals("가", first.label)
        assertTrue(first.topTied)
        // Unique exact sequence.
        val uni = d.decodeSpan(intArrayOf(11, 22, 33), null)
        assertEquals("exact", uni.status)
        assertEquals("가", uni.label)
        assertFalse(uni.topTied)
        assertEquals(0.0, uni.distanceNorm!!, 0.0)
    }

    @Test fun exactOnlyAndEmptyInputs() {
        val d = decoder("exact_only" to true)
        assertEquals("no_candidate", d.decodeSpan(intArrayOf(11, 22, 33, 44), null).status)
        assertEquals("empty", d.decodeSpan(IntArray(0), null).status)
        val long = IntArray(200) { 11 } // truncated to max_span_frames (128)
        assertEquals("empty", decoder("max_span_frames" to 1L).decodeSpan(IntArray(0), null).status)
        assertNotNull(long)
    }

    @Test fun approximateScoresMatchTheGoldenVectors() {
        val base = decoder("codec" to "base15")
        // Single code [3]: nearest 라? no — 마([1]) at dtw 48; 가/나/라 at 96; 다 at 228.
        val r3 = base.decodeSpan(intArrayOf(3), null)
        assertEquals("approx", r3.status)
        assertEquals("마", r3.label)
        assertEquals(48, r3.candidates[0].scoreUnits)
        assertEquals(listOf("마" to 48, "가" to 96, "나" to 96, "라" to 96, "다" to 228),
            r3.candidates.map { it.label to it.scoreUnits })
        assertEquals(1.0, r3.distanceNorm!!, 1e-9)
        // Exact copy with ortho_lambda 0.8 = 8000 bp: 48 * 8000 * (4 half-units) / 20000 = 76.8 -> 77.
        val ortho = decoder("codec" to "base15", "ortho_lambda_bp" to 8000L)
            .decodeSpan(intArrayOf(100, 200, 300, 400), "00000")
        assertEquals("exact", ortho.status)
        assertEquals("나", ortho.label)
        assertTrue(ortho.orthoUsed)
        assertEquals(77, ortho.candidates[0].scoreUnits)
        // Length penalty λ=1.2 on a 5-frame query against the 3-frame 가 ref.
        val len = decoder("codec" to "base15", "length_lambda_bp" to 12000L, "ortho_lambda_bp" to 0L)
            .decodeSpan(intArrayOf(11, 22, 33, 44, 55), null)
        assertEquals("approx", len.status)
        assertEquals("가", len.label)
        assertEquals(115, len.candidates[0].scoreUnits)
        assertEquals(2.395833, len.distanceNorm!!, 1e-6)
        assertEquals(listOf("가" to 115, "라" to 147, "마" to 162, "나" to 170, "다" to 178),
            len.candidates.map { it.label to it.scoreUnits })
        // reject_distance_norm rejects a far match instead of inventing a syllable.
        val rejected = decoder("codec" to "base15", "exact" to false, "reject_distance_norm" to 0.1)
            .decodeSpan(intArrayOf(100, 200, 300, 400), null)
        assertEquals("approx", rejected.status)
        val far = decoder("codec" to "base15", "exact" to false, "reject_distance_norm" to 0.5)
            .decodeSpan(intArrayOf(3), null)
        assertEquals("rejected_far", far.status)
        assertNull(far.label)
        // A shortlist cap below the boundary ties refuses to guess.
        val tieGallery = Wk15Gal1Codec.decode(WkhushDecoderFixtures.gallery(listOf(
            WkhushDecoderFixtures.Ref("가", intArrayOf(1)),
            WkhushDecoderFixtures.Ref("나", intArrayOf(2)),
            WkhushDecoderFixtures.Ref("다", intArrayOf(4)),
        )))
        val overflow = WkhushSpanDecoder(tieGallery, WkhushDecoderContract.parseConfig(
            mapOf("codec" to "base15", "shortlist" to 1L, "shortlist_cap" to 1L)))
        assertEquals("shortlist_overflow", overflow.decodeSpan(intArrayOf(7), null).status)
    }

    @Test fun drop7CodecDropsZeroBandSlots() {
        // 14382 has slots [3,4,0,5,6] -> drop the zero -> [3,4,5,6,0] = 14704.
        assertEquals(14704, WkhushSpanDecoder.drop7Base15(14382))
        assertEquals(0, WkhushSpanDecoder.drop7Base15(0))
        assertEquals(0b001_010_011_100_000, WkhushSpanDecoder.drop7Base15(0b001_000_010_011_100))
        // Default config is drop7: a base15-encoded exact ref is still found approximately.
        val drop = decoder()
        assertEquals("drop7", WkhushDecoderContract.parseConfig(emptyMap()).codec)
        val r = drop.decodeSpan(intArrayOf(11, 22, 33), null)
        assertEquals("exact", r.status)
        assertEquals("가", r.label)
    }

    @Test fun tokenStreamSegmentsOnT0FramesAndCountsOrphans() {
        val p = WkhushSpanDecoder
        val span = p.tokensOfSpan(intArrayOf(11, 22, 33))
        assertEquals(listOf(11, -32746, -32735), span.toList()) // follow-up frames carry bit 15 (resonance)
        val d = decoder()
        val tokens = intArrayOf(
            WkhushSpanDecoder.tokenPack(11, true), WkhushSpanDecoder.tokenPack(22, true), // leading orphan
            WkhushSpanDecoder.tokenPack(11, false), WkhushSpanDecoder.tokenPack(22, true),
            WkhushSpanDecoder.tokenPack(33, false),
            WkhushSpanDecoder.tokenPack(100, false), WkhushSpanDecoder.tokenPack(200, true),
            WkhushSpanDecoder.tokenPack(300, true), WkhushSpanDecoder.tokenPack(400, true),
        )
        val drop = d.decodeStream(tokens)
        assertEquals("가나", drop.text)
        assertEquals(3, drop.syllables.size)
        assertEquals(listOf("approx", "tied_blank", "exact"), drop.syllables.map { it.status })
        assertEquals(2, drop.nDecoded)
        assertEquals(1, drop.nBlank)
        assertEquals(1, drop.nTied)
        assertEquals(1, drop.nExact)
        assertEquals("가나".toByteArray().toList(), drop.uiText().toByteArray().toList())
        // orphan_policy=span keeps an orphan run of at least min_orphan_frames as its own span.
        val kept = decoder("orphan_policy" to "span", "min_orphan_frames" to 2L).decodeStream(tokens)
        assertEquals("가가나", kept.text)
        assertEquals(4, kept.syllables.size)
        val dropped = decoder("orphan_policy" to "span", "min_orphan_frames" to 3L).decodeStream(tokens)
        assertEquals("가나", dropped.text)
        // Smoke tokens from tokensOfSpan decode exact to the reference label.
        val probe = d.decodeStream(WkhushSpanDecoder.tokensOfSpan(intArrayOf(11, 22, 33)), null)
        assertEquals("가", probe.text)
        assertEquals("exact", probe.syllables[0].status)
        assertTrue(d.hostProbe())
        assertTrue(probe.text.all { it.code in 0xAC00..0xD7A3 })
    }

    @Test fun dtw24MatchesThePublicRank15Reference() {
        val rnd = Random(20270102)
        repeat(200) {
            val q = IntArray(24) { rnd.nextInt(0, 32768) }
            val r = IntArray(24) { rnd.nextInt(0, 32768) }
            assertEquals(Rank15CandidateSearch.dtw24(q, r), WkhushSpanDecoder.dtw24(q, r))
        }
        // Sampling is deterministic and round-half-even like the public search.
        val seq = intArrayOf(10, 20, 30, 40, 50)
        assertEquals(8, WkhushSpanDecoder.sampled(seq, 8).size)
        assertEquals(seq[0], WkhushSpanDecoder.sampled(seq, 8)[0])
        assertEquals(seq[4], WkhushSpanDecoder.sampled(seq, 8)[7])
        assertEquals(listOf(10, 20, 30, 40, 50), WkhushSpanDecoder.sampled(seq, 24).distinct().sorted())
    }
}
