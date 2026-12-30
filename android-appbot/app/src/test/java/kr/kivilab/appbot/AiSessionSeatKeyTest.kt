package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The inter-AI mailbox through the real dispatcher: one MCP session is one recipient (the same seat key at initialize, ai_recv, ai_send,
 * ai_ack and the inbox on tool results), a message for the subscribed seat rides on the next tool result, a session never reads its own
 * note back from the pairing seat, and notices addressed to the raw MCP session still ride along.
 */
class AiSessionSeatKeyTest {
    private val dir: File = Files.createTempDirectory("notif-seat").toFile()
    private val tokenClaude = "token-claude-0123456789"
    private val tokenDot = "token-dot-9876543210"
    private val registry = ClientRegistry(object : TokenStore {
        private var json: String? = null
        override fun read() = json
        override fun legacyToken(): String? = null
        override fun write(json: String): Boolean { this.json = json; return true }
    }).also { it.addWithToken(tokenClaude, "Claude"); it.addWithToken(tokenDot, "Dot") }
    private val sessions = McpSessionIds()
    private val notify = AiNotificationCore(
        resolver = object : PairingResolver {
            override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task)
            override fun registered() = registry.list().map { AiPairing(it.pairingId, it.name) }
        },
        ownPackage = { "kr.kivilab.appbot.debug" }, sendGate = { null }, onWakeQueued = { _, _ -> })
    private val backend = object : McpBackend {
        override val debuggable = true
        override fun gateBypassed() = true
        override fun serverVersion() = "t"
        override fun toolList() = JSONArray()
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) =
            McpGateStage.textResult("ran", false)
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir() = dir
    }
    private val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
        McpSessionRecorder(registry, { SessionLog(File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

    private fun initialize(token: String, client: String = "caller"): String {
        val s = sessions.open(SessionLog.ownerKey(token))
        dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
            .put("params", JSONObject().put("clientInfo", JSONObject().put("name", client))).toString(), token, sessionHeader = s)
        return s
    }

    private fun tool(token: String, session: String, name: String, args: JSONObject = JSONObject()): JSONObject {
        val reply = dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call")
            .put("params", JSONObject().put("name", name).put("arguments", args)).toString(), token, sessionHeader = session)!!
        return reply.getJSONObject("result")
    }

    private fun payload(result: JSONObject) = JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"))

    private fun recipients(token: String, session: String): List<JSONObject> =
        payload(tool(token, session, "ai_list")).getJSONArray("recipients").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

    @Test fun oneSessionIsOneRecipientAndIsMarkedAsSelf() {
        val claude = initialize(tokenClaude)
        tool(tokenClaude, claude, "ai_recv", JSONObject().put("timeoutMs", 0))
        val mine = recipients(tokenClaude, claude).filter { it.getString("name").startsWith("Claude") }
        // The pairing's own seat plus exactly ONE seat for this MCP session — initialize and ai_recv share the same seat key.
        assertEquals(mine.map { it.getString("name") }.toString(), 2, mine.size)
        val self = mine.single { it.optBoolean("isSelf") }
        assertTrue("isSelf marks the session seat: ${self.getString("name")}", self.getString("name").startsWith("Claude · caller ("))
        assertTrue("the session seat is the one receiving", self.getBoolean("canReceive"))
        assertEquals(1, mine.count { it.optBoolean("isSelf") })
    }

    @Test fun aMessageForTheSubscribedSeatRidesOnTheNextToolResult() {
        val claude = initialize(tokenClaude)
        tool(tokenClaude, claude, "ai_recv", JSONObject().put("timeoutMs", 0))
        val dot = initialize(tokenDot, "dot")
        tool(tokenDot, dot, "ai_recv", JSONObject().put("timeoutMs", 0))
        val claudeSeat = recipients(tokenClaude, claude).single { it.getString("name").contains("· caller") }.getString("recipientId")
        val sent = payload(tool(tokenDot, dot, "ai_send", JSONObject().put("recipientId", claudeSeat).put("text", "hello claude").put("requestId", "r1")))
        assertTrue(sent.toString(), sent.getBoolean("ok"))
        val inbox = tool(tokenClaude, claude, "a11y_windows").optJSONArray("inbox")
        assertNotNull("a message for the subscribed seat rides on the next tool result", inbox)
        assertEquals("hello claude", inbox!!.getJSONObject(0).getString("text"))
    }

    @Test fun aSessionNeverReadsItsOwnNoteBackFromThePairingSeat() {
        val claude = initialize(tokenClaude)
        tool(tokenClaude, claude, "ai_recv", JSONObject().put("timeoutMs", 0))
        val pairingSeat = recipients(tokenClaude, claude).single { it.getString("name") == "Claude" }.getString("recipientId")
        val sent = payload(tool(tokenClaude, claude, "ai_send", JSONObject().put("recipientId", pairingSeat).put("text", "to myself").put("requestId", "self1")))
        assertTrue(sent.toString(), sent.getBoolean("ok"))
        val inbox = tool(tokenClaude, claude, "a11y_windows").optJSONArray("inbox")
        assertTrue("own note must not come back to the same session: $inbox", inbox == null || inbox.length() == 0)
    }

    @Test fun aNoticeForTheRawSessionStillRidesOnTheNextToolResult() {
        val claude = initialize(tokenClaude)
        val pairing = registry.withNamed(tokenClaude) { it.id }!!
        notify.mailbox.notice(pairing, claude, "task_done", "task t1 done")
        val inbox = tool(tokenClaude, claude, "a11y_windows").optJSONArray("inbox")
        assertNotNull("a notice addressed to the raw session id rides along", inbox)
        assertEquals("task_done", inbox!!.getJSONObject(0).getString("kind"))
    }
}
