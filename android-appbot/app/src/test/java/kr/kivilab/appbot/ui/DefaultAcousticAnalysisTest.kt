package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DefaultAcousticAnalysisTest {
    @Test fun defaultReviewStartsOnlyOnAnAlreadyAuthorizedSession() {
        val store = WhisperReviewStore()
        var allowed = false
        assertNull(store.beginAuthorizedDefault { allowed })
        assertEquals(WhisperReviewStore.Mode.OFF, store.mode())
        allowed = true
        val owner = store.beginAuthorizedDefault { allowed }!!
        assertEquals(WhisperReviewStore.Mode.ACTIVE, store.mode())
        assertNull(store.beginAuthorizedDefault { true })
        allowed = false
        assertFalse(owner.isCurrent())
        assertEquals(WhisperReviewStore.Mode.OFF, store.mode())
        assertTrue(store.snapshot().isEmpty())
    }

    @Test fun weakSignalCountsFreshNativeUpdatesOnlyAndNeverAdmitsText() {
        var updates: Float? = null
        val store = WhisperReviewStore()
        val capture = store.beginAuthorizedDefault { true }!!
        val recognizer = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override val probabilityUpdate get() = updates
            override fun speech(frame: ShortArray) = false
            override fun reset() = Unit
        }, { _, _ -> error("VAD-negative signal cannot admit text") }, null, true,
            onWeakCandidate = capture::noteAcousticCandidate)
        fun feed(p: Float?) { updates = p; recognizer.acceptPcm16(ShortArray(320),320) }
        repeat(4) { feed(.2f); feed(null); feed(null) }
        assertEquals(0,store.candidateCount())
        feed(.2f); assertEquals(1,store.candidateCount())
        repeat(10) { feed(.2f) }; assertEquals(1,store.candidateCount())
        feed(.01f); repeat(5) { feed(.16f) }; assertEquals(2,store.candidateCount())
        recognizer.reset(); capture.clearRoute()
        assertEquals(0,store.candidateCount()); capture.close()
    }

    @Test fun normalVadRetainsOnlyTwoHundredMsLeadingAudioAndOneEndpoint() {
        var decodes = 0
        var retainedLead = emptyList<Int>()
        val recognizer = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = frame[0].toInt() in 100..104
            override fun reset() = Unit
        }, { pcm, count ->
            decodes++
            retainedLead = List(10) { pcm[it*320].toInt() }
            assertEquals((10+5+5)*320,count)
            OfflineDictationPipeline.Observation.Endpoint("합성 정상 발화", OfflineDictationResults.Evidence.CONFIRMED_REVIEW)
        }, null, retainLeadingAudio = true)
        fun feed(marker: Int) = recognizer.acceptPcm16(ShortArray(320) { marker.toShort() },320)
        for (i in 1..20) feed(i)
        assertEquals(0, decodes)
        for (i in 100..104) feed(i)
        repeat(32) { feed(0) }
        assertEquals(1, decodes)
        assertEquals((11..20).toList(), retainedLead)
        assertTrue(recognizer.betweenUtterances)
    }

    @Test fun vadNegativeOnlyNeverProducesTextAndRouteResetDropsPreRoll() {
        var decodes = 0
        var first = 0
        val recognizer = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = frame[0].toInt() == 99
            override fun reset() = Unit
        }, { pcm, _ ->
            decodes++; first=pcm[0].toInt()
            OfflineDictationPipeline.Observation.Discard
        }, null, retainLeadingAudio = true)
        fun feed(marker: Int) = recognizer.acceptPcm16(ShortArray(320) { marker.toShort() },320)
        repeat(1000) { feed(7) }
        assertEquals(0,decodes)
        recognizer.reset()
        repeat(5) { feed(99) }
        repeat(32) { feed(0) }
        assertEquals(1,decodes); assertEquals(99,first)
    }
}
