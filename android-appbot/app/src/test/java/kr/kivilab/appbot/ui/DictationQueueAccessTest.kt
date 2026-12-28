package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.DictationForegroundGate.Phase
import kr.kivilab.appbot.ui.DictationStatus.Route
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Queue counters are readable only while the owner's visible, authorized capture holds the microphone. */
class DictationQueueAccessTest {
    private val gate = DictationForegroundGate()
    private var reads = 0
    private fun read(token: DictationForegroundGate.Token?, notice: Boolean = true, mic: Boolean = true,
                     service: Boolean = true) =
        gate.captureRead(token, { notice }, { mic }, { service }) { reads++; "snapshot" }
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
        assertNull(read(token, service = false))
        assertEquals(0, reads)
    }
    @Test fun nullAfterStop() {
        val token = start(); gate.ready(token); gate.stop(token) {}
        assertNull(read(token))
        gate.finished(token) { true }
        assertNull(read(token))
        assertEquals(0, reads)
    }
    @Test fun stopRacingWithReadDiscardsTheSnapshot() {
        val token = start(); gate.ready(token)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val result = AtomicReference<String?>("not-completed")
        val failure = AtomicReference<Throwable?>()
        val worker = thread {
            try {
                result.set(gate.captureRead(token, { true }, { true }, { true }) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    "stale snapshot"
                })
            } catch (t: Throwable) { failure.set(t) }
        }
        try {
            check(entered.await(5, TimeUnit.SECONDS))
            check(gate.stop(token) {})
        } finally { release.countDown() }
        worker.join(5_000)
        check(!worker.isAlive)
        failure.get()?.let { throw it }
        assertNull(result.get())
    }

    @Test fun permissionOrNoticeChangeDuringReadDiscardsTheSnapshot() {
        val token = start()
        var mic = true
        var notice = true
        assertNull(gate.captureRead(token, { notice }, { mic }, { true }) { mic = false; "stale" })
        mic = true
        assertNull(gate.captureRead(token, { notice }, { mic }, { true }) { notice = false; "stale" })
        notice = true
        assertEquals("current", gate.captureRead(token, { notice }, { mic }, { true }) { "current" })
    }

    @Test fun serviceOrWorkerChangeDuringReadDiscardsTheSnapshot() {
        val token = start()
        val oldIdentity = Any()
        var currentIdentity = oldIdentity
        assertNull(gate.captureRead(token, { true }, { true }, { currentIdentity === oldIdentity }) {
            currentIdentity = Any()
            "stale"
        })
    }

    @Test fun laterCaptureCannotAuthorizeTheOldRead() {
        val old = start()
        var replacement: DictationForegroundGate.Token? = null
        assertNull(gate.captureRead(old, { true }, { true }, { true }) {
            check(gate.stop(old) {})
            check(gate.finished(old) { true })
            replacement = start()
            "stale"
        })
        assertEquals("snapshot", read(replacement))
    }

    @Test fun statusPrintsNullWithoutASnapshot() {
        val out = DictationStatus.result(Route.ALL, true, Phase.OFF, { "absent" }, { WhisperReviewStore.Mode.OFF }, { null }, null)
        assertEquals(JSONObject.NULL, out.get("capture_queue"))
    }
}
