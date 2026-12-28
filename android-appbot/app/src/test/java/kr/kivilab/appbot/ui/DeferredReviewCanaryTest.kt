package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DeferredReviewCanaryTest {
    private class Graph(optIn: Boolean = true, limit: Int = 6400, private val ttl: Long = 1000, retain: Boolean = true) : AutoCloseable {
        data class Row(val key: DeferredRecognitionQueue.Key, val text: String, val eligible: Boolean)
        var authorized = true
        var device: Int? = 7
        var now = 100L
        var next = OfflineDictationResults.Write.INSERTED
        val rows = mutableListOf<Row>()
        val results = OfflineDictationResults({ s,q,t,text,ime ->
            if (next == OfflineDictationResults.Write.INSERTED) rows += Row(DeferredRecognitionQueue.Key(s,q,t),text,ime)
            next
        }, { now })
        val lifecycle = DictationCaptureLifecycle(results)
        val reviewStore = WhisperReviewStore { now }
        val review = if (optIn) {
            check(reviewStore.armNext())
            reviewStore.begin { authorized }!!
        } else null
        val canary = DeferredReviewCanary(optIn, { authorized }, .55, { now }, limit, ttl, review, retain)
        var baselineCalls = 0
        var probeCalls = 0
        var frameValue = 0.toShort()
        var count = 320
        var evidence = RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.3f,.4f))
        var duringProbe: () -> Unit = {}
        var sourceClosed = false
        var borrowed: ShortArray? = null
        val recognizer = BoundedOfflineUtterance(
            object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0] != 0.toShort()
                override fun reset() = Unit
            },
            { _, _ -> baselineCalls++; OfflineDictationPipeline.Observation.Endpoint("baseline", OfflineDictationResults.Evidence.CONFIRMED_REVIEW) },
            { data, n ->
                probeCalls++; borrowed = data; assertEquals(3200,n); duringProbe()
                OfflineWhisperSession.LexicalProbe("original",evidence)
            },
        )
        val graph = OfflineDictationPipeline(results,lifecycle,lifecycle.start(true,true,true,true)!!,
            object : LocalPcmCapture.Source {
                override fun read(buffer: ShortArray): Int { buffer.fill(frameValue); return count }
                override fun activeDeviceId() = device
                override fun close() { sourceClosed=true }
            },{ authorized },recognizer,canary)
        fun utterance(): OfflineDictationPipeline.Outcome {
            count=320; frameValue=1000
            repeat(5) { graph.advance() }
            frameValue=0
            repeat(31) { graph.advance() }
            return graph.advance()
        }
        fun idle() { count=0; graph.advance() }
        fun retry(guaranteed: Boolean = true) = graph.retryAtQuiescentWindow(guaranteed,{}) { pcm, valid ->
            assertTrue(valid()); assertEquals(3200,pcm.size); assertTrue(pcm.take(1600).all { it == 1000.toShort() }); "review"
        }
        override fun close() = graph.close()
    }

    @Test fun exactArchivedIdentityOriginalAndOneShotOnlyInQuiescentWindow() {
        Graph().use { g ->
            assertEquals(OfflineDictationPipeline.Outcome.ARCHIVED,g.utterance())
            assertEquals(1,g.probeCalls); assertEquals(0,g.baselineCalls)
            val row=g.rows.single(); assertEquals("original",row.text); assertFalse(row.eligible)
            assertEquals(row.key,g.canary.descriptors().single().key)
            assertTrue(g.borrowed!!.all { it == 0.toShort() })
            assertNull(g.retry()); g.idle()
            assertNull(g.retry(false))
            val candidate=g.retry()!!
            assertEquals(row.key,candidate.key); assertEquals(row.text,candidate.originalText)
            assertEquals("review",candidate.text); assertTrue(g.graph.mayShowRetry(candidate))
            assertNull(g.retry()); assertEquals(listOf(row),g.rows)
            g.now+=1000
            assertFalse(g.graph.mayShowRetry(candidate))
        }
    }

    @Test fun deniedOptInOrHighOrMissingEvidenceDoNotQueueOrDoubleDecode() {
        Graph(optIn=false).use { g ->
            g.utterance(); g.idle()
            assertEquals(1,g.baselineCalls); assertEquals(0,g.probeCalls)
            assertEquals("baseline",g.rows.single().text); assertNull(g.retry())
        }
        for (evidence in listOf(RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.9f)),null)) {
            Graph().use { g ->
                g.evidence=evidence; g.utterance(); g.idle()
                assertEquals(1,g.probeCalls); assertEquals(0,g.baselineCalls)
                assertTrue(g.canary.descriptors().isEmpty()); assertNull(g.retry())
                assertEquals("original",g.rows.single().text)
            }
        }
    }

    @Test fun deniedPermissionDuringProbeNoArchiveOrRetention() {
        Graph().use { g ->
            g.duringProbe={g.authorized=false}
            assertEquals(OfflineDictationPipeline.Outcome.CLOSED,g.utterance())
            assertTrue(g.rows.isEmpty()); assertTrue(g.canary.descriptors().isEmpty())
            assertTrue(g.sourceClosed); assertTrue(g.borrowed!!.all { it==0.toShort() })
        }
    }

    @Test fun duplicateAndBusyStorageDoNotLease() {
        for (status in listOf(OfflineDictationResults.Write.ALREADY_EXISTS,OfflineDictationResults.Write.TEMPORARILY_UNAVAILABLE)) {
            Graph().use { g ->
                g.next=status
                assertEquals(OfflineDictationPipeline.Outcome.FINAL_NOT_SAVED,g.utterance())
                assertTrue(g.canary.descriptors().isEmpty()); assertTrue(g.rows.isEmpty())
            }
        }
    }

    @Test fun capEvictionAndRouteGenerationInvalidateOldCandidate() {
        Graph(limit=3200).use { g ->
            g.utterance(); g.utterance()
            assertEquals(g.rows.last().key,g.canary.descriptors().single().key)
            g.idle(); val old=g.retry()!!
            g.device=null; g.graph.advance(); assertFalse(g.graph.mayShowRetry(old))
            g.device=8; g.utterance()
            // The first frame observes old/new device transition; ensure new route gets fresh frames.
            if (g.canary.descriptors().isEmpty()) g.utterance()
            g.idle(); assertNotNull(g.retry()); assertFalse(g.graph.mayShowRetry(old))
        }
        Graph(limit=3199).use { g -> g.utterance(); g.idle(); assertNull(g.retry()); assertEquals(1,g.rows.size) }
    }

    @Test fun pendingAndCandidateClearedOnStopAndExpiry() {
        Graph().use { g ->
            g.utterance(); g.idle(); g.now+=1000
            assertNull(g.retry()); assertTrue(g.canary.descriptors().isEmpty())
        }
        Graph().use { g ->
            g.utterance(); g.idle(); val prior=g.retry()!!
            g.utterance(); g.close()
            assertFalse(g.graph.mayShowRetry(prior)); assertTrue(g.canary.descriptors().isEmpty())
        }
    }

    @Test fun actualProbeProjectionUsesExactArchivedRowAndReviewOnlyRetry() {
        Graph().use { g ->
            assertEquals(OfflineDictationPipeline.Outcome.ARCHIVED,g.utterance())
            val row = g.rows.single()
            val view = g.reviewStore.snapshot().single()
            assertEquals(row.key, view.key)
            assertTrue(view.uncertain)
            assertTrue(view.meanTokenP!! in 0.34..0.35)
            assertEquals(RetryDecoderEvidence.Distribution(.3f.toDouble(), 0, 2, 0, 0), view.tokenDistribution)
            assertEquals(200, view.decoderSpanMs)
            assertNull(view.shortlist)
            assertNull(view.retryText)
            fun forRow(key: DeferredRecognitionQueue.Key, rev: Long = 0) =
                WhisperReviewStore.forUneditedRow(g.reviewStore.snapshot(),key.session,key.sequence,key.spokenAt,rev)
            assertEquals(view,forRow(row.key))
            assertNull(forRow(row.key.copy(sequence=row.key.sequence+1)))
            assertNull(forRow(row.key.copy(session="another")))
            assertNull(forRow(row.key.copy(spokenAt=row.key.spokenAt+1)))
            assertNull(forRow(row.key,1))
            val noCandidates = WhisperReviewPresentation.details(view)
            assertTrue("음향 자모 후보 없음" in noCandidates && "정답 확률이나 글자별 신뢰도가 아니에요" in noCandidates)
            assertTrue("토큰 점수 최저: 0.300" in noCandidates && ": 0/2/0/0" in noCandidates)
            assertTrue("디코더 입력 구간: 200ms (토큰 시각 아님)" in noCandidates)
            assertNull(WhisperReviewStore.JamoShortlist.aligned(500,100,1000,listOf("ㅏ")))
            assertNull(WhisperReviewStore.JamoShortlist.aligned(0,100,1000,listOf("가")))
            val measured = WhisperReviewStore.JamoShortlist.aligned(0,100,1000,listOf("ㅏ","ㅓ"))!!
            g.review!!.showAligned(row.key,measured)
            assertEquals(listOf("ㅏ","ㅓ"),forRow(row.key)!!.shortlist!!.candidates)
            g.idle()
            assertNotNull(g.retry())
            val review = forRow(row.key)!!
            assertEquals("review",review.retryText)
            assertTrue("재인식 후보 (미확정)" in WhisperReviewPresentation.details(review))
            assertEquals(listOf(row),g.rows)
            g.now+=1000
            assertNull(forRow(row.key)!!.retryText)
            g.graph.close()
            assertTrue(g.reviewStore.snapshot().isEmpty())
        }
    }

    @Test fun liveReviewNeverRetainsOrRetriesPcmEvenIfCallerClaimsIdle() {
        Graph(retain=false).use { g ->
            g.utterance(); g.idle()
            assertEquals(1,g.rows.size)
            assertTrue(g.reviewStore.snapshot().single().uncertain)
            assertTrue(g.canary.descriptors().isEmpty())
            assertNull(g.retry())
            assertTrue(g.borrowed!!.all { it == 0.toShort() })
            g.reviewStore.off()
            assertTrue(g.reviewStore.snapshot().isEmpty())
            g.utterance()
            assertEquals(1,g.baselineCalls)
            assertEquals(1,g.probeCalls)
        }
    }

    @Test fun noEvidenceAndWriteFailureNeverInventMarkerOrCandidates() {
        Graph().use { g ->
            g.evidence=null
            g.utterance()
            val view=g.reviewStore.snapshot().single()
            assertNull(view.meanTokenP)
            assertNull(view.tokenDistribution)
            assertEquals(200,view.decoderSpanMs)
            assertFalse(view.uncertain)
            assertNull(view.shortlist)
            assertTrue("토큰 측정값 없음" in WhisperReviewPresentation.details(view))
            assertFalse("구간별 개수" in WhisperReviewPresentation.details(view))
        }
        Graph().use { g ->
            g.next=OfflineDictationResults.Write.ALREADY_EXISTS
            g.utterance()
            assertTrue(g.reviewStore.snapshot().isEmpty())
        }
        Graph().use { g ->
            g.duringProbe={ g.authorized=false }
            g.utterance()
            assertTrue(g.reviewStore.snapshot().isEmpty())
        }
    }

    @Test fun reviewArmOnceAndOldCaptureCannotClearOrPublishNewSession() {
        val s=WhisperReviewStore()
        assertEquals(WhisperReviewStore.Mode.OFF,s.mode())
        assertNull(s.begin { true })
        assertTrue(s.armNext())
        val old=s.begin { true }!!
        assertEquals(WhisperReviewStore.Mode.ACTIVE,s.mode())
        assertFalse(s.armNext())
        s.off()
        assertTrue(s.armNext())
        val fresh=s.begin { true }!!
        val key=DeferredRecognitionQueue.Key("fresh",0,0)
        fresh.recordArchived(key,RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.1f)),.55)
        old.clearRoute(); old.close()
        old.recordArchived(DeferredRecognitionQueue.Key("old",0,0),null,.55)
        assertEquals(listOf(key),s.snapshot().map { it.key })
        fresh.close()
        assertEquals(WhisperReviewStore.Mode.OFF,s.mode())
        assertTrue(s.snapshot().isEmpty())
    }

    @Test fun metadataOnlyReviewDoesNotInventSpanAndClearsOnRouteOrStop() {
        val s = WhisperReviewStore()
        var authorized = true
        val c = s.beginAuthorizedDefault { authorized }!!
        val e = RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(.8f))!!
        val key = DeferredRecognitionQueue.Key("session",0,0)
        assertTrue(c.recordArchived(key,e,.55))
        assertNull(s.snapshot().single().decoderSpanMs)
        assertEquals(1,s.snapshot().single().tokenDistribution!!.atLeastThreeQuarters)
        assertFalse(s.snapshot().single().uncertain)
        assertFalse(c.recordArchived(key,e,.55,3200))
        assertNull(s.snapshot().single().decoderSpanMs)
        c.clearRoute()
        assertTrue(s.snapshot().isEmpty())
        assertTrue(c.recordArchived(key.copy(sequence=1),e,.55,288001))
        assertNull(s.snapshot().single().decoderSpanMs)
        authorized = false
        assertTrue(s.snapshot().isEmpty())
        assertFalse(c.recordArchived(key.copy(sequence=2),e,.55,1600))
        c.close()
    }

    @Test fun boundedLatestNineAndNoUncertainMarkForHighEvidence() {
        val s=WhisperReviewStore()
        var authorized=true
        s.armNext()
        val c=s.begin { authorized }!!
        for (seq in 0L..10L) {
            val key=DeferredRecognitionQueue.Key("s",seq,seq)
            val e=RetryDecoderEvidence.fromDecoderTokenProbabilities(floatArrayOf(if (seq==10L) .95f else .3f))
            c.recordArchived(key,e,.55)
        }
        val rows=s.snapshot()
        assertEquals((2L..10L).toList(),rows.map { it.key.sequence })
        assertFalse(rows.last().uncertain)
        val shortlist=WhisperReviewStore.JamoShortlist.aligned(0,50,100,listOf("ㅏ"))!!
        c.showAligned(rows.last().key,shortlist)
        assertNull(s.snapshot().last().shortlist)
        c.clearRoute()
        assertTrue(s.snapshot().isEmpty())
        c.recordArchived(DeferredRecognitionQueue.Key("new",1,1),null,.55)
        authorized=false
        assertTrue(s.snapshot().isEmpty())
        assertEquals(WhisperReviewStore.Mode.OFF,s.mode())
    }
}
