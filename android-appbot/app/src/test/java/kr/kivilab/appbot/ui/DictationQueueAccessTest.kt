package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.DictationForegroundGate.Phase
import kr.kivilab.appbot.ui.DictationStatus.Route
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Queue counters are readable only while the owner's visible, authorized capture holds the microphone. */
class DictationQueueAccessTest {
    private val gate = DictationForegroundGate()
    private var reads = 0
    private fun read(token: DictationForegroundGate.Token?, notice: Boolean = true, mic: Boolean = true) =
        gate.captureRead({ token }, { notice }, { mic }) { reads++; "snapshot" }
    private fun start() = checkNotNull(gate.start(visible = true, permission = true) { true })

    @Test fun readableWhileStartingAndActive() {
        val token = start()
        assertEquals("snapshot", read(token))
        gate.ready(token)
        assertEquals("snapshot", read(token))
    }
    @Test fun nullAndUnreadWithoutNoticeTokenOrMicrophone() {
        val token = start()
        val foreign = checkNotNull(DictationForegroundGate().start(visible = true, permission = true) { true })
        assertNull(read(null))
        assertNull(read(foreign))
        assertNull(read(token, notice = false))
        assertNull(read(token, mic = false))
        assertEquals(0, reads)
    }
    @Test fun nullAfterStop() {
        val token = start(); gate.ready(token); gate.stop(token) {}
        assertNull(read(token))
        gate.finished(token) { true }
        assertNull(read(token))
        assertEquals(0, reads)
    }
    @Test fun stopDuringReadDropsTheSnapshot() {
        val token = start(); gate.ready(token)
        assertNull(gate.captureRead({ token }, { true }, { true }) { gate.stop(token) {}; "snapshot" })
    }
    @Test fun permissionLostDuringReadDropsTheSnapshot() {
        val token = start(); var mic = true
        assertNull(gate.captureRead({ token }, { true }, { mic }) { mic = false; "snapshot" })
    }
    @Test fun noticeOrServiceLostDuringReadDropsTheSnapshot() {
        val token = start(); var notice = true
        assertNull(gate.captureRead({ token }, { notice }, { true }) { notice = false; "snapshot" })
    }
    @Test fun replacedTokenDuringReadDropsTheSnapshot() {
        var current: DictationForegroundGate.Token? = start()
        assertNull(gate.captureRead({ current }, { true }, { true }) { current = null; "snapshot" })
    }
    @Test fun statusPrintsNullWithoutASnapshot() {
        val out = DictationStatus.result(Route.ALL, true, Phase.OFF, { "absent" }, { WhisperReviewStore.Mode.OFF }, { null }, null)
        assertEquals(JSONObject.NULL, out.get("capture_queue"))
    }
}
