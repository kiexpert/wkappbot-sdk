package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The session transcript (the phone AI's "script") is written as the calls happen: the guard reads only the tail of
 * the session file, a restart after a large file continues the parent chain from its last row, the newest rotation is
 * picked by number, and a tool that throws still leaves its tool_result row behind. All names and numbers are made up.
 */
class SessionTranscriptRealtimeTest {
    private val dir: File = Files.createTempDirectory("realtime").toFile()
    private val root = File(dir, "sessions")
    private val token = "test-token-0123456789"
    private var kept: String? = null
    private var tick = 1_700_000_000_000L

    private fun caller(client: String = "com.example.ai") =
        Caller(client, "1", null, null, null, "owner000000000001", client)

    private fun fileOf(c: Caller, sid: String) = File(File(root, c.folder), "$sid.jsonl")

    private fun rows(f: File) = f.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }

    private fun contentOf(row: JSONObject): JSONObject =
        row.getJSONObject("message").getJSONArray("content").getJSONObject(0)

    // ---- ① recent(): the guard reads the tail, not the whole file --------------------------------------------------

    @Test fun recentReturnsTheLastRowsFromTheTailAcrossBigKoreanRows() {
        var n = 0
        val log = SessionLog(root, "t", maxBytes = 64L * 1024 * 1024, clock = { tick += 5; tick }, newUuid = { "u${n++}" })
        val c = caller()
        val sid = "sess-recent"
        log.recordInit(c, sid, "2025-11-25", JSONObject().put("name", "com.example.ai"))
        for (i in 1..40) log.recordText(c, sid, "assistant", "행 $i 우리말 테스트 " + "가나다라마바사 ".repeat(40))
        // one row far larger than the first 64 KiB tail window, then the last row
        log.recordText(c, sid, "assistant", "BIG " + "한글".repeat(120_000))
        log.recordText(c, sid, "user", "마지막 행")

        val all = rows(fileOf(c, sid))
        assertTrue("the file is well over one tail window", fileOf(c, sid).length() > 300_000)

        val recent = log.recent(c, sid, 20)
        assertEquals(20, recent.size)
        assertEquals(all.takeLast(20).map { it.getString("uuid") }, recent.map { it.getString("uuid") })
        assertEquals("마지막 행", contentOf(recent.last()).getString("text"))
        // the big row right before the last one comes back whole
        assertEquals("BIG " + "한글".repeat(120_000), contentOf(recent[recent.size - 2]).getString("text"))
        assertEquals(all.last().getString("uuid"), log.recent(c, sid, 1).single().getString("uuid"))
    }

    @Test fun recentStillReadsALastRowWithNoTrailingNewline() {
        val log = SessionLog(root, "t", maxBytes = 64L * 1024 * 1024, clock = { tick += 5; tick })
        val c = caller()
        val sid = "sess-partial"
        log.recordText(c, sid, "assistant", "첫 행")
        val f = fileOf(c, sid)
        // a row whose trailing newline never reached the file (crash mid-append)
        f.appendText(JSONObject().put("type", "user").put("uuid", "tail-1").put("parentUuid", "x").put("sessionId", sid)
            .put("timestamp", "2027-01-01T00:00:00.000Z").put("message", JSONObject().put("role", "user").put("content",
                JSONArray().put(JSONObject().put("type", "text").put("text", "끝 행")))).toString())
        val recent = log.recent(c, sid, 5)
        assertEquals(2, recent.size)
        assertEquals("끝 행", contentOf(recent.last()).getString("text"))
    }

    // ---- ② lastLineUuid(): a restart after a big file continues the chain from the last row -------------------------

    @Test fun aRestartAfterABigFileContinuesTheChainFromTheLastRow() {
        var n = 0
        val first = SessionLog(root, "t", maxBytes = 64L * 1024 * 1024, clock = { tick += 5; tick }, newUuid = { "a${n++}" })
        val c = caller()
        val sid = "sess-big-restart"
        first.recordInit(c, sid, "2025-11-25", null)
        first.recordText(c, sid, "assistant", "row1 " + "가".repeat(60_000))
        first.recordText(c, sid, "assistant", "row2 " + "나".repeat(60_000))
        first.recordText(c, sid, "user", "last")
        assertTrue(fileOf(c, sid).length() > 300_000)

        // a new process: no in-memory uuid, the chain comes from the file's last line
        var m = 100
        val second = SessionLog(root, "t", maxBytes = 64L * 1024 * 1024, clock = { tick += 5; tick }, newUuid = { "b${m++}" })
        second.recordText(c, sid, "assistant", "after restart")

        val all = rows(fileOf(c, sid))
        assertEquals(5, all.size)
        assertEquals("a3", all[3].getString("uuid"))
        assertEquals("b100", all[4].getString("uuid"))
        assertEquals("a3", all[4].getString("parentUuid"))
    }

    // ---- ③ the newest rotation is picked by number, not by name (.10 after .9) --------------------------------------

    @Test fun theNewestRotationIsChosenByNumberNotByName() {
        var n = 0
        // maxBytes 1: every write after the first rotates the previous file, so the series reaches .10
        val log = SessionLog(root, "t", maxBytes = 1L, clock = { tick += 5; tick }, newUuid = { "u${n++}" })
        val c = caller()
        val sid = "sess-rot"
        for (i in 0 until 12) log.recordText(c, sid, "assistant", "row $i")
        val folder = File(root, c.folder)
        assertTrue(File(folder, "$sid.9.jsonl").isFile)
        assertTrue(File(folder, "$sid.10.jsonl").isFile)
        assertTrue(File(folder, "$sid.11.jsonl").isFile)

        // the active file is lost; a cold start must resume from the highest-numbered rotation (.11, uuid u10), not .9
        assertTrue(fileOf(c, sid).delete())
        var m = 200
        val again = SessionLog(root, "t", maxBytes = 64L * 1024 * 1024, clock = { tick += 5; tick }, newUuid = { "v${m++}" })
        again.recordText(c, sid, "assistant", "after")

        val lastOf11 = rows(File(folder, "$sid.11.jsonl")).last()
        val resumed = rows(fileOf(c, sid)).single()
        assertEquals("u10", lastOf11.getString("uuid"))
        assertEquals("v200", resumed.getString("uuid"))
        assertEquals("the chain must continue from .11 (u10), not .9", "u10", resumed.getString("parentUuid"))
    }

    // ---- ④ a tool that throws still records its tool_result row ----------------------------------------------------

    private inner class Phone(private val crashOn: String? = null) {
        val registry = ClientRegistry(object : TokenStore {
            private var json: String? = null
            override fun read() = json
            override fun legacyToken(): String? = null
            override fun write(json: String): Boolean { this.json = json; return true }
        }).also { it.addWithToken(token, "tester") }
        val ids = McpSessionIds(store = object : McpSessionIds.Store {
            override fun load() = kept
            override fun save(text: String) { kept = text }
        })
        private val notify = AiNotificationCore(
            resolver = object : PairingResolver { override fun <T> withCaller(token: String, base: String?, task: (AiPairing) -> T): T? = registry.withNamed(token, task) },
            ownPackage = { "test" }, sendGate = { null }, onWakeQueued = { _, _ -> })
        private val backend = object : McpBackend {
            override val debuggable = true
            override fun gateBypassed() = true
            override fun serverVersion() = "t"
            override fun toolList() = JSONArray()
            override fun callTool(name: String, args: JSONObject, ownerGitOAuth: Boolean, callerKey: String, controlReturn: ((Int) -> Unit)?): JSONObject {
                if (name == crashOn) throw IllegalStateException("the tool body crashed")
                return McpGateStage.textResult("ran $name", false)
            }
            override fun observeUnpaired(token: String, publicBase: String, toolCall: Boolean) {}
            override fun codeWait(owner: String, service: String, timeoutMs: Long) = JSONObject()
            override fun coreBudget(request: String): String? = null
            override fun filesDir() = dir
            override fun flowDir() = File(dir, "flows")
            override fun flowSeal(text: String) = "seal-" + SessionLog.sha(text)
        }
        private val log = SessionLog(root, "t")
        private val dispatcher = McpDispatcher(registry, ids, notify, LocalAiTools(ids::isLocal, { "host" }),
            McpSessionRecorder(registry, { log }, { _, _, _, _ -> HarnessVerdict("allow") },
                { it in SessionTools.NAMES || it == "wkappbot_cli" }), backend)

        fun send(method: String, params: JSONObject, session: String?): JSONObject = dispatcher.dispatch(
            JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params).toString(), token, sessionHeader = session)!!

        fun open(client: String = "com.example.ai"): String = ids.open(SessionLog.ownerKey(token)).also {
            send("initialize", JSONObject().put("clientInfo", JSONObject().put("name", client)), it)
        }

        fun call(session: String, name: String, args: JSONObject = JSONObject()): JSONObject =
            send("tools/call", JSONObject().put("name", name).put("arguments", args), session)
    }

    @Test fun aToolThatThrowsStillLeavesItsToolResultRow() {
        val phone = Phone(crashOn = "speak")
        val session = phone.open("com.example.ai")
        val reply = phone.call(session, "speak", JSONObject().put("text", "hello"))
        val res = reply.optJSONObject("result")
        assertNotNull("a crashing tool answers with a tool result instead of a dead connection: $reply", res)
        assertTrue(res!!.optBoolean("isError"))
        assertTrue(res.getJSONArray("content").getJSONObject(0).getString("text").startsWith("internal error: IllegalStateException (outcome unknown; check state before retrying)"))

        val f = root.walkTopDown().filter { it.isFile && it.name.endsWith(".jsonl") }.single()
        val all = rows(f)
        val use = all.firstOrNull { it.optJSONObject("message")?.optJSONArray("content")?.optJSONObject(0)?.optString("type") == "tool_use" }
        val result = all.firstOrNull { it.optJSONObject("message")?.optJSONArray("content")?.optJSONObject(0)?.optString("type") == "tool_result" }
        assertNotNull("the tool_use row is written before the tool runs", use)
        assertNotNull("the tool_result row must be written even when the tool threw", result)
        assertEquals("1", contentOf(use!!).getString("id"))
        assertEquals("1", contentOf(result!!).getString("tool_use_id"))
        assertTrue(contentOf(result).getBoolean("is_error"))
        assertTrue("the result row follows the use row", all.indexOf(result) > all.indexOf(use))
        val counts = SessionExport.count(f.readText())
        assertEquals(1, counts.toolUse)
        assertEquals(1, counts.toolResult)
        assertEquals(0, counts.unmatched)
    }

    @Test fun aHealthyCallLeavesTheSameMatchedPair() {
        val phone = Phone()
        val session = phone.open("com.example.ai")
        val reply = phone.call(session, "speak", JSONObject().put("text", "hello"))
        assertTrue(!reply.getJSONObject("result").optBoolean("isError"))
        val f = root.walkTopDown().filter { it.isFile && it.name.endsWith(".jsonl") }.single()
        val counts = SessionExport.count(f.readText())
        assertEquals(1, counts.toolUse)
        assertEquals(1, counts.toolResult)
        assertEquals(0, counts.unmatched)
    }
}
