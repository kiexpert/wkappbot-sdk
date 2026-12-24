package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationAcousticEvidenceTest {
    @Test fun existingPcmDerivedStrengthBinsAreChronologicalAndNeverSpatial() {
        var progress: DictationLiveProgress? = null
        val window = UnclassifiedAcousticWindow { progress = it }
        fun block(amplitude: Int, crossing: Boolean) {
            repeat(5) { window.offer(ShortArray(320) { i ->
                (if (crossing && i % 2 == 0) -amplitude else amplitude).toShort()
            }) }
        }
        block(80, false); block(300, true); block(1000, false); block(3000, true)
        assertEquals("▁⠃▃⡇", progress?.shorthand)
        val observed = DictationAcousticEvidence.Observer().observe(progress, 1000L)!!
        assertEquals(listOf(1, 2, 3, 4), observed.levels)
        assertEquals(DictationAcousticEvidence.Space.UNRESOLVED_MONO, observed.space)
        block(0, false)
        assertNull(progress)
        assertNull(DictationAcousticEvidence.project(progress))
    }

    @Test fun boundedTailDoesNotTurnCrossingDensityIntoDirectionOrIdentity() {
        val low = DictationAcousticEvidence.project(DictationLiveProgress.collecting(70, "▄".repeat(12) + "▁▂"))!!
        val high = DictationAcousticEvidence.project(DictationLiveProgress.collecting(70, "⡇".repeat(12) + "⠁⠃"))!!
        assertEquals(12, low.levels.size)
        assertEquals(List(10) { 4 } + listOf(1, 2), low.levels)
        assertEquals(low, high)
        assertEquals(DictationAcousticEvidence.Space.UNRESOLVED_MONO, high.space)
    }

    @Test fun unknownSilenceAndRetainedDecodeAreNotLiveEvidence() {
        listOf(null, DictationLiveProgress.collecting(1), DictationLiveProgress.collecting(5, "▁·"),
            DictationLiveProgress.unclassified("?▁"), DictationLiveProgress.unclassified("▁".repeat(182)),
            DictationLiveProgress.decoding(1600, "▄")).forEach {
            assertNull(DictationAcousticEvidence.project(it))
        }
    }

    @Test fun repeatedIdenticalProgressExpiresAndAChangeCanRestore() {
        val observer = DictationAcousticEvidence.Observer()
        val current = DictationLiveProgress.unclassified("▂".repeat(12))
        assertNotNull(observer.observe(current, 1000L))
        assertNotNull(observer.observe(current.copy(), 1500L))
        assertNull(observer.observe(current.copy(), 1501L))
        assertNull(observer.observe(current.copy(), 10000L))
        assertNotNull(observer.observe(DictationLiveProgress.unclassified("▂".repeat(11) + "▃"), 10100L))
        assertNull(observer.observe(null, 10200L))
        assertNull(observer.observe(DictationLiveProgress.decoding(1600, "▃"), 10300L))
    }

    @Test fun regressingClockAbstains() {
        val observer = DictationAcousticEvidence.Observer()
        val sample = DictationLiveProgress.collecting(10, "▁▃")
        assertNull(observer.observe(sample, -1L))
        assertNotNull(observer.observe(sample, 10L))
        assertNull(observer.observe(sample, 9L))
    }
}
