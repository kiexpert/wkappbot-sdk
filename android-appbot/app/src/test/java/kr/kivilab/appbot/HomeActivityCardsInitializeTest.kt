package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Home activity feed through the real McpDispatcher paths:
 *  - an initialize-only connection (no tool call yet) is never a card -- no orphan/empty cards;
 *  - the first tool call creates one session card keyed
 *    `session:<pairing scope>:<client>:<session id>`;
 *  - the AI app's own session id (`claudeSessionId`) groups one conversation across MCP
 *    reconnects into one card, whether it arrives at initialize or only on tool calls, while the
 *    same session id of another client or another authenticated pairing stays a separate card;
 *  - the card's owner-notice target is the mailbox seat of that session bound to its pairing.
 */
class HomeActivityCardsInitializeTest {
    private val dir: File = Files.createTempDirectory("activity-init").toFile()
    private val token = "test-token-0123456789"
    private val registry = ClientRegistry(object : TokenStore {
        private var json: String? = null
        override fun read() = json
        override fun legacyToken(): String? = null
        override fun write(json: String): Boolean { this.json = json; return true }
    }).also { it.addWithToken(token, "tester") }
    private val sessions = McpSessionIds()
    private val notify = AiNotificationCore(
        resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
        ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> })
    private var crashOn: String? = null
    private val backend = object : McpBackend {
        override val debuggable = true
        override fun gateBypassed() = true
        override fun serverVersion() = "t"
        override fun toolList() = JSONArray()
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?): JSONObject {
            if (name == crashOn) throw IllegalStateException("the tool body crashed")
            return JSONObject().put("ok", true).put("tool", name)
        }
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir() = dir
    }
    private val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
        McpSessionRecorder(registry, { SessionLog(File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

    @Before fun clearRecorder() = ActivityRecorder.reset()

    private fun sendInitialize(session: String?, client: String?, claudeSid: String? = null, tok: String = token) {
        val params = JSONObject()
        if (client != null) {
            val info = JSONObject().put("name", client)
            if (claudeSid != null) info.put("_meta", JSONObject().put("claudeSessionId", claudeSid))
            params.put("clientInfo", info)
        }
        dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize").put("params", params).toString(),
            tok, sessionHeader = session)
    }

    private fun sendToolCall(session: String?, name: String, claudeSid: String? = null, tok: String = token) {
        val params = JSONObject().put("name", name).put("arguments", JSONObject())
        if (claudeSid != null) params.put("_meta", JSONObject().put("claudeSessionId", claudeSid))
        val reply = dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call").put("params", params).toString(),
            tok, sessionHeader = session)!!
        assertTrue("tools/call must answer a result: $reply", reply.has("result"))
        assertTrue("the test backend call succeeds", !reply.getJSONObject("result").optBoolean("isError", false))
    }

    private fun open(client: String?, claudeSid: String? = null, tok: String = token): String =
        sessions.open(SessionLog.ownerKey(tok)).also { sendInitialize(it, client, claudeSid, tok) }

    private fun cards() = ActivityCardCore.build(emptyList(), emptyList(), ActivityRecorder.sessions())

    @Test fun aToolThatThrowsStillLeavesItsCardWithTheFailedCall() {
        // #1800 makes a throwing tool answer an is_error tool result; #1805's finally still ends its card call,
        // so the failed call leaves a session card (tool count 1, recent call marked failed) instead of vanishing.
        crashOn = "core_status"
        val session = open("claude-code")
        val params = JSONObject().put("name", "core_status").put("arguments", JSONObject())
        val reply = dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call").put("params", params).toString(),
            token, sessionHeader = session)!!
        crashOn = null
        val result = reply.getJSONObject("result")
        assertTrue("a throwing tool answers an is_error tool result", result.optBoolean("isError", false))
        assertTrue(result.getJSONArray("content").getJSONObject(0).getString("text").startsWith("internal error: IllegalStateException"))
        val card = cards().single()
        assertEquals(ActivityCardCore.Kind.AI_SESSION, card.kind)
        assertEquals("도구 1회 · 최근 core_status", card.detail)
        val seat = ActivityRecorder.sessions().single()
        assertEquals(1, seat.toolCount)
        assertEquals(1, seat.recent.size)
        assertTrue("the failed call is noted as an error", !seat.recent[0].ok)
    }

    @Test fun anInitializedSessionWithNoToolCallIsNotACard() {
        // A verified session that only initialized is remembered but never becomes a card (no orphan/empty cards).
        val session = open("claude-code")
        assertTrue(ActivityRecorder.sessions().isEmpty())
        assertTrue(cards().isEmpty())
        assertTrue(ActivityRecorder.features().isEmpty())
        // It is still a real session number: its first tool call creates exactly one card.
        sendToolCall(session, "core_status")
        val card = cards().single()
        val seat = ActivityRecorder.sessions().single()
        val journal = LocalAiTools.journalId(session)
        assertEquals(ActivityCardCore.sessionKey(seat.scope, "claude-code", journal), card.key)
        assertTrue("the key carries the pairing scope, client and session id", card.key.startsWith("session:p"))
        assertEquals("the scope is the whole SHA-256 hex (p + 64), never cut by the display sanitizer", 65, seat.scope.length)
        assertTrue("the card key contains the full scope", card.key.contains(seat.scope))
        assertEquals(ActivityCardCore.Kind.AI_SESSION, card.kind)
        assertEquals("claude-code · ${journal.takeLast(4)}", card.title)
        assertEquals("방금 사용", card.state)
        assertEquals("도구 1회 · 최근 core_status", card.detail)
        assertTrue(ActivityRecorder.features().isEmpty())
    }

    @Test fun anUnverifiedOrAbsentSessionCreatesNoSeatAndNoCard() {
        sendInitialize(null, "claude-code")
        sendInitialize("0123456789abcdef0123456789abcdef", "claude-code") // a number this owner was not issued
        sendToolCall(null, "core_status")
        assertTrue(ActivityRecorder.sessions().isEmpty())
        assertTrue(cards().isEmpty())
    }

    @Test fun theCardCarriesTheMailboxAddressOfItsSessionForTheOwnerNoticeBox() {
        val session = open("claude-code")
        sendToolCall(session, "core_status")
        val seat = ActivityRecorder.sessions().single()
        val key = ActivityCardCore.sessionKey(seat)
        val target = ActivityRecorder.noticeTarget(key)
        assertNotNull("the registered session has a verified notice target", target)
        assertEquals(registry.pairingIdFor(token), target!!.owner)
        assertEquals(LocalAiTools.journalId(session), target.session)
        val outcome = ActivityNotice.send(notify.mailbox, target, "상태 알려줘", requestId = "notice-1")
        assertTrue("owner notice is queued: $outcome", outcome is ActivityNotice.Outcome.Sent)
        val pairing = registry.pairingIdFor(token)!!
        val got = notify.mailbox.collect(pairing, LocalAiTools.journalId(session))
        assertEquals(listOf("상태 알려줘"), got.map { it.text })
    }

    @Test fun theSameClaudeSessionIdAcrossMcpReconnectsStaysOneCard() {
        // First MCP connection of a Claude conversation: initialize names the app session id.
        val first = open("claude-code", claudeSid = "sid-1234")
        sendToolCall(first, "core_status")
        // The client reconnects: a NEW MCP session number, the same AI conversation id.
        val second = open("claude-code", claudeSid = "sid-1234")
        sendToolCall(second, "core_status")
        sendToolCall(second, "browser_open")
        val all = ActivityRecorder.sessions()
        assertEquals(1, all.size)
        val seat = all.single()
        assertEquals("claude-code", seat.client)
        assertEquals("sid-1234", seat.sessionId)
        assertEquals(3, seat.toolCount)
        assertEquals("브라우저", seat.lastTool)
        val card = cards().single()
        assertEquals(ActivityCardCore.sessionKey(seat.scope, "claude-code", "sid-1234"), card.key)
        assertEquals("claude-code · 1234", card.title)
        assertEquals("도구 3회 · 최근 브라우저", card.detail)
        // The notice target follows the newest connection of that one card (its own mailbox seat).
        assertEquals(LocalAiTools.journalId(second), ActivityRecorder.noticeTarget(card.key)?.session)
    }

    @Test fun aClaudeSessionIdSentOnlyOnToolCallsStillGroupsAndAnotherClientStaysSeparate() {
        val a = open("claude-code")
        // Initialize carried no session id; Claude sends it in each tool call's _meta.
        sendToolCall(a, "core_status", claudeSid = "sid-77")
        val b = open("claude-code")
        sendToolCall(b, "core_status", claudeSid = "sid-77")
        // Another client using the same session id text is its own card.
        val other = open("codex", claudeSid = "sid-77")
        sendToolCall(other, "core_status", claudeSid = "sid-77")

        val cards = cards()
        assertEquals(2, cards.size)
        val byClient = cards.associateBy { card ->
            // title ends with the session tail; the client is part of the key between the pairing scope and the session id.
            ActivityRecorder.sessions().first { ActivityCardCore.sessionKey(it) == card.key }.client
        }
        assertEquals(setOf("claude-code", "codex"), byClient.keys)
        assertEquals("도구 2회 · 최근 core_status", byClient.getValue("claude-code").detail)
        assertEquals("도구 1회 · 최근 core_status", byClient.getValue("codex").detail)
    }

    @Test fun twoPairingsDeclaringTheSameClientAndSessionIdStaySeparateAndNeverShareANoticeSeat() {
        val tokenOne = "pair-token-one-0123456789"
        val tokenTwo = "pair-token-two-0123456789"
        registry.addWithToken(tokenOne, "one")
        registry.addWithToken(tokenTwo, "two")
        val s1 = open("claude-code", claudeSid = "sid-same", tok = tokenOne)
        sendToolCall(s1, "core_status", claudeSid = "sid-same", tok = tokenOne)
        val s2 = open("claude-code", claudeSid = "sid-same", tok = tokenTwo)
        sendToolCall(s2, "core_status", claudeSid = "sid-same", tok = tokenTwo)

        val seats = ActivityRecorder.sessions()
        assertEquals("same client/sid under two pairings must be two cards", 2, seats.size)
        assertTrue(seats[0].scope != seats[1].scope)
        val cards = cards()
        assertEquals(2, cards.size)
        assertTrue(cards[0].key != cards[1].key)
        val pairOne = registry.pairingIdFor(tokenOne)!!
        val pairTwo = registry.pairingIdFor(tokenTwo)!!
        val seatOne = seats.first { it.notifyOwner == pairOne }
        val seatTwo = seats.first { it.notifyOwner == pairTwo }
        assertEquals(LocalAiTools.journalId(s1), seatOne.notifySession)
        assertEquals(LocalAiTools.journalId(s2), seatTwo.notifySession)

        // The owner notice on card one reaches only pairing one's session seat, never pairing two's.
        val targetOne = ActivityRecorder.noticeTarget(ActivityCardCore.sessionKey(seatOne))!!
        assertTrue(ActivityNotice.send(notify.mailbox, targetOne, "one 전용", requestId = "p1") is ActivityNotice.Outcome.Sent)
        assertEquals(listOf("one 전용"), notify.mailbox.collect(pairOne, LocalAiTools.journalId(s1)).map { it.text })
        assertTrue(notify.mailbox.collect(pairTwo, LocalAiTools.journalId(s2)).isEmpty())
        assertTrue(notify.mailbox.collect(pairOne, LocalAiTools.journalId(s2)).isEmpty())
        // A target of card one cannot be used with pairing two's seat binding.
        val cross = targetOne.copy(recipientId = ActivityRecorder.noticeTarget(ActivityCardCore.sessionKey(seatTwo))!!.recipientId)
        assertEquals(ActivityNotice.Outcome.Failed("stale_seat"), ActivityNotice.send(notify.mailbox, cross, "교차 시도"))
    }
}
