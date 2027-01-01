package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The 대기 card of an AI session comes from the real initialize path (McpDispatcher): a verified
 * MCP session that has only initialized -- no tools/call yet -- already has its seat on the home
 * activity cards, and a request that is not a verified session never creates one.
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
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) = JSONObject()
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir() = dir
    }
    private val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
        McpSessionRecorder(registry, { SessionLog(File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

    @Before fun clearRecorder() = ActivityRecorder.reset()

    private fun sendInitialize(session: String?, client: String?) {
        val params = JSONObject()
        if (client != null) params.put("clientInfo", JSONObject().put("name", client))
        dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize").put("params", params).toString(),
            token, sessionHeader = session)
    }

    private fun cards() = ActivityCardCore.build(emptyList(), emptyList(), ActivityRecorder.sessions())

    @Test fun anInitializedSessionWithNoToolCallAlreadyShowsItsQueuedCard() {
        // The phone mints a session id for the authenticated initialize and hands it to the dispatcher.
        val session = sessions.open(SessionLog.ownerKey(token))
        sendInitialize(session, "claude-code")
        val card = cards().single()
        assertEquals(ActivityCardCore.sessionKey(LocalAiTools.journalId(session)), card.key)
        assertEquals(ActivityCardCore.Kind.AI_SESSION, card.kind)
        assertEquals("claude-code", card.title)
        assertEquals("대기", card.state)
        assertEquals("도구 0회", card.detail)
        // A session card is not a button, and initialize alone touches no feature seat.
        assertNull(ActivityCardCore.tapSlot(card))
        assertTrue(ActivityRecorder.features().isEmpty())
    }

    @Test fun anUnverifiedOrAbsentSessionDoesNotCreateASeat() {
        sendInitialize(null, "claude-code")
        sendInitialize("0123456789abcdef0123456789abcdef", "claude-code") // a number this owner was not issued
        assertTrue(cards().isEmpty())
    }
}
