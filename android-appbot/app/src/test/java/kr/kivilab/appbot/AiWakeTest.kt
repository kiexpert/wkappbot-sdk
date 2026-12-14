package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class AiWakeTest {
    private val own = "kr.kivilab.appbot.debug"
    private fun target(app: String? = "com.anthropic.aibo", input: String? = "input_box", send: String? = "send_btn",
                       text: String? = "지능수신 확인") = WakeTarget.parse(app, input, send, text, own)

    @Test fun targetNeedsAllFieldsAndNeverTheOwnApp() {
        assertEquals(WakeTarget("com.anthropic.aibo", "input_box", "send_btn", "지능수신 확인"), target())
        assertNull(target(app = null))
        assertNull(target(text = null))
        assertNull(target(app = own))
        assertNull(target(app = "not a package"))
        // only allow-listed apps: a caller cannot aim the phone's typing at a messenger, a bank or Settings
        assertNull(target(app = "com.android.settings"))
        assertNull(target(app = "com.kakao.talk"))
        assertNotNull(target(app = "com.anthropic.claude"))
        assertNull(target(input = "bad id with spaces"))
    }

    @Test fun phraseIsShortSingleLineText() {
        assertNull(target(text = " "))
        assertNull(target(text = "line\nbreak"))
        assertNull(target(text = "x".repeat(WakeTarget.MAX_TEXT + 1)))
        assertNotNull(target(text = "x".repeat(WakeTarget.MAX_TEXT)))
    }

    @Test fun draftIsWhatTheUserTypedNotTheHint() {
        assertEquals("", wakeDraftOf(null, false))
        assertEquals("", wakeDraftOf("메시지를 입력하세요", true)) // the hint text of an empty field
        assertEquals("half-written draft", wakeDraftOf("half-written draft", false))
    }

    @Test fun failedWakeIsRetriedExceptAfterThePhraseWasSent() {
        assertTrue(WakeRetry.retryable("skip_locked"))
        assertTrue(WakeRetry.retryable("send_not_found"))
        assertTrue(WakeRetry.retryable("draft_clear_failed"))
        assertFalse(WakeRetry.retryable("sent"))
        assertFalse(WakeRetry.retryable("draft_restore_failed")) // retrying would send the phrase twice
    }

    @Test fun pendingIsTrueUntilTheRecipientAcknowledges() {
        val box = AiMailbox { 0L }
        box.seen("duet", "Duet")
        box.receive("duet", "local-s1", "듀엣", 0, target()!!)
        val id = box.peers().single { it.wake }.id
        assertFalse(box.hasPending(id))
        val m = box.send(null, id, "hello", "req1")
        assertTrue(box.hasPending(id))
        box.receive("duet", "local-s1", "듀엣", 0)
        box.ack("duet", m.id!!, "local-s1")
        assertFalse(box.hasPending(id))
    }

    @Test fun debounceAllowsOneWakePerRecipientPerMinute() {
        var now = 0L
        val d = WakeDebounce({ now }, 60_000)
        assertTrue(d.tryAcquire("a"))
        assertFalse(d.tryAcquire("a"))
        assertTrue(d.tryAcquire("b"))
        now = 59_999
        assertFalse(d.tryAcquire("a"))
        now = 60_000
        assertTrue(d.tryAcquire("a"))
    }

    @Test fun policyNeverInterruptsALockedOrBusyPhone() {
        assertEquals(WakeAction.SKIP_LOCKED, WakePolicy.decide(locked = true, screenOn = true, appVisible = true, idleMs = 1_000_000))
        assertEquals(WakeAction.SKIP_LOCKED, WakePolicy.decide(locked = false, screenOn = false, appVisible = false, idleMs = 1_000_000))
        assertEquals(WakeAction.TYPE_IN_PLACE, WakePolicy.decide(locked = false, screenOn = true, appVisible = true, idleMs = 0))
        assertEquals(WakeAction.SKIP_USER_ACTIVE, WakePolicy.decide(locked = false, screenOn = true, appVisible = false, idleMs = WakePolicy.IDLE_MS - 1))
        assertEquals(WakeAction.LAUNCH_THEN_TYPE, WakePolicy.decide(locked = false, screenOn = true, appVisible = false, idleMs = WakePolicy.IDLE_MS))
    }

    @Test fun registeredSeatStaysListedAndWakesOnlyWhileNotPolling() {
        var now = 0L
        val box = AiMailbox { now }
        box.seen("duet-cred", "Duet")
        val wake = target()!!
        // a receive with a target registers it; polling right now means no wake is needed
        box.receive("duet-cred", "local-s1", "듀엣", 0, wake)
        val id = box.peers().single { it.wake }.id
        assertNull(box.wakeFor(id))
        // an hour later the lease is gone and the seat has not been seen for far longer than the usual window: still listed, wake target returned
        now += 3_600_000
        box.seen("duet-cred", "Duet")
        val peer = box.peers().single { it.id == id }
        assertFalse(peer.listening)
        assertTrue(peer.wake)
        assertEquals(wake, box.wakeFor(id))
    }

    @Test fun seatWithoutTargetDropsFromTheListAfterTheUsualWindow() {
        var now = 0L
        val box = AiMailbox { now }
        box.seen("a", "A")
        box.receive("a", "local-s1", "plain", 0)
        now += 600_000
        assertTrue(box.peers().none { it.name.startsWith("plain") })
    }
}
