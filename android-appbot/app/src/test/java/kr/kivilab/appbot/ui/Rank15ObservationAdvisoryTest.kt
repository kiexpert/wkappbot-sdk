package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class Rank15ObservationAdvisoryTest {
    private fun assetPath(name: String): Path = listOf("src/main/assets", "app/src/main/assets", "android-appbot/app/src/main/assets")
        .map { Path.of(it).resolve(name) }.first { Files.isRegularFile(it) }
    private fun bytes(name: String): ByteArray = listOf("src/main/assets", "app/src/main/assets", "android-appbot/app/src/main/assets")
        .map { File(it, name) }.first { it.isFile }.readBytes()
    private fun bank() = requireNotNull(
        Rank15PublicCandidateBundle.load(ByteArrayInputStream(bytes(Rank15PublicCandidateBundle.ASSET_PATH))))
    private fun archive() = requireNotNull(
        Rank15ObservationArchive.load(ByteArrayInputStream(bytes(Rank15ObservationArchive.ASSET_PATH)), bank()))
    private fun seq(a: Rank15ObservationArchive, row: Rank15ObservationArchive.Row) = requireNotNull(a.sequence(row))

    /** A syntactically valid RetrySoundCode sequence that is absent from the archive. */
    private fun unknownSequence(a: Rank15ObservationArchive): IntArray {
        for (code in 1..32767) {
            if ((0..12 step 3).map { (code shr it) and 7 }.toSet().size != 5) continue
            val candidate = intArrayOf(code)
            if (a.reviewExact(candidate).isEmpty() && a.reviewHumanExact(candidate).isEmpty()) return candidate
        }
        error("no unused valid code found")
    }

    private fun uniqueReference(a: Rank15ObservationArchive) = a.observations().first {
        it.source == Rank15ObservationArchive.SOURCE_SYNTHETIC &&
            it.role == Rank15ObservationArchive.Role.REFERENCE &&
            a.reviewExact(seq(a, it)).size == 1
    }
    private fun ambiguousKey(a: Rank15ObservationArchive) = a.observations().first {
        a.reviewExact(seq(a, it)).size > 1
    }
    private fun humanGallery(a: Rank15ObservationArchive) = a.observations().first {
        it.source == Rank15ObservationArchive.SOURCE_PUBLIC_HUMAN &&
            it.role == Rank15ObservationArchive.Role.GALLERY &&
            a.reviewHumanExact(seq(a, it)).size == 1
    }
    private fun humanDiagnostic(a: Rank15ObservationArchive) = a.observations().first {
        it.source == Rank15ObservationArchive.SOURCE_PUBLIC_HUMAN &&
            it.role == Rank15ObservationArchive.Role.DIAGNOSTIC
    }

    @Test fun unmatchedAndInvalidNeverChangeTheBaselineInstance() {
        val a = archive(); val bank = bank()
        val baseline = listOf(Rank15ObservationAdvisory.Candidate('가', -1.0), Rank15ObservationAdvisory.Candidate('나', -2.0))
        // No exact observation for an unknown sequence: zero impact, same list instance.
        val unknown = Rank15ObservationAdvisory.rerank(a, unknownSequence(a), baseline)
        assertEquals(Rank15ObservationAdvisory.Outcome.NO_OBSERVATION, unknown.outcome)
        assertSame(baseline, unknown.candidates); assertNull(unknown.suggestion); assertFalse(unknown.applied)
        // Observation matched a label that is not one of the baseline candidates: no new label.
        val row = uniqueReference(a); val s = seq(a, row); val observed = a.reviewExact(s).single()
        val other = if (observed == '가') '나' else '가'
        val noMatchBase = listOf(Rank15ObservationAdvisory.Candidate(other, -1.0), Rank15ObservationAdvisory.Candidate('다', -2.0))
        val noMatch = Rank15ObservationAdvisory.rerank(a, s, noMatchBase)
        assertEquals(Rank15ObservationAdvisory.Outcome.CANDIDATE_UNMATCHED, noMatch.outcome)
        assertSame(noMatchBase, noMatch.candidates); assertFalse(noMatch.applied)
        assertEquals(observed, noMatch.suggestion!!.label)
        // Ambiguous exact key (44 cross-label keys): never reorders.
        val amb = seq(a, ambiguousKey(a))
        val ambBase = a.reviewExact(amb).mapIndexed { i, c -> Rank15ObservationAdvisory.Candidate(c, -i.toDouble()) }
        val ambiguous = Rank15ObservationAdvisory.rerank(a, amb, ambBase)
        assertEquals(Rank15ObservationAdvisory.Outcome.AMBIGUOUS_OBSERVATION, ambiguous.outcome)
        assertSame(ambBase, ambiguous.candidates); assertNull(ambiguous.suggestion)
        // Invalid baselines are returned unchanged.
        val bad = listOf(
            emptyList(),
            listOf(Rank15ObservationAdvisory.Candidate('가', Double.NaN)),
            listOf(Rank15ObservationAdvisory.Candidate('가', -1.0), Rank15ObservationAdvisory.Candidate('가', -2.0)),
            listOf(Rank15ObservationAdvisory.Candidate('가', -3.0), Rank15ObservationAdvisory.Candidate('나', -1.0)),
        )
        for (b in bad) {
            val d = Rank15ObservationAdvisory.rerank(a, s, b)
            assertEquals(Rank15ObservationAdvisory.Outcome.INVALID_BASELINE, d.outcome)
            assertSame(b, d.candidates); assertFalse(d.applied)
        }
        assertTrue(bank.labelCount > 0)
    }

    @Test fun existingHigherScoreIsNeverOverwritten() {
        val a = archive(); val row = uniqueReference(a); val s = seq(a, row)
        val observed = a.reviewExact(s).single(); val other = if (observed == '가') '나' else '가'
        // Existing top prediction has a strictly higher score than the observation evidence (0.0).
        val higher = listOf(Rank15ObservationAdvisory.Candidate(other, 0.25),
            Rank15ObservationAdvisory.Candidate(observed, 0.1))
        val higherCopy = higher.toList()
        val d1 = Rank15ObservationAdvisory.rerank(a, s, higher)
        assertEquals(Rank15ObservationAdvisory.Outcome.BASELINE_HIGHER, d1.outcome)
        assertSame(higher, d1.candidates); assertFalse(d1.applied); assertEquals(higherCopy, higher)
        // Existing top candidate is already an exact match (distance 0 -> score 0.0), observed lower.
        val perfect = listOf(Rank15ObservationAdvisory.Candidate(other, 0.0),
            Rank15ObservationAdvisory.Candidate(observed, -3.0))
        val d2 = Rank15ObservationAdvisory.rerank(a, s, perfect)
        assertEquals(Rank15ObservationAdvisory.Outcome.BASELINE_HIGHER, d2.outcome)
        assertSame(perfect, d2.candidates); assertFalse(d2.applied)
        // Exact tie at the evidence score: only the tie is broken; scores are unchanged.
        val tied = listOf(Rank15ObservationAdvisory.Candidate(other, 0.0),
            Rank15ObservationAdvisory.Candidate(observed, 0.0))
        val d3 = Rank15ObservationAdvisory.rerank(a, s, tied)
        assertEquals(Rank15ObservationAdvisory.Outcome.APPLIED_REFERENCE_TIE_BREAK, d3.outcome)
        assertEquals(listOf(observed, other), d3.candidates.map { it.label })
        assertEquals(listOf(0.0, 0.0), d3.candidates.map { it.score })
        assertEquals(listOf(other, observed), tied.map { it.label })
        // Observed label already first at the evidence score: no change.
        val first = listOf(Rank15ObservationAdvisory.Candidate(observed, 0.0),
            Rank15ObservationAdvisory.Candidate(other, -1.0))
        val d4 = Rank15ObservationAdvisory.rerank(a, s, first)
        assertEquals(Rank15ObservationAdvisory.Outcome.ALREADY_FIRST, d4.outcome)
        assertSame(first, d4.candidates); assertFalse(d4.applied)
    }

    @Test fun advisoryPromotionOnlyRaisesTheMatchedScoreAndKeepsEveryLabel() {
        val a = archive(); val row = uniqueReference(a); val s = seq(a, row)
        val observed = a.reviewExact(s).single()
        val extras = listOf('가', '나', '다').filter { it != observed }
        val baseline = listOf(Rank15ObservationAdvisory.Candidate(extras[0], -1.0),
            Rank15ObservationAdvisory.Candidate(observed, -3.0),
            Rank15ObservationAdvisory.Candidate(extras[1], -4.0))
        val before = baseline.toList()
        val d = Rank15ObservationAdvisory.rerank(a, s, baseline)
        assertEquals(Rank15ObservationAdvisory.Outcome.APPLIED_REFERENCE_PROMOTION, d.outcome)
        assertTrue(d.applied)
        assertEquals(observed, d.candidates.first().label)
        assertEquals(Rank15ObservationAdvisory.REFERENCE_EVIDENCE_SCORE, d.candidates.first().score, 0.0)
        assertEquals(setOf(extras[0], observed, extras[1]), d.candidates.map { it.label }.toSet())
        assertEquals(3, d.candidates.size)
        // Every other candidate keeps its existing score; nothing is lowered or dropped.
        assertEquals(-1.0, d.candidates.single { it.label == extras[0] }.score, 0.0)
        assertEquals(-4.0, d.candidates.single { it.label == extras[1] }.score, 0.0)
        assertEquals(before, baseline)
        assertEquals(Rank15ObservationAdvisory.Basis.SYNTHETIC_REFERENCE, d.suggestion!!.basis)
        assertEquals(observed, d.suggestion!!.label)
        // Top candidate is the observed label itself with a lower score: its score is raised.
        val topLower = listOf(Rank15ObservationAdvisory.Candidate(observed, -2.0),
            Rank15ObservationAdvisory.Candidate(extras[0], -4.0))
        val raised = Rank15ObservationAdvisory.rerank(a, s, topLower)
        assertEquals(Rank15ObservationAdvisory.Outcome.APPLIED_REFERENCE_PROMOTION, raised.outcome)
        assertEquals(listOf(observed, extras[0]), raised.candidates.map { it.label })
        assertEquals(listOf(0.0, -4.0), raised.candidates.map { it.score })
    }

    @Test fun humanGalleryIsTieBreakOnlyAndDiagnosticsNeverParticipate() {
        val a = archive(); val row = humanGallery(a); val s = seq(a, row)
        val observed = a.reviewHumanExact(s).single()
        val other = if (observed == '가') '나' else '가'
        // Unverified filename label never changes a score: it only breaks an exact top tie.
        val tied = listOf(Rank15ObservationAdvisory.Candidate(other, -2.0),
            Rank15ObservationAdvisory.Candidate(observed, -2.0))
        val d = Rank15ObservationAdvisory.rerank(a, s, tied)
        assertEquals(Rank15ObservationAdvisory.Outcome.APPLIED_HUMAN_TIE_BREAK, d.outcome)
        assertEquals(listOf(observed, other), d.candidates.map { it.label })
        assertEquals(listOf(-2.0, -2.0), d.candidates.map { it.score })
        assertEquals(Rank15ObservationAdvisory.Basis.PUBLIC_HUMAN_GALLERY, d.suggestion!!.basis)
        // Existing top has a strictly higher score: unchanged, same instance.
        val higher = listOf(Rank15ObservationAdvisory.Candidate(other, -1.0),
            Rank15ObservationAdvisory.Candidate(observed, -2.0))
        val h = Rank15ObservationAdvisory.rerank(a, s, higher)
        assertEquals(Rank15ObservationAdvisory.Outcome.BASELINE_HIGHER, h.outcome)
        assertSame(higher, h.candidates); assertFalse(h.applied)
        // Already first among tied candidates: unchanged.
        val first = listOf(Rank15ObservationAdvisory.Candidate(observed, -2.0),
            Rank15ObservationAdvisory.Candidate(other, -2.0))
        val f = Rank15ObservationAdvisory.rerank(a, s, first)
        assertEquals(Rank15ObservationAdvisory.Outcome.ALREADY_FIRST, f.outcome)
        assertSame(first, f.candidates); assertFalse(f.applied)
        // Same-recording speed diagnostics never participate, even with the label present.
        val diag = humanDiagnostic(a); val ds = seq(a, diag)
        assertTrue(a.reviewExact(ds).isEmpty()); assertTrue(a.reviewHumanExact(ds).isEmpty())
        val diagBase = listOf(Rank15ObservationAdvisory.Candidate(diag.spelling, -2.0),
            Rank15ObservationAdvisory.Candidate(other, -3.0))
        val dd = Rank15ObservationAdvisory.rerank(a, ds, diagBase)
        assertEquals(Rank15ObservationAdvisory.Outcome.NO_OBSERVATION, dd.outcome)
        assertSame(diagBase, dd.candidates); assertNull(dd.suggestion)
    }

    @Test fun archiveIsReadOnlyAndDecisionCarriesNoAcceptedText() {
        val a = archive()
        val before = listOf(a.observationCount, a.labelCount, a.codeObjectCount, a.exactReviewKeyCount, a.humanCandidateKeyCount)
        val row = uniqueReference(a); val s = seq(a, row); val observed = a.reviewExact(s).single()
        val other = if (observed == '가') '나' else '가'
        val baseline = listOf(Rank15ObservationAdvisory.Candidate(other, -1.0),
            Rank15ObservationAdvisory.Candidate(observed, -2.0))
        val d1 = Rank15ObservationAdvisory.rerank(a, s, baseline)
        val d2 = Rank15ObservationAdvisory.rerank(a, s, baseline)
        assertEquals(d1, d2)
        assertArrayEquals(s, a.sequence(row)!!)
        assertEquals(before, listOf(a.observationCount, a.labelCount, a.codeObjectCount, a.exactReviewKeyCount, a.humanCandidateKeyCount))
        assertFalse(Rank15ObservationAdvisory.AUTO_ACCEPT)
        val fields = Rank15ObservationAdvisory.Decision::class.java.declaredFields.map { it.name }.toSet()
        assertTrue(fields.containsAll(listOf("outcome", "candidates", "suggestion")))
        assertTrue(fields.none { it.contains("accept", true) || it.contains("text", true) })
        val suggestionFields = Rank15ObservationAdvisory.Suggestion::class.java.declaredFields.map { it.name }.toSet()
        assertTrue(suggestionFields.containsAll(listOf("label", "basis")))
        assertTrue(suggestionFields.none { it.contains("accept", true) || it.contains("text", true) })
    }

    @Test fun bundledEngineLoadsWk15obs1ArchiveWithoutChangingBaselineReview() {
        val bankPath = assetPath(Rank15PublicCandidateBundle.ASSET_PATH)
        val obsPath = assetPath(Rank15ObservationArchive.ASSET_PATH)
        val pcm = ShortArray(5600) { i -> if (i < 1600) 0 else (if (i % 20 < 10) 2400 else -2400).toShort() }
        val original = pcm.copyOf()
        // Exactly the wiring OwnerOfflineDictation uses: bank asset + WK15OBS1 asset streams.
        Rank15AdvisoryContract.BundledEngine.open(
            { Files.newInputStream(bankPath) }, { Files.newInputStream(obsPath) }).use { wired ->
            assertNotNull(wired)
            val withArchive = checkNotNull(wired!!.review(pcm, pcm.size, 1600))
            assertNotNull(withArchive.observation)
            assertNotNull(withArchive.observation!!.relative)
            assertEquals(Rank15ObservationAdvisory.Outcome.NO_OBSERVATION, withArchive.observation!!.legacy.outcome)
            assertFalse(withArchive.observation!!.legacy.applied)
            // The existing review evidence is untouched by the advisory.
            Rank15AdvisoryContract.BundledEngine.open({ Files.newInputStream(bankPath) }).use { plain ->
                val withoutArchive = checkNotNull(plain!!.review(pcm, pcm.size, 1600))
                assertNull(withoutArchive.observation)
                assertEquals(withoutArchive.legacy, withArchive.legacy)
                assertEquals(withoutArchive.relative, withArchive.relative)
                assertEquals(withoutArchive.uniqueFirstAgreement, withArchive.uniqueFirstAgreement)
            }
            // The legacy-only review still carries a legacy observation decision.
            val legacyOnly = checkNotNull(wired.review(pcm, pcm.size, null))
            assertNotNull(legacyOnly.observation)
            assertNull(legacyOnly.observation!!.relative)
            assertArrayEquals(original, pcm)
        }
        pcm.fill(0); original.fill(0)
        // A tampered/absent archive fails open to the unchanged candidate review (zero impact).
        Rank15AdvisoryContract.BundledEngine.open(
            { Files.newInputStream(bankPath) }, { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }).use { broken ->
            assertNotNull(broken)
            val review = checkNotNull(broken!!.review(pcm, pcm.size, 1600))
            assertNull(review.observation)
        }
    }
}
