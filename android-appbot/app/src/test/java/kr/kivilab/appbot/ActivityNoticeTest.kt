package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure JVM tests for the owner notice box: blank guard, exact session seat, owner sender,
 * generation-bound target (stale/removed seat fail-closed, no fallback) and status lines.
 * Only the in-memory [AiMailbox] is used -- nothing leaves the process.
 */
class ActivityNoticeTest {
    private var clock = 0L
    private val mailbox = AiMailbox(clock = { clock })
    private val pairing = "pairing-1"
    private val sessionA = "journal-a"
    private val sessionB = "journal-b"

    @Before fun clearRecorder() = ActivityRecorder.reset()

    private fun registerSeats() {
        mailbox.seen(pairing, "tester", pairing)
        mailbox.register(pairing, sessionA, "tester · claude")
        mailbox.register(pairing, sessionB, "tester · codex")
    }

    private fun addressOf(session: String): String = mailbox.addressOf(pairing, session)!!
    private fun target(session: String, owner: String = pairing, mailboxSession: String = session) =
        ActivityNotice.Target(addressOf(session), owner, mailboxSession)

    @Test fun blankOrOversizedTextNeverLeaves() {
        assertEquals("empty_message", ActivityNotice.validate(""))
        assertEquals("empty_message", ActivityNotice.validate("   \n\t "))
        assertEquals("message_too_long", ActivityNotice.validate("가".repeat(AiMailbox.MAX_TEXT + 1)))
        assertEquals(null, ActivityNotice.validate("가".repeat(AiMailbox.MAX_TEXT)))
        registerSeats()
        val t = target(sessionA)
        assertEquals(ActivityNotice.Outcome.Failed("empty_message"), ActivityNotice.send(mailbox, t, "   "))
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
        assertEquals(ActivityNotice.Outcome.Failed("message_too_long"),
            ActivityNotice.send(mailbox, t, "x".repeat(AiMailbox.MAX_TEXT + 1)))
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
    }

    @Test fun sendQueuesTheNoticeForThatExactSessionOnlyFromTheOwner() {
        registerSeats()
        val t = target(sessionA)
        val outcome = ActivityNotice.send(mailbox, t, "멈추고 상태 알려줘", requestId = "req-1")
        assertTrue(outcome is ActivityNotice.Outcome.Sent)
        val sent = outcome as ActivityNotice.Outcome.Sent
        assertEquals("queued", sent.state)
        assertTrue(sent.messageId != null)
        // It waits for session A, not for the other session of the same pairing.
        assertTrue(mailbox.collect(pairing, sessionB).isEmpty())
        val got = mailbox.collect(pairing, sessionA)
        assertEquals(1, got.size)
        assertEquals("멈추고 상태 알려줘", got[0].text)
        assertEquals("기기 소유자", got[0].from) // owner sender, never another AI
        assertEquals(null, got[0].fromId)
        // The retry with the same requestId and same text is idempotent (queued, no second note).
        val again = ActivityNotice.send(mailbox, t, "멈추고 상태 알려줘", requestId = "req-1")
        assertTrue(again is ActivityNotice.Outcome.Sent)
        assertEquals(1, mailbox.collect(pairing, sessionA).size)
        // A different text with the same requestId is refused like the mailbox does.
        val reused = ActivityNotice.send(mailbox, t, "다른 말", requestId = "req-1")
        assertEquals(ActivityNotice.Outcome.Failed("request_id_reused"), reused)
    }

    @Test fun aMissingOrUnknownTargetIsAFailureNeverAFallback() {
        registerSeats()
        assertEquals(ActivityNotice.Outcome.Failed("unknown_recipient"), ActivityNotice.send(mailbox, null, "hi"))
        val noAddress = ActivityNotice.Target("", pairing, sessionA)
        assertEquals(ActivityNotice.Outcome.Failed("unknown_recipient"), ActivityNotice.send(mailbox, noAddress, "hi"))
        val unknown = ActivityNotice.Target("no-such-seat", pairing, sessionA)
        assertEquals(ActivityNotice.Outcome.Failed("unknown_recipient"), ActivityNotice.send(mailbox, unknown, "hi"))
        // Nothing leaked to any real seat.
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
        assertTrue(mailbox.collect(pairing, sessionB).isEmpty())
    }

    @Test fun aSeatWhoseOwnerOrSessionChangedIsRefusedAsStaleWithNoFallback() {
        registerSeats()
        // The address exists, but it is the seat of session B, not of session A: ambiguous/stale binding -> fail closed.
        val wrongSession = ActivityNotice.Target(addressOf(sessionB), pairing, sessionA)
        assertEquals(ActivityNotice.Outcome.Failed("stale_seat"), ActivityNotice.send(mailbox, wrongSession, "hi"))
        // Wrong owner pairing with the right session name -> stale too.
        val wrongOwner = ActivityNotice.Target(addressOf(sessionA), "another-pairing", sessionA)
        assertEquals(ActivityNotice.Outcome.Failed("stale_seat"), ActivityNotice.send(mailbox, wrongOwner, "hi"))
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
        assertTrue(mailbox.collect(pairing, sessionB).isEmpty())
    }

    @Test fun aDiscardedSeatIsRefusedAndALiveNeighbourSeatGetsNothing() {
        registerSeats()
        val stampA = target(sessionA)
        val liveB = addressOf(sessionB)
        // A day passes: the subscription seats past retention are purged. Keep B alive; A stays stale.
        clock += AiMailbox.RETAIN_MS + 1
        mailbox.touch(pairing, sessionB)
        assertNull("A's seat is gone", mailbox.seatOwner(stampA.recipientId))
        assertNotNull("B's seat is still live", mailbox.seatOwner(liveB))
        assertEquals(ActivityNotice.Outcome.Failed("unknown_recipient"), ActivityNotice.send(mailbox, stampA, "hi"))
        // No fallback: the live neighbour seat B received nothing.
        assertTrue(mailbox.collect(pairing, sessionB).isEmpty())
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
    }

    @Test fun screenOpenAcrossAnAddressChangeSendsToTheFreshAddressOrFailsClosed() {
        registerSeats()
        val addrA = addressOf(sessionA)
        val key = ActivityCardCore.sessionKey("pair-scope", "claude-code", "sid-1")
        ActivityRecorder.noteSession("pair-scope", "claude-code", "sid-1", "claude-code",
            notifyId = addrA, notifyOwner = pairing, notifySession = sessionA, generation = 1, at = 100)
        ActivityRecorder.beginToolCall("pair-scope", "claude-code", "sid-1", "claude-code", "core_status",
            notifyId = addrA, notifyOwner = pairing, notifySession = sessionA, generation = 1, at = 110).end(at = 120)
        // What the screen saw when it opened.
        val openedTarget = ActivityRecorder.noticeTarget(key)!!
        assertEquals(addrA, openedTarget.recipientId)

        // The same session reconnects (new MCP session number + new mailbox seat) while the screen is open.
        val addrB = addressOf(sessionB)
        ActivityRecorder.noteSession("pair-scope", "claude-code", "sid-1", "claude-code",
            notifyId = addrB, notifyOwner = pairing, notifySession = sessionB, generation = 2, at = 200)
        val freshTarget = ActivityRecorder.noticeTarget(key)!!
        assertNotEquals(openedTarget, freshTarget)
        assertEquals(addrB, freshTarget.recipientId)
        // Read at click time: the notice goes to the fresh address B only, never the old A.
        val sent = ActivityNotice.send(mailbox, freshTarget, "새 주소로", requestId = "r-fresh")
        assertTrue(sent is ActivityNotice.Outcome.Sent)
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
        assertEquals(listOf("새 주소로"), mailbox.collect(pairing, sessionB).map { it.text })

        // Another reconnect whose connection has no verified mailbox seat clears the target: fail closed.
        ActivityRecorder.noteSession("pair-scope", "claude-code", "sid-1", "claude-code",
            notifyId = null, generation = 3, at = 300)
        assertNull(ActivityRecorder.noticeTarget(key))
        assertEquals(ActivityNotice.Outcome.Failed("unknown_recipient"),
            ActivityNotice.send(mailbox, ActivityRecorder.noticeTarget(key), "막혀야 함"))
        // The blocked send queued nothing anywhere: A has 0, B still only the one fresh notice.
        assertEquals(0, mailbox.pending(pairing, sessionA))
        assertEquals(1, mailbox.pending(pairing, sessionB))
    }

    @Test fun statusLinesAreShortAndHonest() {
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Sent("queued", "m1")).contains("다음 호출"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Sent("delivered", "m1")).contains("전달"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("empty_message")).contains("빈 메시지"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("unknown_recipient")).contains("알림을 받을 수 없어요"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("stale_seat")).contains("다시 열어"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("mailbox_full")).contains("가득"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("service_not_running")).contains("서비스"))
        for (text in listOf(
            ActivityNotice.statusText(ActivityNotice.Outcome.Sent("queued", "m1")),
            ActivityNotice.statusText(ActivityNotice.Outcome.Failed("unknown_recipient")),
            ActivityNotice.statusText(ActivityNotice.Outcome.Failed("stale_seat")),
            ActivityNotice.statusText(ActivityNotice.Outcome.Failed("whatever")),
        )) {
            assertFalse(text, text.contains("\n"))
            assertTrue(text, text.length <= 100)
        }
    }
}
