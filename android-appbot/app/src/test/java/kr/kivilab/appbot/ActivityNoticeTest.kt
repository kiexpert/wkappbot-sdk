package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for the owner notice box: blank guard, exact session seat, owner sender, status lines. */
class ActivityNoticeTest {
    private val mailbox = AiMailbox()
    private val pairing = "pairing-1"
    private val sessionA = "journal-a"
    private val sessionB = "journal-b"

    private fun registerSeats() {
        mailbox.seen(pairing, "tester", pairing)
        mailbox.register(pairing, sessionA, "tester · claude")
        mailbox.register(pairing, sessionB, "tester · codex")
    }

    @Test fun blankOrOversizedTextNeverLeaves() {
        assertEquals("empty_message", ActivityNotice.validate(""))
        assertEquals("empty_message", ActivityNotice.validate("   \n\t "))
        assertEquals("message_too_long", ActivityNotice.validate("가".repeat(AiMailbox.MAX_TEXT + 1)))
        assertEquals(null, ActivityNotice.validate("가".repeat(AiMailbox.MAX_TEXT)))
        registerSeats()
        val address = mailbox.addressOf(pairing, sessionA)!!
        val blank = ActivityNotice.send(mailbox, address, "   ")
        assertEquals(ActivityNotice.Outcome.Failed("empty_message"), blank)
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
        val tooLong = ActivityNotice.send(mailbox, address, "x".repeat(AiMailbox.MAX_TEXT + 1))
        assertEquals(ActivityNotice.Outcome.Failed("message_too_long"), tooLong)
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
    }

    @Test fun sendQueuesTheNoticeForThatExactSessionOnlyFromTheOwner() {
        registerSeats()
        val addressA = mailbox.addressOf(pairing, sessionA)!!
        val outcome = ActivityNotice.send(mailbox, addressA, "멈추고 상태 알려줘", requestId = "req-1")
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
        val again = ActivityNotice.send(mailbox, addressA, "멈추고 상태 알려줘", requestId = "req-1")
        assertTrue(again is ActivityNotice.Outcome.Sent)
        assertEquals(1, mailbox.collect(pairing, sessionA).size)
        // A different text with the same requestId is refused like the mailbox does.
        val reused = ActivityNotice.send(mailbox, addressA, "다른 말", requestId = "req-1")
        assertEquals(ActivityNotice.Outcome.Failed("request_id_reused"), reused)
    }

    @Test fun aMissingOrUnknownRecipientIsAFailureNeverAFallback() {
        registerSeats()
        assertEquals(ActivityNotice.Outcome.Failed("unknown_recipient"), ActivityNotice.send(mailbox, null, "hi"))
        assertEquals(ActivityNotice.Outcome.Failed("unknown_recipient"), ActivityNotice.send(mailbox, "  ", "hi"))
        assertEquals(ActivityNotice.Outcome.Failed("unknown_recipient"), ActivityNotice.send(mailbox, "no-such-seat", "hi"))
        // Nothing leaked to any real seat.
        assertTrue(mailbox.collect(pairing, sessionA).isEmpty())
        assertTrue(mailbox.collect(pairing, sessionB).isEmpty())
    }

    @Test fun statusLinesAreShortAndHonest() {
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Sent("queued", "m1")).contains("다음 호출"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Sent("delivered", "m1")).contains("전달"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("empty_message")).contains("빈 메시지"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("unknown_recipient")).contains("알림을 받을 수 없어요"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("mailbox_full")).contains("가득"))
        assertTrue(ActivityNotice.statusText(ActivityNotice.Outcome.Failed("service_not_running")).contains("서비스"))
        for (text in listOf(
            ActivityNotice.statusText(ActivityNotice.Outcome.Sent("queued", "m1")),
            ActivityNotice.statusText(ActivityNotice.Outcome.Failed("unknown_recipient")),
            ActivityNotice.statusText(ActivityNotice.Outcome.Failed("whatever")),
        )) {
            assertFalse(text, text.contains("\n"))
            assertTrue(text, text.length <= 80)
        }
    }
}
