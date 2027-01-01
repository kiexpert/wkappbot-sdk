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
 *  - the first tool call creates one session card keyed `session:<client>:<session id>`;
 *  - the AI app's own session id (`claudeSessionId`) groups one conversation across MCP
 *    reconnects into one card, whether it arrives at initialize or only on tool calls, while the
 *    same session id of another client stays a separate card;
 *  - the card's owner-notice address is the mailbox seat of that session.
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
    private val backend = object : McpBackend {
        override val debuggable = true
        override fun gateBypassed() = true
        override fun serverVersion() = "t"
        override fun toolList() = JSONArray()
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) =
            JSONObject().put("ok", true).put("tool", name)
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir() = dir
    }
    private val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
        McpSessionRecorder(registry, { SessionLog(File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

    @Before fun clearRecorder() = ActivityRecorder.reset()

    private fun sendInitialize(session: String?, client: String?, claudeSid: String? = null) {
        val params = JSONObject()
        if (client != null) {
            val info = JSONObject().put("name", client)
            if (claudeSid != null) info.put("_meta", JSONObject().put("claudeSessionId", claudeSid))
            params.put("clientInfo", info)
        }
        dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize").put("params", params).toString(),
            token, sessionHeader = session)
    }

    private fun sendToolCall(session: String?, name: String, claudeSid: String? = null) {
        val params = JSONObject().put("name", name).put("arguments", JSONObject())
        if (claudeSid != null) params.put("_meta", JSONObject().put("claudeSessionId", claudeSid))
        val reply = dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call").put("params", params).toString(),
            token, sessionHeader = session)!!
        assertTrue("tools/call must answer a result: $reply", reply.has("result"))
        assertTrue("the test backend call succeeds", !reply.getJSONObject("result").optBoolean("isError", false))
    }

    private fun open(client: String?, claudeSid: String? = null): String =
        sessions.open(SessionLog.ownerKey(token)).also { sendInitialize(it, client, claudeSid) }

    private fun cards() = ActivityCardCore.build(emptyList(), emptyList(), ActivityRecorder.sessions())

    @Test fun anInitializedSessionWithNoToolCallIsNotACard() {
        // A verified session that only initialized is remembered but never becomes a card (no orphan/empty cards).
        val session = open("claude-code")
        assertTrue(ActivityRecorder.sessions().isEmpty())
        assertTrue(cards().isEmpty())
        assertTrue(ActivityRecorder.features().isEmpty())
        // It is still a real session number: its first tool call creates exactly one card.
        sendToolCall(session, "core_status")
        val card = cards().single()
        val journal = LocalAiTools.journalId(session)
        assertEquals(ActivityCardCore.sessionKey("claude-code", journal), card.key)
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
        val address = seat.notifyId
        assertNotNull("the registered session has a mailbox address", address)
        val outcome = ActivityNotice.send(notify.mailbox, address, "상태 알려줘", requestId = "notice-1")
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
        assertEquals("session:claude-code:sid-1234", card.key)
        assertEquals("claude-code · 1234", card.title)
        assertEquals("도구 3회 · 최근 브라우저", card.detail)
        // The notice address follows the newest call of that one card.
        assertEquals(notify.ownerRecipient(token, null, LocalAiTools.journalId(second)), seat.notifyId)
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

        val byKey = cards().associateBy { it.key }
        assertEquals(setOf("session:claude-code:sid-77", "session:codex:sid-77"), byKey.keys)
        assertEquals("도구 2회 · 최근 core_status", byKey.getValue("session:claude-code:sid-77").detail)
        assertEquals("도구 1회 · 최근 core_status", byKey.getValue("session:codex:sid-77").detail)
    }
}
