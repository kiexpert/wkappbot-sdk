package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** An isolated diagnostic only reads: it must not be able to put the owner's card on the phone. */
class McpIsolatedCardTest {
    private val dir: File = Files.createTempDirectory("isolated").toFile()
    private val asked = ArrayList<OwnerAsk?>()
    private val named = OwnerAsk("digest", "claude.ai")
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
        override fun callToolAsking(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?, ownerAsk: OwnerAsk?, screenMetaAllowed: Boolean): JSONObject {
            asked.add(ownerAsk)
            return McpGateStage.textResult("ran", false)
        }
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir() = dir
    }
    private val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
        McpSessionRecorder(registry, { SessionLog(File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

    private fun gitStatus(isolated: Boolean) {
        val params = JSONObject().put("name", "wkappbot_cli").put("arguments", JSONObject().put("args", JSONArray(listOf("git", "status"))))
        if (isolated) params.put("_meta", JSONObject().put(McpIsolatedDiagnostic.META, true))
        val session = sessions.open(SessionLog.ownerKey(token))
        dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call").put("params", params).toString(),
            token, sessionHeader = session, ownerAsk = named)
    }

    @Test fun anIsolatedStatusCannotRaiseTheOwnersCardAndAPlainOneStillCan() {
        gitStatus(isolated = true)
        gitStatus(isolated = false)
        assertEquals(listOf(null, named), asked)
    }
}
