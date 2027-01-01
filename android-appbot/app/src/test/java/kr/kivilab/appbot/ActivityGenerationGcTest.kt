package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Connection generations are tied to the live MCP session number's issuance lifetime
 * ([McpSessionIds.open]/[McpSessionIds.generationOf]): an expired or evicted old number has no
 * generation, its later calls are rejected before any card recording, and it can never overwrite
 * the newest connection's owner-notice address. No size-cap reset can hand an old number a new
 * generation.
 */
class ActivityGenerationGcTest {
    private var now = 100_000L
    private val dir: File = Files.createTempDirectory("activity-gc").toFile()
    private val token = "test-token-gc-0123456789"
    private val registry = ClientRegistry(object : TokenStore {
        private var json: String? = null
        override fun read() = json
        override fun legacyToken(): String? = null
        override fun write(json: String): Boolean { this.json = json; return true }
    }).also { it.addWithToken(token, "tester") }
    private val sessions = McpSessionIds(clock = { now })
    private val notify = AiNotificationCore(
        resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
        ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> })
    private val backend = object : McpBackend {
        override val debuggable = true
        override fun gateBypassed() = true
        override fun serverVersion() = "t"
        override fun toolList() = JSONArray()
        override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?) =
            JSONObject().put("ok", true)
        override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
        override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
        override fun coreBudget(request: String): String? = null
        override fun filesDir() = dir
    }
    private val dispatcher = McpDispatcher(registry, sessions, notify, LocalAiTools(sessions::isLocal, { "host" }),
        McpSessionRecorder(registry, { SessionLog(File(dir, "log"), "t") }, { _, _, _, _ -> HarnessVerdict("allow") }, { false }), backend)

    @Before fun clearRecorder() = ActivityRecorder.reset()

    private fun open(client: String, sid: String): String =
        sessions.open(SessionLog.ownerKey(token)).also { session ->
            val info = JSONObject().put("name", client).put("_meta", JSONObject().put("claudeSessionId", sid))
            dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
                .put("params", JSONObject().put("clientInfo", info)).toString(), token, sessionHeader = session)
        }

    private fun dispatchTool(session: String?, name: String): JSONObject {
        val params = JSONObject().put("name", name).put("arguments", JSONObject())
        return dispatcher.dispatch(JSONObject().put("jsonrpc", "2.0").put("id", 3).put("method", "tools/call")
            .put("params", params).toString(), token, sessionHeader = session)!!
    }

    private fun call(session: String, name: String) {
        val reply = dispatchTool(session, name)
        assertTrue("tools/call must answer a result: $reply", reply.has("result"))
        assertFalse(reply.getJSONObject("result").optBoolean("isError", false))
    }

    @Test fun anExpiredSessionNumberIsRefusedAndCannotOverwriteTheLatestAddress() {
        val old = open("claude-code", "sid-gc")
        call(old, "core_status")
        val key = ActivityRecorder.sessions().single().let { ActivityCardCore.sessionKey(it) }
        val oldTarget = ActivityRecorder.noticeTarget(key)!!
        assertEquals(LocalAiTools.journalId(old), oldTarget.session)
        val oldGen = sessions.generationOf(old)!!

        // Reconnect a moment later: a new number with a higher generation and its own mailbox seat.
        now += 10_000
        val newer = open("claude-code", "sid-gc")
        call(newer, "core_status")
        val newerGen = sessions.generationOf(newer)!!
        assertTrue("a reconnect's number gets a newer generation", newerGen > oldGen)
        val latest = ActivityRecorder.noticeTarget(key)!!
        assertEquals(LocalAiTools.journalId(newer), latest.session)
        val countBefore = ActivityRecorder.sessions().single().toolCount

        // Time passes: the old number expires while the newer number is still live (same TTL, issued later).
        now += McpSessionIds.TTL_MS - 10_000 + 1
        assertNull("expired old number has no generation (GC)", sessions.generationOf(old))
        assertNotNull("the newer number is still live", sessions.generationOf(newer))

        // A call with the expired old number is rejected before any card recording: no count, no address change.
        val refused = dispatchTool(old, "browser_open")
        assertTrue("old session call must be an error: $refused", refused.has("error") && !refused.has("result"))
        assertEquals(latest, ActivityRecorder.noticeTarget(key))
        assertEquals(countBefore, ActivityRecorder.sessions().single().toolCount)

        // The live newer number still runs and keeps the same latest address.
        call(newer, "browser_open")
        assertEquals(latest, ActivityRecorder.noticeTarget(key))
        assertEquals(countBefore + 1, ActivityRecorder.sessions().single().toolCount)
    }

    private class MemoryStore : McpSessionIds.Store {
        var kept: String? = null
        override fun load() = kept
        override fun save(text: String) { kept = text }
    }

    @Test fun generationIsPersistedSoALateUsedOlderNumberNeverBeatsTheNewerOneAfterRestart() {
        val store = MemoryStore()
        val ids1 = McpSessionIds(clock = { now }, store = store)
        val owner = SessionLog.ownerKey(token)
        val a = ids1.open(owner)          // A issued first (older generation)
        val b = ids1.open(owner)          // B reconnects (newer generation)
        // A is used late: its LRU position becomes newest, which is all the old file format stored.
        assertTrue(ids1.check(owner, a))
        ids1.bindClient(a, "claude")      // triggers keep(): file order is now B then A
        val saved = store.kept!!
        val lines = saved.lines().filter { it.isNotBlank() }
        assertEquals(2, lines.size)
        assertTrue("B (gen 2) is saved first and late-used A (gen 1) last: ${lines}", lines.first().endsWith(" 2") && lines.last().endsWith(" 1"))
        // Restart: a fresh registry-like McpSessionIds over the same stored text.
        val ids2 = McpSessionIds(clock = { now }, store = store)
        val genA = ids2.generationOf(a)!!
        val genB = ids2.generationOf(b)!!
        assertEquals(1L, genA)
        assertEquals(2L, genB)
        assertTrue("B stays newer than late-used A after restart", genB > genA)
        // A new number issued after the restart is newer than every restored generation.
        assertEquals(3L, ids2.generationOf(ids2.open(owner)))
    }

    @Test fun aLegacyFileWithoutGenerationRestoresConservativelyAtGenerationZero() {
        val store = MemoryStore()
        val ids1 = McpSessionIds(clock = { now }, store = store)
        val owner = SessionLog.ownerKey(token)
        val a = ids1.open(owner)
        ids1.bindClient(a, "claude")
        // Old format: hash, expiry, owner, client -- no generation column.
        val legacy = store.kept!!.lines().filter { it.isNotBlank() }.joinToString("\n") { line ->
            line.split(' ').take(4).joinToString(" ")
        }
        val legacyStore = MemoryStore().also { it.kept = legacy }
        val restored = McpSessionIds(clock = { now }, store = legacyStore)
        assertEquals("the legacy session number is still live", "claude", restored.clientOf(a))
        assertEquals("no generation is promoted from a legacy line (fail-closed)", 0L, restored.generationOf(a))
        // The next freshly issued number still gets a real generation above the legacy zero.
        assertEquals(1L, restored.generationOf(restored.open(owner)))
    }

    @Test fun generationsStayMonotonicAcrossManyIssuedNumbersWithNoCapReset() {
        // Issuing far more numbers than the old 2048-entry map ever held never resets the generation counter,
        // and the very first live number still has its lower generation.
        val first = sessions.open(SessionLog.ownerKey(token))
        val firstGen = sessions.generationOf(first)!!
        var live = first
        repeat(3_000) { live = sessions.open(SessionLog.ownerKey(token)) }
        val lastGen = sessions.generationOf(live)!!
        assertTrue("last generation must keep climbing: $firstGen -> $lastGen", lastGen > firstGen + 2_000)
        // The first number was trimmed away by the owner cap long ago: it has no generation, not a fresh one.
        assertNull(sessions.generationOf(first))
        // An unknown made-up number never gets a generation either (fail-closed generation 0 at the dispatcher).
        assertNull(sessions.generationOf("0123456789abcdef0123456789abcdef"))
        assertEquals(0L, sessions.generationOf("0123456789abcdef0123456789abcdef") ?: 0L)
    }
}
