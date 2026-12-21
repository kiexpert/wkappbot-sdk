package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class DictationCaptureLifecycleTest {
    private val rows = mutableListOf<String>()
    private val results = OfflineDictationResults(sink = { _, _, _, text, _ ->
        rows.add(text)
        OfflineDictationResults.Write.INSERTED
    })
    private val lifecycle = DictationCaptureLifecycle(results)

    @Test fun startRequiresAllFourFactsAndDoesNotClaimListening() {
        for (missing in 0..3) {
            val f = (0..3).map { it != missing }
            assertNull(lifecycle.start(f[0], f[1], f[2], f[3]))
            assertEquals(DictationCaptureLifecycle.State.OFF, lifecycle.state)
        }
        val owner = start()
        assertNull(lifecycle.start(true, true, true, true))
        val source = lifecycle.attachInput(owner)!!
        assertNull(lifecycle.read(source, 0, silenced = false))
        assertEquals(DictationCaptureLifecycle.State.WAITING_FOR_AUDIO, lifecycle.state)
        val route = lifecycle.read(source, 320, silenced = false)
        assertNotNull(route)
        assertSame(route, lifecycle.read(source, 320, silenced = false))
        assertEquals(DictationCaptureLifecycle.State.LISTENING, lifecycle.state)
    }

    @Test fun mutedRouteCannotArchiveButSameInputResumesOnNewEvidence() {
        val source = lifecycle.attachInput(start())!!
        val route = lifecycle.read(source, 320, silenced = false)!!
        val old = results.beginUtterance(route)!!
        assertNull(lifecycle.read(source, 320, silenced = true))
        assertEquals(DictationCaptureLifecycle.State.INTERRUPTED, lifecycle.state)
        assertNull(lifecycle.read(source, 0, silenced = false))
        assertEquals(OfflineDictationResults.Outcome.REJECTED, finalize(old))
        val resumed = lifecycle.read(source, 320, silenced = false)!!
        assertNotSame(route, resumed)
        assertEquals(OfflineDictationResults.Outcome.ARCHIVED, finalize(results.beginUtterance(resumed)!!))
        assertEquals(listOf("정류장 안내"), rows)
    }

    @Test fun failedOrReplacedInputCannotReviveAndMustWaitForFreshRead() {
        val owner = start()
        val failed = lifecycle.attachInput(owner)!!
        assertNotNull(lifecycle.read(failed, 320, silenced = false))
        assertNull(lifecycle.read(failed, -6, silenced = false))
        assertNull(lifecycle.read(failed, 320, silenced = false))
        val replacement = lifecycle.attachInput(owner)!!
        assertEquals(DictationCaptureLifecycle.State.WAITING_FOR_AUDIO, lifecycle.state)
        assertNull(lifecycle.read(failed, 320, silenced = false))
        assertNotNull(lifecycle.read(replacement, 320, silenced = false))
        val third = lifecycle.attachInput(owner)!!
        assertNull(lifecycle.read(replacement, 320, silenced = false))
        assertNotNull(lifecycle.read(third, 320, silenced = false))
    }

    @Test fun stopRevokesEveryHandleAndOldStopCannotAffectNewSession() {
        val owner = start()
        val source = lifecycle.attachInput(owner)!!
        val route = lifecycle.read(source, 320, silenced = false)!!
        val pending = results.beginUtterance(route)!!
        assertTrue(lifecycle.stop(owner))
        assertEquals(DictationCaptureLifecycle.State.OFF, lifecycle.state)
        assertEquals(OfflineDictationResults.Outcome.REJECTED, finalize(pending))
        assertTrue(rows.isEmpty())
        val next = start()
        assertFalse(lifecycle.stop(owner))
        assertNull(lifecycle.attachInput(owner))
        assertNull(lifecycle.read(source, 320, silenced = false))
        assertNotNull(lifecycle.attachInput(next))
    }

    private fun start() = lifecycle.start(true, true, true, true)!!
    private fun finalize(key: OfflineDictationResults.Utterance) = results.submitFinal(
        key, 0, "정류장 안내", OfflineDictationResults.Evidence.CONFIRMED_CAPTION
    )
}
