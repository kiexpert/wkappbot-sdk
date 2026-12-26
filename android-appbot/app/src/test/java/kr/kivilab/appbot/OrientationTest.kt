package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The `where` tool: one read-only call that says what is on the phone and how to use it. */
class OrientationTest {
    private val dir = Files.createTempDirectory("where").toFile()
    private val token = "where-test-token"

    private class Store : TokenStore {
        private var text: String? = null
        override fun read() = text
        override fun legacyToken(): String? = null
        override fun write(json: String): Boolean { text = json; return true }
    }

    private val backend = object : McpBackend {
        var ran = 0
        override val debuggable = false
        override fun gateBypassed() = false
        override fun serverVersion() = "9.9"
        override fun toolList() = JSONArray()
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?): JSONObject {
            ran++
            return McpGateStage.textResult("unknown tool: $name", true)
        }
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir(): File = dir
        override fun phoneFacts() = JSONObject().put("model", "Pixel 6").put("accessibility", true)
            .put("appbotKeyboardActive", false)
    }

    private val registry = ClientRegistry(Store()).also { it.addWithToken(token, "test") }
    private val sessions = McpSessionIds()
    private val dispatcher: McpDispatcher = run {
        val notify = AiNotificationCore(
            resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
            ownPackage = { "kr.kivilab.appbot" }, sendGate = { null }, onWakeQueued = { _, _ -> })
        val log = SessionLog(dir, "where")
        val recorder = McpSessionRecorder(registry, { log }, { _, _, _, _ -> HarnessVerdict("allow") }, { false })
        McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }), recorder, backend)
    }

    private fun rpc(method: String, params: JSONObject, session: String? = null): JSONObject = dispatcher.dispatch(
        JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString(),
        token, sessionHeader = session)!!.getJSONObject("result")

    private fun where(session: String?) = rpc("tools/call", JSONObject().put("name", "where").put("arguments", JSONObject()), session)

    @Test fun toolsListOffersWhereAsReadOnly() {
        val tools = rpc("tools/list", JSONObject()).getJSONArray("tools")
        val found = (0 until tools.length()).map { tools.getJSONObject(it) }.filter { it.getString("name") == "where" }
        assertEquals(1, found.size)
        assertTrue(found[0].getJSONObject("annotations").getBoolean("readOnlyHint"))
        assertEquals("object", found[0].getJSONObject("inputSchema").getString("type"))
    }

    @Test fun whereSaysWhatIsOnThePhoneAndHowToUseIt() {
        val result = where(sessions.open(SessionLog.ownerKey(token)))
        assertFalse(result.toString(), result.getBoolean("isError"))
        val answer = JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals("Pixel 6", answer.getJSONObject("phone").getString("model"))
        assertTrue(answer.getJSONObject("phone").getBoolean("accessibility"))
        assertEquals(McpActionGate.RULES, answer.getString("rules"))
        val next = answer.getJSONArray("next").toString()
        for (step in listOf("skill read on-load", "skill search", "a11y_windows", "a11y_tree", "app_list", "help"))
            assertTrue("$step missing in $next", step in next)
        assertEquals("the dispatcher answers it: no host body runs", 0, backend.ran)
    }

    @Test fun theBriefingStillCarriesTheSameRules() {
        assertTrue(McpActionGate.BRIEFING.startsWith("AppBot on-load briefing"))
        assertTrue(McpActionGate.BRIEFING.endsWith(McpActionGate.RULES))
    }

    /** Release behaviour: `where` is what a lost agent calls first, so it answers with the gate closed; every other read stays refused. */
    @Test fun whereAnswersWithTheGateClosedAndEveryOtherReadIsRefused() {
        registry.gate.listRequired = true
        val session = sessions.open(SessionLog.ownerKey(token))
        val result = where(session)
        assertFalse(result.toString(), result.getBoolean("isError"))
        for (tool in McpActionGate.READ_ONLY_TOOLS) {
            val refused = rpc("tools/call", JSONObject().put("name", tool).put("arguments", JSONObject()), session)
            assertTrue(tool, refused.getBoolean("isError"))
            assertTrue(tool, refused.getJSONArray("content").getJSONObject(0).getString("text").startsWith("REFUSED[skills-lock]"))
        }
        assertEquals(0, backend.ran)
    }

    @Test fun whereAnswersWithNoSessionToo() {
        registry.gate.listRequired = true
        assertFalse(where(null).getBoolean("isError"))
    }

    @Test fun whereNamesOnLoadAsTheNextCallAndExplainsTheGate() {
        val answer = JSONObject(where(sessions.open(SessionLog.ownerKey(token))).getJSONArray("content").getJSONObject(0).getString("text"))
        assertTrue(answer.getJSONArray("next").getString(0).contains("skill read on-load"))
        assertTrue(answer.getString("gate").contains("REFUSED["))
        assertTrue(answer.getJSONObject("toolFamilies").has("screen"))
    }

    @Test fun whereNeedsNoSkillSearchAndArmsNothing() {
        val session = sessions.open(SessionLog.ownerKey(token))
        where(session); where(session)
        val refused = registry.gate.check(session, "a11y_click", JSONObject())
        assertTrue(refused is McpActionGate.Decision.Refuse)
    }
}
