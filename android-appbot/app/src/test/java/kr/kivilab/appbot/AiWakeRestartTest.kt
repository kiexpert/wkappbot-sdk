package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A recipient that registered how to wake it is still woken by ai_send after the app was updated or restarted, also when the
 * message goes to its pairing's own recipient. A restart here is a new core and mailbox that get only what the old ones stored.
 */
class AiWakeRestartTest {
    @get:Rule val folder = TemporaryFolder()

    private var wall = 1_000_000_000L
    private val store = NoticeStore.Memory()
    private val pairings = mutableListOf(AiPairing("pair-chat", "Chat AI"), AiPairing("pair-desk", "Desk AI"))
    private val woken = ArrayList<Pair<String, WakeTarget>>()
    private val bells = ArrayList<NoticeTarget>()
    private var front: ChatSnap? = ChatSnap("com.anthropic.claude", 2316, listOf(
        ChatNode(0, "android.widget.TextView", text = "Trip plan", left = 100, top = 80, right = 600, bottom = 140),
        ChatNode(1, "android.widget.EditText", left = 77, top = 1154, right = 828, bottom = 1280, editable = true, focused = true),
        ChatNode(2, "android.widget.Button", desc = "응답 중지", left = 726, top = 1275, right = 852, bottom = 1401, clickable = true)))
    private val resolver = object : PairingResolver {
        override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? =
            pairings.firstOrNull { it.id == token }?.let(task)
        override fun registered() = pairings.toList()
    }
    private val target = WakeTarget("com.example.chat", "message_input", "send_button", "check notices")

    private fun core() = AiNotificationCore(resolver = resolver, ownPackage = { "own" }, sendGate = { null },
        onWakeQueued = { id, wake -> woken.add(id to wake) }, mailbox = AiMailbox { wall }, events = NotificationEventGate({ wall }),
        store = store, screen = { front }, clock = { wall }, onMessageWake = { bells.add(it) })

    /** The next process: it gets the stored mailbox text and the notice store, and no chat app is in front. */
    private fun restarted(old: AiNotificationCore, offMs: Long = 60_000): AiNotificationCore {
        val text = old.mailbox.snapshot(wall)
        wall += offMs
        front = null
        return core().also { assertTrue(it.mailbox.restore(text, wall)) }
    }

    private fun subscribe(core: AiNotificationCore, token: String = "pair-chat", session: String? = "seat-1", wake: WakeTarget? = target): JSONObject =
        core.call(token, null, "ai_recv", JSONObject().put("timeoutMs", 0).apply {
            wake?.let { put("wakeApp", it.app).put("wakeInput", it.input).put("wakeSend", it.send).put("wakeText", it.text) }
        }, session)!!

    private fun send(core: AiNotificationCore, to: String, key: String = "k1", token: String = "pair-desk", session: String? = "desk-1"): JSONObject =
        core.call(token, null, "ai_send", JSONObject().put("recipientId", to).put("text", "secret body").put("requestId", key), session)!!
            .also { assertTrue(it.toString(), it.getBoolean("ok")) }

    private fun row(core: AiNotificationCore, id: String): JSONObject {
        val rows = core.call("pair-desk", null, "ai_list", JSONObject(), "desk-1")!!.getJSONArray("recipients")
        return (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.getString("recipientId") == id }
    }

    @Test fun aRegisteredRecipientIsWokenAfterARestart() {
        val old = core()
        subscribe(old)
        val seat = old.mailbox.addressOf("pair-chat", "seat-1")!!
        val now = restarted(old)
        val sent = send(now, seat)
        assertEquals("one wake, with the recipient's own fixed phrase", listOf(seat to target), woken)
        assertTrue(sent.toString(), sent.getBoolean("hasWakeTarget"))
        assertFalse(sent.toString(), sent.has("warning"))
        assertFalse(sent.toString(), sent.getBoolean("canReceive"))
    }

    @Test fun aCallerWithoutASessionIsWokenAfterARestart() {
        val old = core()
        subscribe(old, session = null)
        // Two restarts in a row: the registration is not lost when nobody called in between.
        val now = restarted(restarted(old))
        send(now, "pair-chat")
        assertEquals(listOf("pair-chat" to target), woken)
    }

    @Test fun aMessageToThePairingWakesItsRegisteredSession() {
        val live = core()
        subscribe(live)
        wall += AiMailbox.LEASE_MS
        assertTrue(send(live, "pair-chat").getBoolean("hasWakeTarget"))
        assertEquals(listOf("pair-chat" to target), woken)
        woken.clear()
        val now = restarted(live)
        send(now, "pair-chat", "k2")
        assertEquals(listOf("pair-chat" to target), woken)
        assertTrue(row(now, "pair-chat").optBoolean("wake"))
    }

    @Test fun theSenderIsNotWokenByItsOwnMessageToItsPairing() {
        val live = core()
        subscribe(live)
        wall += AiMailbox.LEASE_MS
        val sent = send(live, "pair-chat", token = "pair-chat", session = "seat-1")
        assertTrue(woken.isEmpty())
        assertFalse(sent.toString(), sent.getBoolean("hasWakeTarget"))
    }

    @Test fun registeringAWakeTargetIsWrittenToTheMailboxFile() {
        val file = folder.newFile("box.json").also { it.delete() }
        val old = core()
        subscribe(old, wake = null)
        AiMailboxFile.attach(old.mailbox, file) { wall }
        subscribe(old)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!(file.isFile && target.app in file.readText()) && System.nanoTime() < deadline) Thread.sleep(20)
        val now = core()
        AiMailboxFile.attach(now.mailbox, file) { wall }
        send(now, now.mailbox.addressOf("pair-chat", "seat-1")!!)
        assertEquals(listOf(target), woken.map { it.second })
    }

    @Test fun aFollowedConversationIsNudgedAfterARestartBeforeItsNextCall() {
        val old = core()
        assertTrue("Wake target: registered" in old.follow.follow("pair-chat", null, "raw-1", "claude-ai", emptySet(), true)!!)
        val now = restarted(old)
        val sent = send(now, "pair-chat")
        assertEquals(listOf("com.anthropic.claude" to "Trip plan"), bells.map { it.app to it.title })
        assertTrue(sent.toString(), sent.getBoolean("hasWakeTarget"))
        assertFalse(sent.toString(), sent.has("warning"))
        // What the bell looks up from the target it was given has to resolve as well.
        val seat = now.follow.seatKey(bells.single().session)
        assertEquals(LocalAiTools.journalId("raw-1"), seat)
        assertEquals("pair-chat", now.follow.pairingOf(bells.single().session))
        assertEquals("Trip plan", now.follow.titleForSeat(seat, "com.anthropic.claude"))
        assertEquals(1, now.mailbox.unackedIds("pair-chat", seat, now.follow.sessionForSeat(seat)).size)
        // The session's own next call takes its place: still one followed conversation, still its target.
        bells.clear()
        now.follow.follow("pair-chat", null, "raw-1", null, emptySet(), false)
        send(now, "pair-chat", "k2")
        assertEquals(listOf("raw-1"), bells.map { it.session })
    }

    @Test fun aiSendTellsTheTruthAboutAConversationTheBellNudges() {
        val live = core()
        live.follow.follow("pair-chat", null, "raw-1", "claude-ai", emptySet(), true)
        val sent = send(live, "pair-chat")
        assertEquals("the message did start the bell nudge", 1, bells.size)
        assertTrue(sent.toString(), sent.getBoolean("hasWakeTarget"))
        assertFalse(sent.toString(), sent.has("warning"))
        assertTrue(row(live, "pair-chat").optBoolean("wake"))
        // Nobody to wake: the field and the warning say so.
        val none = send(live, "pair-desk", "k2", token = "pair-chat", session = "seat-1")
        assertFalse(none.toString(), none.getBoolean("hasWakeTarget"))
        assertTrue(none.toString(), none.getString("warning").startsWith("queued_not_listening"))
    }

    @Test fun aConversationThatSleptForHoursIsNudgedByAMessage() {
        val old = core()
        old.follow.follow("pair-chat", null, "raw-1", "claude-ai", emptySet(), true)
        val now = restarted(old, offMs = NoticeFollow.SEEN_MS + 60_000)
        send(now, "pair-chat")
        assertEquals(listOf("Trip plan"), bells.map { it.title })
        bells.clear()
        wall += AiMailbox.RETAIN_MS
        val late = send(now, "pair-chat", "k2")
        assertTrue("a session past its 24 hours is gone", bells.isEmpty())
        assertFalse(late.toString(), late.getBoolean("hasWakeTarget"))
    }

    @Test fun aRevokedPairingKeepsNoWakeTarget() {
        val old = core()
        subscribe(old)
        subscribe(old, session = null)
        old.follow.follow("pair-chat", null, "raw-1", "claude-ai", emptySet(), true)
        pairings.removeAll { it.id == "pair-chat" }
        old.mailbox.revoke("pair-chat")
        assertFalse(target.app in old.mailbox.snapshot(wall))
        val now = restarted(old)
        assertTrue(now.follow.wakeTargets(null).isEmpty())
        assertFalse(now.mailbox.anyWakeTarget())
    }

    @Test fun whatIsStoredForAWakeHoldsNoMessageAndNoSessionId() {
        val stored = HashMap<String, String>()
        val spy = object : NoticeStore {
            override fun get(key: String) = stored[key]
            override fun put(key: String, value: String) { stored[key] = value }
        }
        val core = AiNotificationCore(resolver = resolver, ownPackage = { "own" }, sendGate = { null }, onWakeQueued = { _, _ -> },
            mailbox = AiMailbox { wall }, events = NotificationEventGate({ wall }), store = spy, screen = { front }, clock = { wall })
        core.follow.follow("pair-chat", null, "raw-session-id", "claude-ai", emptySet(), true)
        send(core, "pair-chat")
        assertFalse(stored.toString(), "raw-session-id" in stored.toString() || "secret body" in stored.toString())
    }
}
