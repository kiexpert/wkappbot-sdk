package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * A recipient that can still be reached, or is still owed an answer, keeps its address: the 64-seat cap evicts
 * quiet sessions first, a retained message's fromId stays listed and sendable for the retention window, ready
 * recipients sort first, and an id whose seat has ended answers recipient_expired instead of unknown_recipient.
 */
class AiRecipientKeepTest {
    private var now = 0L
    private val box = AiMailbox { now }
    private val base = "기본"

    private fun seatOf(name: String) = box.peers().single { it.name.startsWith(name) }.id

    @Test fun aQuietSeatThatSentARetainedMessageStaysListedAndTakesAReply() {
        box.seen(base, "기본")
        val root = seatOf("기본")
        box.receive(base, "local-sender", "기본 · 피시대변인 0101")
        val sender = seatOf("기본 · 피시대변인 0101")
        // sent from its own session seat, as ai_send does: the message's fromId is that seat
        assertTrue(box.send(base, root, "상태를 알려 달라", "m1", "local-sender").ok)
        now += 3 * 60 * 60_000L // three hours later, far past the usual five-minute listing window
        box.seen(base, "기본")
        val listed = box.peers().single { it.id == sender }
        assertFalse(listed.listening)
        assertEquals("queued", box.send(null, sender, "답장", "m2").state)
        assertEquals("답장", box.receive(base, "local-sender").single().text)
    }

    @Test fun inactiveSessionsNeverEvictAListeningOrOwedRecipient() {
        box.seen(base, "기본")
        val root = seatOf("기본")
        box.receive(base, "local-live", "기본 · 듣는중")
        val live = seatOf("기본 · 듣는중")
        box.receive(base, "local-sender", "기본 · 보낸이")
        val sender = seatOf("기본 · 보낸이")
        assertTrue(box.send(base, root, "안부", "s1", "local-sender").ok)
        box.receive(base, "local-waiting", "기본 · 받는중")
        val waiting = seatOf("기본 · 받는중")
        assertTrue(box.send(base, waiting, "기다리는 편지", "w1").ok)
        box.receive(base, "local-q0", "기본 · 조용-first")
        val quiet = seatOf("기본 · 조용-first")
        // churn well past the 64-seat cap with quiet sessions, keeping the listening lease alive
        for (i in 1 until 80) {
            now += 1_000
            if (i % 20 == 0) box.receive(base, "local-live")
            box.receive(base, "local-q$i", "기본 · 조용$i")
        }
        val listed = box.peers().map { it.id }.toSet()
        assertTrue("the listening seat survived", live in listed)
        assertTrue("the sender of a retained message survived", sender in listed)
        assertTrue("the seat with a waiting message survived", waiting in listed)
        assertTrue(box.peers().single { it.id == live }.listening)
        assertEquals("queued", box.send(null, sender, "답장", "s2").state)
        assertEquals("queued", box.send(null, waiting, "한 통 더", "w2").state)
        // a note to the pairing seat is readable by any session seat too, so pick the one addressed to this seat
        assertTrue(box.receive(base, "local-waiting").any { it.text == "기다리는 편지" })
        // the idle session went first, and its old id says it expired
        assertEquals("recipient_expired", box.send(null, quiet, "늦음", "e1").state)
    }

    @Test fun aSeatEndedByRetentionSaysExpiredWhileAnIdNeverIssuedIsUnknown() {
        box.seen(base, "기본")
        box.receive(base, "local-old", "기본 · 옛세션")
        val old = seatOf("기본 · 옛세션")
        assertEquals("queued", box.send(null, old, "안녕", "k0").state)
        now += AiMailbox.RETAIN_MS
        box.seen(base, "기본")
        assertEquals("recipient_expired", box.send(null, old, "늦음", "k1").state)
        assertEquals("unknown_recipient", box.send(null, "11111111-2222-3333-4444-555555555555", "누구", "k2").state)
    }

    @Test fun readyRecipientsComeFirstInTheList() {
        box.seen("a", "Quiet")
        box.seen("b", "Ready")
        box.receive("b")
        assertEquals(listOf("Ready", "Quiet"), box.peers().map { it.name })
    }

    @Test fun coreListsARecentSenderAndReportsRecipientExpired() {
        val me = AiPairing(AiPairing.newId(), "기본")
        val local = AiMailbox { now }
        val core = AiNotificationCore(
            resolver = object : PairingResolver {
                override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = task(me)
                override fun registered() = listOf(me)
            },
            ownPackage = { "kr.kivilab.appbot" }, sendGate = { null }, onWakeQueued = { _, _ -> }, mailbox = local,
        )
        assertTrue(core.call("t", null, "ai_recv", JSONObject().put("timeoutMs", 0), session = "local-sender")!!.getBoolean("ok"))
        val sender = local.peers().single { it.id != me.id }.id
        val sent = core.call("t", null, "ai_send", JSONObject().put("recipientId", me.id).put("text", "안부").put("requestId", "r1"),
            session = "local-sender")!!
        assertTrue(sent.getBoolean("ok"))
        now += 3 * 60 * 60_000L
        val listed = core.call("t", null, "ai_list", JSONObject(), session = "local-other")!!
        val ids = listed.getJSONArray("recipients").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("recipientId") } }
        assertTrue("the sender of a retained message stays listed", sender in ids)
        val reply = core.call("t", null, "ai_send", JSONObject().put("recipientId", sender).put("text", "답장").put("requestId", "r2"),
            session = "local-other")!!
        assertTrue(reply.getBoolean("ok"))
        now += AiMailbox.RETAIN_MS
        val late = core.call("t", null, "ai_send", JSONObject().put("recipientId", sender).put("text", "늦은 답장").put("requestId", "r3"),
            session = "local-other")!!
        assertEquals("recipient_expired", late.getString("error"))
    }
}
