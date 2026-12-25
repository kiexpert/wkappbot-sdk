package kr.kivilab.appbot.ui

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class WhisperNoiseHintIntegrationTest {
    private val low=RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.3f,.4f))
    private val high=RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.9f))
    private fun probe(e:RetryDecoderEvidence?)=OfflineWhisperSession.LexicalProbe("original review",e)
    private fun key(n:Long)=DeferredRecognitionQueue.Key("capture",n,n+10)
    private fun tone(hz:Double)=ShortArray(16000){(6000*sin(2*PI*hz*it/16000)).roundToInt().toShort()}

    @Test fun exactLowConfidenceArchivedRowGetsOnlyAdvisoryEnumAndUnchangedPcm() {
        val store=WhisperReviewStore()
        store.armNext();val capture=store.begin{true}!!
        DeferredReviewCanary(true,{true},.55,review=capture,retainRetryPcm=false).use { canary ->
            val pcm=tone(125.0);val original=pcm.copyOf()
            assertFalse(canary.admit(key(0),pcm,pcm.size,probe(low)))
            assertArrayEquals(original,pcm)
            val view=store.snapshot().single()
            assertEquals(key(0),view.key);assertTrue(view.uncertain)
            assertEquals(WhisperSoundCode.Hint.LOW_TONE,view.noiseHint)
            assertNull(view.retryText);assertNull(view.shortlist);assertTrue(canary.descriptors().isEmpty())
            assertTrue("잡음 가능성" in WhisperReviewPresentation.details(view))
            assertTrue("삭제 기준은 아니에요" in WhisperReviewPresentation.details(view))
            assertFalse("재인식 결과 없음" in WhisperReviewPresentation.details(view))
            val other=tone(7750.0)
            canary.admit(key(0),other,other.size,probe(low))
            assertEquals(view,store.snapshot().single())
            assertNull(WhisperReviewStore.forUneditedRow(store.snapshot(),"capture",1L,10L,0L))
            assertNull(WhisperReviewStore.forUneditedRow(store.snapshot(),"capture",0L,10L,1L))
            canary.clearRoute();assertTrue(store.snapshot().isEmpty())
        }
    }

    @Test fun highMissingDeniedAndNoOwnerReviewNeverCreateHint() {
        val pcm=tone(7750.0)
        val store=WhisperReviewStore();store.armNext();val c=store.begin{true}!!
        DeferredReviewCanary(true,{true},.55,review=c,retainRetryPcm=false).use { canary ->
            canary.admit(key(0),pcm,pcm.size,probe(high))
            canary.admit(key(1),pcm,pcm.size,probe(null))
            assertTrue(store.snapshot().all{it.noiseHint==null && !it.uncertain})
            c.showNoiseHint(key(0),WhisperSoundCode.Hint.HIGH_TONE)
            assertNull(store.snapshot().first().noiseHint)
        }
        val denied=WhisperReviewStore();denied.armNext();val d=denied.begin{true}!!
        DeferredReviewCanary(false,{true},.55,review=d,retainRetryPcm=false).use {
            assertFalse(it.admit(key(0),pcm,pcm.size,probe(low)))
            assertTrue(denied.snapshot().isEmpty())
        }
        DeferredReviewCanary(true,{true},.55,review=null,retainRetryPcm=false).use {
            assertFalse(it.admit(key(0),pcm,pcm.size,probe(low)))
            assertTrue(it.descriptors().isEmpty())
        }
    }

    @Test fun fallingBehindSkipsExpensiveHintButKeepsMeasuredReview() {
        val store=WhisperReviewStore()
        val c=store.beginAuthorizedDefault { true }!!
        DeferredReviewCanary(true,{true},.55,review=c,retainRetryPcm=false).use { canary ->
            val pcm=tone(125.0)
            canary.admit(key(0),pcm,pcm.size,probe(low),allowAcousticHint=false)
            val row=store.snapshot().single()
            assertTrue(row.uncertain); assertNull(row.noiseHint); assertNotNull(row.meanTokenP)
        }
    }

    @Test fun optionalPressureDuringPassKeepsMeasuredReviewAndStopsEarly() {
        val store=WhisperReviewStore(); val c=store.beginAuthorizedDefault { true }!!
        val pcm=tone(125.0); val original=pcm.copyOf()
        var checks=0
        DeferredReviewCanary(true,{true},.55,review=c,retainRetryPcm=false).use { canary ->
            assertFalse(canary.admit(key(0),pcm,pcm.size,probe(low),
                optionalCurrent={++checks < 8}))
            val row=store.snapshot().single()
            assertTrue(row.uncertain); assertNotNull(row.meanTokenP); assertNull(row.noiseHint)
            assertEquals(8,checks); assertArrayEquals(original,pcm); assertTrue(canary.descriptors().isEmpty())
            // A new endpoint may proceed once pressure recovers; do not revive
            // the aborted hint or replay the first observation.
            canary.admit(key(1),pcm,pcm.size,probe(low),optionalCurrent={true})
            assertNull(store.snapshot().first().noiseHint)
            assertEquals(WhisperSoundCode.Hint.LOW_TONE,store.snapshot().last().noiseHint)
        }
    }

    @Test fun optionalRouteRevocationAfterComputationPreventsLateHint() {
        val store=WhisperReviewStore(); val c=store.beginAuthorizedDefault { true }!!
        var routeCurrent=true
        val pcm=tone(125.0); val original=pcm.copyOf()
        DeferredReviewCanary(true,{true},.55,review=c,retainRetryPcm=false,
            measureAcoustic={_, work ->
                work().also { routeCurrent=false }
            }).use { canary ->
            canary.admit(key(0),pcm,pcm.size,probe(low),optionalCurrent={routeCurrent})
            val row=store.snapshot().single()
            assertTrue(row.uncertain); assertNull(row.noiseHint); assertNotNull(row.meanTokenP)
            assertArrayEquals(original,pcm)
            canary.clearRoute(); assertTrue(store.snapshot().isEmpty())
        }
    }

    @Test fun cancellationDuringSpectralPassDoesNotPublishOrMutatePcm() {
        val store=WhisperReviewStore();store.armNext()
        val c=store.begin{true}!!
        var calls=0
        val pcm=tone(125.0);val original=pcm.copyOf()
        DeferredReviewCanary(true,{++calls<10},.55,review=c,retainRetryPcm=false).use {
            assertFalse(it.admit(key(0),pcm,pcm.size,probe(low)))
            assertTrue(calls>=10)
            assertArrayEquals(original,pcm)
            assertTrue(store.snapshot().isEmpty())
        }
    }

    @Test fun singleAnonymousAdvisoryLineCountsOnlyDistinctUncertainRowsWithHints() {
        val store = WhisperReviewStore()
        var live = true
        val capture = store.beginAuthorizedDefault { live }!!
        for (n in 0L..3L) assertTrue(capture.recordArchived(key(n), low, .55))
        assertTrue(capture.recordArchived(key(4), high, .55))
        capture.showNoiseHint(key(0), WhisperSoundCode.Hint.LOW_TONE)
        capture.showNoiseHint(key(1), WhisperSoundCode.Hint.DIFFUSE)
        capture.showNoiseHint(key(2), WhisperSoundCode.Hint.NONE)
        capture.showNoiseHint(key(4), WhisperSoundCode.Hint.HIGH_TONE)
        val snapshot = store.snapshot()
        val matched = snapshot.mapNotNull {
            // Exact visible unchanged rows only; row 1 was corrected, row 4
            // is high-confidence. No old/stale evidence should classify either.
            WhisperReviewStore.forUneditedRow(snapshot, it.key.session, it.key.sequence,
                it.key.spokenAt, if (it.key.sequence == 1L) 1L else 0L)
        }
        val summary = WhisperReviewPresentation.noiseSummary(matched + matched.first())
        assertEquals("잡음 가능성 1건 (원문 유지)", summary)
        assertEquals("잡음 가능성 2건 (원문 유지)", WhisperReviewPresentation.noiseSummary(snapshot))
        assertNull(WhisperReviewPresentation.noiseSummary(matched.filter { it.key.sequence != 0L }))
        val candidateKeys = WhisperReviewPresentation.noiseCandidateKeys(matched)
        assertEquals(setOf(key(0)), candidateKeys)
        val visible = listOf(key(0), key(1), key(2), key(3), key(4), key(5))
        // Default expanded, deliberate fold of only exact keys. Other/new
        // speech and corrected rows remain, and expand restores exact order.
        assertEquals(visible, WhisperReviewPresentation.afterOwnerFold(visible, candidateKeys, false) { it })
        assertEquals(visible.drop(1), WhisperReviewPresentation.afterOwnerFold(visible, candidateKeys, true) { it })
        assertEquals(visible, WhisperReviewPresentation.afterOwnerFold(visible, candidateKeys, true) {
            it.takeUnless { it == key(0) } // exact key absent on a corrected record
        })
        assertEquals(visible, WhisperReviewPresentation.afterOwnerFold(visible, emptySet(), true) { it })
        assertEquals(5, store.snapshot().size) // no filtering or transcript mutation
        assertTrue(snapshot.first().uncertain)
        assertNull(snapshot.first().retryText)
        live = false
        assertNull(WhisperReviewPresentation.noiseSummary(store.snapshot()))
    }


    @Test fun automaticFoldOnlyExactDigitalSilenceNeverWeakOrUncertainSpeech() {
        val store = WhisperReviewStore()
        val capture = store.beginAuthorizedDefault { true }!!
        for (n in 0L..4L) assertTrue(capture.recordArchived(key(n), low, .55))
        val silent = checkNotNull(WhisperSoundCode.hint(ShortArray(673), 673))
        assertEquals(WhisperSoundCode.Hint.SILENT, silent)
        capture.showNoiseHint(key(0), silent)
        capture.showNoiseHint(key(1), WhisperSoundCode.Hint.DIFFUSE)
        capture.showNoiseHint(key(2), WhisperSoundCode.Hint.LOW_TONE)
        capture.showNoiseHint(key(3), WhisperSoundCode.Hint.TRANSIENT)
        val matched = store.snapshot()
        val visible = (0L..5L).map(::key)
        val auto = WhisperReviewPresentation.hiddenNoiseKeys(matched, WhisperReviewPresentation.FoldMode.AUTO)
        assertEquals(setOf(key(0)), auto)
        assertEquals(visible.drop(1), WhisperReviewPresentation.afterOwnerFold(visible, auto, true) { it })
        assertEquals(visible, WhisperReviewPresentation.afterOwnerFold(visible, auto, true) {
            it.takeUnless { it == key(0) } // owner corrected, exact unedited identity absent
        })
        val expand = WhisperReviewPresentation.hiddenNoiseKeys(matched, WhisperReviewPresentation.FoldMode.EXPANDED)
        assertEquals(visible, WhisperReviewPresentation.afterOwnerFold(visible, expand, true) { it })
        assertEquals("디지털 무음 1건 · 잡음 가능성 3건 (원문 유지)",
            WhisperReviewPresentation.noiseSummary(matched))
        assertEquals(5, store.snapshot().size)
        capture.close()
        assertTrue(WhisperReviewPresentation.hiddenNoiseKeys(store.snapshot(), WhisperReviewPresentation.FoldMode.AUTO).isEmpty())
    }

    @Test fun noiseHintCannotDropOrPromoteAnAudioBackedReviewSentence() {
        val writes = mutableListOf<Pair<String, Boolean>>()
        val results = OfflineDictationResults(sink = { _, _, _, text, imeEligible ->
            writes += text to imeEligible
            OfflineDictationResults.Write.INSERTED
        }, nowMillis = { 12L })
        val session = results.startAuthorizedSession()!!
        val route = results.openRoute(session)!!
        val utterance = results.beginUtterance(route)!!
        val identity = results.retryIdentity(utterance)!!
        val original = "이번 정류장은 다음 정류장입니다"
        assertEquals(OfflineDictationResults.Outcome.ARCHIVED, results.submitFinal(utterance, 1, original,
            OfflineDictationResults.Evidence.CONFIRMED_REVIEW))
        val store = WhisperReviewStore()
        val capture = store.beginAuthorizedDefault { true }!!
        assertTrue(capture.recordArchived(identity, low, .55))
        capture.showNoiseHint(identity, WhisperSoundCode.Hint.LOW_TONE)
        assertNotNull(WhisperReviewPresentation.noiseSummary(store.snapshot()))
        assertEquals(listOf(original to false), writes)
        capture.close()
        assertNull(WhisperReviewPresentation.noiseSummary(store.snapshot()))
        assertEquals(listOf(original to false), writes)
        assertTrue(results.stop(session))
    }

}
