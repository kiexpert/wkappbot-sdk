package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * One MCP session is one recipient seat (keyed by its journal id everywhere: initialize, ai_recv/ai_send/ai_ack, and the tool-result inbox),
 * a note a session sends to its own pairing never bounces back into its inbox, and ai_send says at once when nobody is listening.
 */
class AiNotificationDeliveryTest {
    private val tokenA = "token-a-0123456789abcd"
    private val tokenB = "token-b-0123456789abcd"
    private val a = AiPairing("pair-a", "ChatGPT")
    private val b = AiPairing("pair-b", "Quiet")
    private val registry = ClientRegistry(object : TokenStore {
        private var json: String? = null
        override fun read() = json
        override fun legacyToken(): String? = null
        override fun write(json: String): Boolean { this.json = json; return true }
    }).also { it.addWithToken(tokenA, "chatgpt"); it.addWithToken(tokenB, "quiet") }
    private val dir = java.nio.file.Files.createTempDirectory("delivery").toFile()
    private val sessions = McpSessionIds()
    private var now = 0L
    private val notify = AiNotificationCore(
        resolver = object : PairingResolver {
            override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = when (token) {
                tokenA -> task(a)
                tokenB -> task(b)
                else -> null
            }
            override fun registered() = listOf(a, b)
        },
        ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> }, mailbox = AiMailbox { now },
    )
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
        McpSessionRecorder(registry, { SessionLog(java.io.File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

    private fun open(token: String) = sessions.open(SessionLog.ownerKey(token))
    private fun dispatch(token: String, session: String, method: String, params: JSONObject) =
        dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString(),
            token, sessionHeader = session)!!
    private fun init(token: String, session: String, client: String) =
        dispatch(token, session, "initialize", JSONObject().put("clientInfo", JSONObject().put("name", client)))
    private fun tool(token: String, session: String, name: String, args: JSONObject = JSONObject()) =
        dispatch(token, session, "tools/call", JSONObject().put("name", name).put("arguments", args))
    private fun body(reply: JSONObject) =
        JSONObject(reply.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text"))
    private fun result(reply: JSONObject) = reply.getJSONObject("result")
    private fun rows(reply: JSONObject) = body(reply).getJSONArray("recipients").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
    private fun send(token: String, session: String, to: String, text: String, request: String) = body(tool(token, session, "ai_send",
        JSONObject().put("recipientId", to).put("text", text).put("requestId", request)))
    private fun status(token: String, session: String, id: String) = body(tool(token, session, "ai_status", JSONObject().put("messageId", id)))
    private fun readOnLoad(token: String, session: String) =
        tool(token, session, "wkappbot_cli", JSONObject().put("args", JSONArray().put("skill").put("read").put("on-load")))

    @Test fun oneSessionIsOneRecipientAndItsOwnPairingNoteNeverBouncesIntoItsInbox() {
        val sA = open(tokenA)
        init(tokenA, sA, "chatgpt-web")
        val before = rows(tool(tokenA, sA, "ai_list"))
        assertEquals("one session, one recipient row", 1, before.count { " (" in it.getString("name") })
        val mine = before.filter { it.getString("name").startsWith("ChatGPT · chatgpt-web") }
        assertEquals(1, mine.size)
        assertTrue("isSelf marks the session seat", mine[0].getBoolean("isSelf"))
        assertFalse("the pairing row is no longer self when the session has its own seat",
            before.single { it.getString("name") == "ChatGPT" }.optBoolean("isSelf"))
        val pairingId = before.single { it.getString("name") == "ChatGPT" }.getString("recipientId")

        // subscribing (ai_recv) must not add a second, raw-session ghost row for the same session
        readOnLoad(tokenA, sA)
        assertTrue(body(tool(tokenA, sA, "ai_recv", JSONObject().put("timeoutMs", 0))).getBoolean("ok"))
        val after = rows(tool(tokenA, sA, "ai_list"))
        assertEquals("no ghost duplicate once subscribed", 1, after.count { " (" in it.getString("name") })
        val mineAfter = after.filter { it.getString("name").startsWith("ChatGPT · chatgpt-web") }
        assertEquals(1, mineAfter.size)
        assertTrue(mineAfter[0].getBoolean("canReceive"))

        // a note to the shared pairing seat must not come back to the sending session's own inbox
        val sent = send(tokenA, sA, pairingId, "for the other chat", "k-own")
        assertTrue(sent.getBoolean("ok"))
        assertTrue("the sender's own polling session makes the pairing seat listen", sent.getBoolean("canReceive"))
        assertEquals("queued", sent.getString("state"))
        assertFalse("own note must not bounce back", "for the other chat" in result(tool(tokenA, sA, "a11y_tree")).toString())

        // another session of the same pairing does receive it on its next tool result
        val sA2 = open(tokenA)
        init(tokenA, sA2, "chatgpt-phone")
        val inbox = result(tool(tokenA, sA2, "a11y_tree")).getJSONArray("inbox")
        assertEquals("for the other chat", inbox.getJSONObject(0).getString("text"))
    }

    @Test fun aSilentRecipientIsFlaggedAtSendTimeAndStatusTellsFetchedFromAcknowledged() {
        val sA = open(tokenA)
        init(tokenA, sA, "chatgpt-web")
        val quietId = rows(tool(tokenA, sA, "ai_list")).single { it.getString("name") == "Quiet" }.getString("recipientId")
        val sent = send(tokenA, sA, quietId, "hello quiet", "k-quiet")
        assertTrue(sent.getBoolean("ok"))
        assertEquals("queued", sent.getString("state"))
        assertFalse("nobody is listening", sent.getBoolean("canReceive"))
        assertFalse(sent.getBoolean("hasWakeTarget"))
        assertTrue(sent.optString("warning"), sent.optString("warning").startsWith("queued_not_listening"))
        val id = sent.getString("messageId")

        val sB = open(tokenB)
        init(tokenB, sB, "quiet-client")
        val before = status(tokenA, sA, id)
        assertEquals("queued", before.getString("state"))
        assertFalse(before.getBoolean("fetched"))

        // the recipient never calls ai_recv: the message rides on its next ordinary tool result
        val got = result(tool(tokenB, sB, "a11y_tree")).getJSONArray("inbox")
        assertEquals("hello quiet", got.getJSONObject(0).getString("text"))
        val fetched = status(tokenA, sA, id)
        assertEquals("fetched but not acknowledged is still queued", "queued", fetched.getString("state"))
        assertTrue(fetched.getBoolean("fetched"))

        val ack = body(tool(tokenB, sB, "ai_ack", JSONObject().put("messageId", got.getJSONObject(0).getString("messageId"))))
        assertEquals("delivered", ack.getString("state"))
        val done = status(tokenA, sA, id)
        assertEquals("delivered", done.getString("state"))
        assertTrue(done.getBoolean("fetched"))
    }

    @Test fun aSubscribedSeatIsListeningAndItsMessageRidesOnTheNextToolResult() {
        val sB = open(tokenB)
        init(tokenB, sB, "quiet-client")
        readOnLoad(tokenB, sB)
        assertTrue(body(tool(tokenB, sB, "ai_recv", JSONObject().put("timeoutMs", 0))).getBoolean("ok"))
        val seat = rows(tool(tokenB, sB, "ai_list")).single { it.optBoolean("isSelf") }
        assertEquals("Quiet · quiet-client", seat.getString("name").substringBefore(" ("))
        assertTrue(seat.getBoolean("canReceive"))

        val sA = open(tokenA)
        init(tokenA, sA, "chatgpt-web")
        val sent = send(tokenA, sA, seat.getString("recipientId"), "to the subscribed seat", "k-seat")
        assertTrue(sent.getBoolean("ok"))
        assertTrue(sent.getBoolean("canReceive"))
        assertFalse("a listening recipient carries no warning", sent.has("warning"))
        assertEquals("queued", sent.getString("state"))

        val got = result(tool(tokenB, sB, "a11y_tree")).getJSONArray("inbox")
        assertEquals("to the subscribed seat", got.getJSONObject(0).getString("text"))
        assertEquals("delivered", body(tool(tokenB, sB, "ai_ack", JSONObject().put("messageId", got.getJSONObject(0).getString("messageId")))).getString("state"))
    }
}
