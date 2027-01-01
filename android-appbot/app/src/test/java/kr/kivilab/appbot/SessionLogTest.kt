package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

private val KEY_A = SessionLog.ownerKey("token-a")
private val KEY_G = SessionLog.ownerKey("token-g")
/** The scope of the client whose folder these rows are written to. */
private fun sc(key: String?, client: String = "com.anthropic.claude") = key?.let { CallerScope(it, client, null) }

class SessionLogTest {
    private lateinit var root: File
    private var t = 1_800_000_000_000L
    @Before fun setUp() { root = Files.createTempDirectory("sessions").toFile() }

    @Test fun theListIsNewestFirstAndPaged() {
        val folder = java.io.File(root, "client").apply { mkdirs() }
        for (i in 1..120) {
            val f = java.io.File(folder, "s$i.jsonl").apply { writeText("{}\n"); setLastModified(1_000_000L + i * 2000L) }
            SessionTools.ownerFileFor(f).writeText("me")
        }
        fun names(o: org.json.JSONObject) = o.getJSONArray("sessions").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("file") } }
        val first = SessionTools.list(root, sc("me", "client"))
        assertEquals(50, names(first).size)
        assertEquals("s120.jsonl", names(first).first())
        assertEquals(120, first.getInt("total"))
        assertEquals(50, first.getInt("nextOffset"))
        val last = SessionTools.list(root, sc("me", "client"), 50, 100)
        assertEquals((20 downTo 1).map { "s$it.jsonl" }, names(last))
        assertFalse(last.has("nextOffset"))
        assertEquals(1, names(SessionTools.list(root, sc("me", "client"), 0, 0)).size)
        assertEquals(120, names(SessionTools.list(root, sc("me", "client"), 100_000, 0)).size)
        assertEquals(0, names(SessionTools.list(root, sc("me", "client"), 50, 500)).size)
    }
    private fun log(max: Long = 5L * 1024 * 1024) = SessionLog(root, "0.1.0", max, clock = { t += 1000; t })
    private val claudeA = Caller("claude-ai", "1.2.3", "com.anthropic.claude", 10234, null, KEY_A)
    private val gpt = Caller("openai-mcp", "9.0", "com.openai.chatgpt", 10567, null, KEY_G)
    private fun rows(f: File) = f.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
    private fun toolResult(text: String, err: Boolean = false) = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text))).put("isError", err)

    @Test fun twoClientsWithDifferentIdentityAndUidMapToTwoSeparateFiles() {
        val l = log()
        l.recordInit(claudeA, "sess-a", "2025-11-25", JSONObject().put("name", "claude-ai").put("version", "1.2.3"))
        l.recordToolUse(claudeA, "sess-a", "1", "a11y_tree", JSONObject())
        l.recordToolUse(gpt, "sess-g", "1", "speak", JSONObject().put("text", "hello"))
        val a = File(root, "com.anthropic.claude/sess-a.jsonl"); val g = File(root, "com.openai.chatgpt/sess-g.jsonl")
        assertTrue(a.isFile && g.isFile)
        assertEquals(2, rows(a).size); assertEquals(2, rows(g).size) // gpt: the tool_use row and the text row for its spoken text
        assertEquals("com.anthropic.claude", rows(a)[0].getJSONObject("appbotClient").getString("package"))
        assertEquals(10567, rows(g)[0].getJSONObject("appbotClient").getInt("uid"))
        assertEquals("appbot://com.openai.chatgpt", rows(g)[0].getString("cwd"))
        // when the OS hides the uid, the MCP client name alone names the folder
        l.recordToolUse(Caller("gemini-cli", "0.9", null, null), "sess-x", "7", "a11y_tree", JSONObject())
        assertTrue(File(root, "gemini-cli/sess-x.jsonl").isFile)
    }

    @Test fun rowsFollowClaudeTranscriptShapeAndRoundTrip() {
        val l = log()
        l.recordInit(claudeA, "s1", "2025-11-25", JSONObject().put("name", "claude-ai"))
        l.recordToolUse(claudeA, "s1", "42", "a11y_find", JSONObject().put("query", "설정"))
        l.recordToolResult(claudeA, "s1", "42", toolResult("{\"ok\":true,\"n\":3}"))
        val rs = rows(File(root, "com.anthropic.claude/s1.jsonl"))
        assertEquals(listOf("system", "assistant", "user"), rs.map { it.getString("type") })
        assertEquals("init", rs[0].getString("subtype")); assertEquals("2025-11-25", rs[0].getString("protocolVersion"))
        // the parentUuid chain: null for the first, then each row's parent is the previous row
        assertTrue(rs[0].isNull("parentUuid"))
        for (i in 1 until rs.size) assertEquals(rs[i - 1].getString("uuid"), rs[i].getString("parentUuid"))
        // the tool_use / tool_result pair is matched by the JSON-RPC id
        val use = rs[1].getJSONObject("message").getJSONArray("content").getJSONObject(0)
        val res = rs[2].getJSONObject("message").getJSONArray("content").getJSONObject(0)
        assertEquals("tool_use", use.getString("type")); assertEquals("42", use.getString("id")); assertEquals("a11y_find", use.getString("name"))
        assertEquals("설정", use.getJSONObject("input").getString("query"))
        assertEquals("tool_result", res.getString("type")); assertEquals("42", res.getString("tool_use_id")); assertFalse(res.getBoolean("is_error"))
        assertEquals("{\"ok\":true,\"n\":3}", res.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals("assistant", rs[1].getJSONObject("message").getString("role")); assertEquals("user", rs[2].getJSONObject("message").getString("role"))
        // the same keys a real Claude Code transcript row carries (fixture copied from the transcript format)
        val fixture = javaClass.getResource("/claude-transcript-fixture.jsonl")!!.readText().lines().filter { it.isNotBlank() }.map { JSONObject(it) }
        val needed = setOf("type", "uuid", "parentUuid", "sessionId", "timestamp", "cwd", "version", "message")
        for (r in fixture) assertTrue(r.keySet().containsAll(needed))
        for (r in rs.drop(1)) assertTrue("${r.keySet()}", r.keySet().containsAll(needed))
        assertTrue(rs[1].has("appbotClient")); assertTrue(rs[1].getString("timestamp").matches(Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z")))
        // our pairs parse with the fixture's own pairing rule
        fun pairs(rows: List<JSONObject>): Set<String> {
            val uses = HashSet<String>(); val done = HashSet<String>()
            for (r in rows) { val c = r.optJSONObject("message")?.optJSONArray("content") ?: continue
                for (i in 0 until c.length()) { val b = c.optJSONObject(i) ?: continue
                    if (b.optString("type") == "tool_use") uses.add(b.getString("id")); if (b.optString("type") == "tool_result") done.add(b.getString("tool_use_id")) } }
            return uses.intersect(done)
        }
        assertEquals(setOf("toolu_01"), pairs(fixture)); assertEquals(setOf("42"), pairs(rs))
    }

    @Test fun secretsAreRedactedToAHashPrefixEverywhere() {
        val l = log()
        val token = "0123456789abcdef0123456789abcdef0123456789abcdef"
        l.recordInit(claudeA, "s2", "2025-11-25", JSONObject().put("name", "x").put("authorization", "Bearer $token"))
        l.recordToolUse(claudeA, "s2", "1", "wkappbot_cli", JSONObject().put("password", "hunter2").put("api_key", "k-123456").put("nested", JSONObject().put("token", "t0k3n")).put("text", "use Bearer abcdefghij1234567890 now"))
        l.recordToolResult(claudeA, "s2", "1", toolResult("token is $token and header Bearer zzzzzzzzzzzzzzzz"))
        val raw = File(root, "com.anthropic.claude/s2.jsonl").readText()
        for (secret in listOf(token, "hunter2", "k-123456", "t0k3n", "abcdefghij1234567890", "zzzzzzzzzzzzzzzz")) assertFalse("leaked $secret", raw.contains(secret))
        assertTrue(raw.contains("sha256:"))
        val use = rows(File(root, "com.anthropic.claude/s2.jsonl"))[1].getJSONObject("message").getJSONArray("content").getJSONObject(0).getJSONObject("input")
        assertEquals("sha256:" + SessionLog.sha("hunter2").take(12), use.getString("password"))
        assertEquals("the same secret gives the same tag, so rows can be matched", "sha256:" + SessionLog.sha("t0k3n").take(12), use.getJSONObject("nested").getString("token"))
    }

    @Test fun aRestartKeepsAppendingAndTheChainContinues() {
        log().apply { recordInit(claudeA, "s3", "2025-11-25", null); recordToolUse(claudeA, "s3", "1", "a11y_tree", JSONObject()) }
        val l2 = log() // a new process: nothing cached
        l2.recordToolResult(claudeA, "s3", "1", toolResult("ok"))
        val rs = rows(File(root, "com.anthropic.claude/s3.jsonl"))
        assertEquals(3, rs.size)
        for (i in 1 until rs.size) assertEquals(rs[i - 1].getString("uuid"), rs[i].getString("parentUuid"))
        assertEquals(1, File(root, "com.anthropic.claude").listFiles()!!.count { it.name.endsWith(".jsonl") })
    }

    @Test fun rotatesAtTheLimitAndTheChainSurvivesTheRotation() {
        val l = log(max = 600)
        for (i in 1..12) { l.recordToolUse(claudeA, "s4", "$i", "a11y_tree", JSONObject().put("pad", "x".repeat(80))); l.recordToolResult(claudeA, "s4", "$i", toolResult("r$i")) }
        val dir = File(root, "com.anthropic.claude"); val names = dir.list()!!.filter { it.endsWith(".jsonl") }.sorted()
        assertTrue("rotated files $names", names.size >= 3 && "s4.jsonl" in names && "s4.1.jsonl" in names)
        val all = (names.filter { it != "s4.jsonl" }.sortedBy { it.removePrefix("s4.").removeSuffix(".jsonl").toInt() } + "s4.jsonl").flatMap { rows(File(dir, it)) }
        assertEquals(24, all.size) // 12 tool_use rows (no body text key) + 12 tool_result rows
        assertTrue(all[0].isNull("parentUuid"))
        for (i in 1 until all.size) assertEquals("chain broken at row $i", all[i - 1].getString("uuid"), all[i].getString("parentUuid"))
        assertTrue("an active file is always under the limit plus one row", File(dir, "s4.jsonl").length() < 600 + 700)
    }

    @Test fun procNetTcpMapsAPeerPortToItsUid() {
        val text = """  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 0100007F:2229 0100007F:C350 01 00000000:00000000 00:00000000 00000000 10234        0 123456 1 0000000000000000 100 0 0 10 0
   1: 0100007F:C350 0100007F:2229 01 00000000:00000000 00:00000000 00000000 10555        0 123457 1 0000000000000000 100 0 0 10 0"""
        // the server listens on 8745 (0x2229); the client's own end is local 0xC350 (50000) -> remote 8745
        assertEquals(10555, CallerResolver.uidFromProcNet(text, 50000, 8745))
        assertNull(CallerResolver.uidFromProcNet(text, 50001, 8745))
        assertNull("an unreadable /proc leaves the caller to clientInfo", CallerResolver.resolveUid(50000, 8745) { null })
        assertEquals(10555, CallerResolver.resolveUid(50000, 8745) { if (it.endsWith("tcp")) text else null })
    }

    @Test fun sessionToolsListAndPageOwnFilesOnly() {
        val l = log()
        for (i in 1..30) l.recordToolUse(claudeA, "s5", "$i", "a11y_find", JSONObject().put("query", "q$i"))
        val listing = SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions")
        assertEquals("s5.jsonl", listing.getJSONObject(0).getString("file")); assertEquals("com.anthropic.claude", listing.getJSONObject(0).getString("client"))
        val sb = StringBuilder(); var off = 0L
        do {
            val p = SessionTools.read(root, scope = sc(KEY_A), args = JSONObject().put("client", "com.anthropic.claude").put("file", "s5.jsonl").put("offset", off).put("maxBytes", 1024))
            assertTrue(p.getBoolean("ok")); sb.append(p.getString("text")); off = p.getLong("nextOffset")
            assertTrue("each page ends on a line boundary", p.getString("text").isEmpty() || p.getString("text").endsWith("\n"))
        } while (!p.optBoolean("done"))
        assertEquals(File(root, "com.anthropic.claude/s5.jsonl").readText(), sb.toString())
        for (bad in listOf("../x", "..", "a/b", ".hidden", "")) assertEquals("invalid_arguments", SessionTools.read(root, scope = sc(KEY_A), args = JSONObject().put("client", bad).put("file", "s5.jsonl")).getString("error"))
        assertEquals("invalid_arguments", SessionTools.read(root, scope = sc(KEY_A), args = JSONObject().put("client", "com.anthropic.claude").put("file", "../../etc/passwd")).getString("error"))
        assertEquals("not_found", SessionTools.read(root, scope = sc(KEY_A), args = JSONObject().put("client", "com.anthropic.claude").put("file", "nope.jsonl")).getString("error"))
    }

    @Test fun derivedSessionIdIsStablePerTokenAndClientAndDistinctAcrossThem() {
        val a = SessionLog.derivedSessionId("tok1", "claude"); assertEquals(a, SessionLog.derivedSessionId("tok1", "claude"))
        assertNotEquals(a, SessionLog.derivedSessionId("tok2", "claude")); assertNotEquals(a, SessionLog.derivedSessionId("tok1", "gpt"))
        assertTrue(a.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
        assertFalse("the token itself is never in the id", a.contains("tok1"))
    }

    // ---- scoping: a caller sees only the session files its own authenticated token wrote or pulled ----
    private fun rd(key: String?, client: String, file: String) = SessionTools.read(root, JSONObject().put("client", client).put("file", file), sc(key))

    @Test fun anotherCallerNeitherListsNorReadsMySessionsAndTheAnswerLooksMissing() {
        val l = log()
        l.recordToolUse(claudeA, "mine", "1", "a11y_find", JSONObject().put("query", "q"))
        assertEquals(1, SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions").length())
        assertEquals(0, SessionTools.list(root, sc(KEY_G)).getJSONArray("sessions").length())
        assertEquals(0, SessionTools.list(root, sc(null)).getJSONArray("sessions").length())
        assertTrue(rd(KEY_A, "com.anthropic.claude", "mine.jsonl").getBoolean("ok"))
        val foreign = rd(KEY_G, "com.anthropic.claude", "mine.jsonl"); val missing = rd(KEY_G, "com.anthropic.claude", "nope.jsonl")
        assertEquals("a foreign file answers exactly like a missing one", missing.toString(), foreign.toString())
        assertEquals("not_found", rd(null, "com.anthropic.claude", "mine.jsonl").getString("error"))
    }

    @Test fun aFileWithNoOwnerSidecarIsHiddenFromEveryone() {
        File(root, "legacy").mkdirs(); File(root, "legacy/old.jsonl").writeText("{}\n")
        assertEquals(0, SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions").length())
        assertEquals("not_found", rd(KEY_A, "legacy", "old.jsonl").getString("error"))
        File(root, "legacy/old.owner").writeText("someone-else")
        assertEquals("not_found", rd(KEY_A, "legacy", "old.jsonl").getString("error"))
    }

    @Test fun rotatedFilesShareTheirOwnerAndTheSameIdOfAnotherCallerGetsItsOwnFile() {
        val l = log(600)
        for (i in 1..12) { l.recordToolUse(claudeA, "s9", "$i", "a11y_find", JSONObject().put("query", "q$i")) }
        val mine = SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions")
        assertTrue("rotated files are all mine", mine.length() >= 3)
        assertEquals(0, SessionTools.list(root, sc(KEY_G)).getJSONArray("sessions").length())
        // another caller in the SAME folder using the SAME session id never appends to my file
        val sameFolderOther = Caller("claude-ai", "1.2.3", "com.anthropic.claude", 10234, null, KEY_G)
        val before = File(root, "com.anthropic.claude/s9.jsonl").length()
        log().recordToolUse(sameFolderOther, "s9", "1", "speak", JSONObject().put("text", "x"))
        assertEquals(before, File(root, "com.anthropic.claude/s9.jsonl").length())
        val theirs = SessionTools.list(root, sc(KEY_G)).getJSONArray("sessions")
        assertEquals(1, theirs.length()); assertEquals("s9-$KEY_G.jsonl", theirs.getJSONObject(0).getString("file"))
        assertEquals("not_found", rd(KEY_A, "com.anthropic.claude", "s9-$KEY_G.jsonl").getString("error"))
    }

    @Test fun aForeignCallersRotatedFilesNeverLeakToTheFirstOwner() {
        val l = log(600)
        l.recordToolUse(claudeA, "s9", "0", "a11y_find", JSONObject().put("query", "mine"))
        val before = SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions").length()
        val foreign = Caller("claude-ai", "1.2.3", "com.anthropic.claude", 10234, null, KEY_G)
        for (i in 1..12) l.recordToolUse(foreign, "s9", "$i", "a11y_find", JSONObject().put("query", "theirs-$i"))
        assertEquals("the first owner's listing does not grow", before, SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions").length())
        val theirs = SessionTools.list(root, sc(KEY_G)).getJSONArray("sessions")
        assertTrue("the foreign caller rotated", theirs.length() >= 3)
        for (i in 0 until theirs.length()) {
            val f = theirs.getJSONObject(i).getString("file")
            assertTrue("foreign file $f is named from the effective id", f.startsWith("s9-$KEY_G"))
            assertEquals("not_found", rd(KEY_A, "com.anthropic.claude", f).getString("error"))
        }
        for (i in 0 until SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions").length()) {
            val f = SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions").getJSONObject(i).getString("file")
            assertFalse("first owner lists only its own files", f.contains(KEY_G))
        }
    }

    @Test fun ownerKeyIsOneWayAndDiffersPerToken() {
        assertNotEquals(SessionLog.ownerKey("a"), SessionLog.ownerKey("b"))
        assertEquals(16, SessionLog.ownerKey("a").length)
        assertFalse(SessionLog.ownerKey("token-a").contains("token-a"))
    }
}

/** The shared fixture pins this writer to the Worker's: replaying its script must give exactly its expected rows. */
class SessionFixtureTest {
    private val fix = JSONObject(java.io.File("../../docs/guide/session-jsonl-fixture.json").readText())

    @Test fun replayingTheSharedScriptGivesExactlyTheExpectedRows() {
        val inp = fix.getJSONObject("appbot").getJSONObject("inputs")
        val ci = inp.getJSONObject("caller")
        val caller = Caller(ci.getString("name"), ci.getString("version"), ci.getString("package"), ci.getInt("uid"), ci.optString("claudeSessionId").ifEmpty { null })
        val sid = inp.getString("sessionId")
        val root = Files.createTempDirectory("fx").toFile()
        val t0 = java.time.Instant.parse(fix.getString("ts")).toEpochMilli()
        var tick = -1L; var n = 0
        val l = SessionLog(root, inp.getString("version"), 5L * 1024 * 1024, { t0 + (++tick) * 1000 }, { "00000000-0000-4000-8000-%012d".format(++n) })
        val script = fix.getJSONArray("script")
        for (i in 0 until script.length()) {
            val s = script.getJSONObject(i)
            when (s.getString("op")) {
                "init" -> l.recordInit(caller, sid, s.getString("protocolVersion"), s.optJSONObject("clientInfo"))
                "toolUse" -> l.recordToolUse(caller, sid, s.getString("id"), s.getString("name"), s.getJSONObject("args"), s.optString("claudeToolUseId").ifEmpty { null })
                "toolResult" -> l.recordToolResult(caller, sid, s.getString("id"), s.getJSONObject("result"))
                "text" -> l.recordText(caller, sid, s.getString("role"), s.getString("text"))
                "verdict" -> l.recordVerdict(caller, sid, s.getString("id"), s.getString("verdict"), s.getString("text"), s.optString("skill").ifEmpty { null }, s.optString("verdictSource").ifEmpty { null }, s.optString("coreVersion").ifEmpty { null })
            }
        }
        val got = File(root, caller.folder + "/" + sid + ".jsonl").readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
        val exp = fix.getJSONObject("appbot").getJSONArray("expected")
        assertEquals(exp.length(), got.size)
        for (i in got.indices) assertTrue("row $i\n got ${got[i]}\n exp ${exp.getJSONObject(i)}", got[i].similar(exp.getJSONObject(i)))
    }

    @Test fun canonicalJsonMatchesTheWorkerForSortingNestingAndUnicode() {
        val o = JSONObject("""{"b":1,"a":[2,{"d":1,"c":"설정\n\"q\"/"}]}""")
        assertEquals("""{"a":[2,{"c":"설정\n\"q\"/","d":1}],"b":1}""", Canonical.json(o))
    }
}

class HarnessCoreTest {
    /** ONE source: the harness block inside the signed core must be exactly services/wksig/src/harness-core.js (run scripts/sync-harness-core.py after editing). */
    @Test fun coreJsEmbedsTheWorkersHarnessSourceExactly() {
        val src = java.io.File("../../services/wksig/src/harness-core.js").readText().replace(Regex("(?m)^export "), "").trimEnd('\n')
        val core = java.io.File("src/main/assets/core/core.js").readText()
        val block = core.substringAfter("var harnessCore = (function () {\n").substringBefore("\nreturn { decide: decide, version: HARNESS_CORE_VERSION };")
        assertEquals(src, block)
    }

    @Test fun stubMatchesTheSharedHarnessFixture() {
        val cases = JSONObject(java.io.File("../../docs/guide/harness-stub-fixture.json").readText()).getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i); val e = c.getJSONObject("expect")
            val v = HarnessCore.fallback(c.getString("tool"), c.getJSONObject("args"))
            assertEquals("case $i", e.getString("verdict"), v.verdict)
            assertEquals("case $i", e.getString("text"), v.text)
            assertEquals("case $i", if (e.isNull("skill")) null else e.getString("skill"), v.skill)
        }
    }
}

class SessionPullTest {
    private val pid = "a".repeat(32)
    private fun row(sid: String) = JSONObject().put("type", "system").put("uuid", "u1").put("sessionId", sid).put("parentUuid", JSONObject.NULL).toString() + "\n"
    private fun fake(files: Map<String, String>, code: Int = 200) = SessionPull.Http { url, token ->
        assertEquals("tok", token)
        when {
            url.endsWith("/v1/sessions") -> code to JSONObject().put("sessions", JSONArray().also { a -> files.keys.forEach { a.put(JSONObject().put("id", it).put("label", "claude")) } }).toString()
            else -> files[url.substringAfter("/v1/sessions/").removeSuffix(".jsonl")]?.let { 200 to it } ?: (404 to "")
        }
    }

    @Test fun pullsWorkerSessionsIntoALabelFolderAndReplacesThemOnRepeat() {
        val root = Files.createTempDirectory("pull").toFile()
        val files = mapOf("$pid~s1" to row("s1") + row("s1"))
        val r = SessionPull.pull(root, "https://wksig.example/", "tok", sc(KEY_A), fake(files))
        assertTrue(r.toString(), r.getBoolean("ok")); assertEquals(1, r.getInt("pulled"))
        val f = File(root, "wksig-claude/s1.jsonl"); assertTrue(f.isFile); assertEquals(2, f.readLines().size)
        SessionPull.pull(root, "https://wksig.example", "tok", sc(KEY_A), fake(mapOf("$pid~s1" to row("s1") + row("s1") + row("s1"))))
        assertEquals(3, f.readLines().size) // replaced, not appended: the Worker file is the whole session
        assertTrue(SessionTools.list(root, sc(KEY_A)).getJSONArray("sessions").getJSONObject(0).getString("client") == "wksig-claude")
    }

    @Test fun refusesPlainHttpBlankTokenBadStatusAndNonJsonl() {
        val root = Files.createTempDirectory("pull2").toFile()
        assertEquals("invalid_arguments", SessionPull.pull(root, "http://x", "tok", sc(KEY_A), fake(emptyMap())).getString("error"))
        assertEquals("invalid_arguments", SessionPull.pull(root, "https://x", " ", sc(KEY_A), fake(emptyMap())).getString("error"))
        assertEquals("list_failed", SessionPull.pull(root, "https://x", "tok", sc(KEY_A), fake(emptyMap(), 401)).getString("error"))
        val r = SessionPull.pull(root, "https://x", "tok", sc(KEY_A), fake(mapOf("$pid~bad" to "not json\n", "../evil~x" to row("x"))))
        assertEquals(0, r.getInt("pulled")); assertEquals(2, r.getJSONArray("errors").length())
        assertFalse(File(root, "wksig-claude/bad.jsonl").exists())
    }

    @Test fun pulledFilesBelongToThePullingCallerOnly() {
        val root2 = Files.createTempDirectory("pull3").toFile()
        val files = mapOf("$pid~s1" to row("s1"))
        SessionPull.pull(root2, "https://wksig.example", "tok", sc(KEY_A), fake(files))
        assertEquals(1, SessionTools.list(root2, sc(KEY_A)).getJSONArray("sessions").length())
        assertEquals(0, SessionTools.list(root2, sc(KEY_G)).getJSONArray("sessions").length())
        // a second caller pulling the same Worker session gets a copy of its own, and cannot overwrite mine
        SessionPull.pull(root2, "https://wksig.example", "tok", sc(KEY_G), fake(mapOf("$pid~s1" to row("s1") + row("s1"))))
        assertEquals(1, File(root2, "wksig-claude/s1.jsonl").readLines().size)
        assertEquals(1, SessionTools.list(root2, sc(KEY_G)).getJSONArray("sessions").length())
    }
}

class GateClientTest {
    @Test fun sseParserDispatchesOnBlankLineAndIgnoresCommentsAndKeepalives() {
        val got = ArrayList<Pair<String, String>>()
        val p = SseParser { e, d -> got.add(e to d) }
        for (l in listOf(": connected", "", "event: bell", "data: {\"a\":1}", "", ": keepalive", "event: gate", "data: {\"x\"", "data: :2}", "")) p.feed(l)
        assertEquals(listOf("bell" to "{\"a\":1}", "gate" to "{\"x\"\n:2}"), got)
    }

    private fun frame(tool: String, args: JSONObject) = JSONObject().put("v", 1).put("type", "gate_request").put("requestId", "r1").put("toolUseId", "7")
        .put("tool", tool).put("args", args).put("caller", JSONObject().put("label", "claude")).put("recentRows", JSONArray()).toString()

    @Test fun answersAFrameWithHarnessCoreAndRefusesWhatIsNotAGateRequest() {
        val block = GateClient.answerFor(null, frame("notify_recipients", JSONObject().put("__harness_test_block", true)))!!
        assertEquals("r1", block.getString("requestId")); assertEquals("block", block.getString("verdict")); assertEquals("harness-test", block.getString("skill"))
        val allow = GateClient.answerFor(null, frame("notify_recipients", JSONObject()))!!
        assertEquals("allow", allow.getString("verdict")); assertTrue(allow.isNull("skill"))
        assertNull(GateClient.answerFor(null, JSONObject().put("type", "inbox_hint").toString()))
        assertNull(GateClient.answerFor(null, "not json"))
        assertNull(GateClient.answerFor(null, JSONObject().put("type", "gate_request").put("tool", "x").toString())) // no requestId
    }
}

class LicenseKeyTest {
    private fun b64(b: ByteArray) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private val kp = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val other = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun key(exp: Long, plan: String = "monthly", signer: java.security.KeyPair = kp): String {
        val payload = JSONObject().put("sub", "test").put("exp", exp).put("plan", plan).toString().toByteArray()
        val sig = java.security.Signature.getInstance("SHA256withECDSA").run { initSign(signer.private); update(payload); sign() }
        return b64(payload) + "." + b64(sig)
    }
    private val now = 1_800_000_000_000L

    @Test fun validExpiredInvalidAndNone() {
        val keys = listOf(kp.public)
        assertEquals("valid", LicenseKey.verify(key(now + 86_400_000L), now, keys).state)
        assertEquals("expired", LicenseKey.verify(key(now - 1), now, keys).state)
        assertEquals("none", LicenseKey.verify("  ", now, keys).state)
        assertEquals("invalid", LicenseKey.verify(key(now + 1, signer = other), now, keys).state)       // signed by a key nobody trusts
        assertEquals("invalid", LicenseKey.verify(key(now + 1, plan = "forever"), now, keys).state)     // unknown plan
        assertEquals("invalid", LicenseKey.verify("abc", now, keys).state)
        assertEquals("invalid", LicenseKey.verify(key(now + 1), now, emptyList()).state)                // no licence key shipped
        val tampered = key(now + 1).let { it.substring(0, 5) + (if (it[5] == 'A') 'B' else 'A') + it.substring(6) }
        assertEquals("invalid", LicenseKey.verify(tampered, now, keys).state)
    }
}

class DistributionTest {
    /** CI sets EXPECT_PLAY=true for the play variant's unit tests and EXPECT_PLAY=false for debug: the BuildConfig flag must match the variant. */
    @Test fun buildConfigFlagMatchesTheVariantUnderTest() {
        val want = System.getenv("EXPECT_PLAY") ?: return
        assertEquals(want == "true", Distribution.PLAY)
    }

    @Test fun actionToolsAreSerializedAndReadsAreNot() {
        assertTrue(Distribution.isAction("a11y_click")); assertTrue(Distribution.isAction("wkappbot_cli")); assertTrue(Distribution.isAction("global_action"))
        assertFalse(Distribution.isAction("a11y_tree")); assertFalse(Distribution.isAction("a11y_find")); assertFalse(Distribution.isAction("core_status")); assertFalse(Distribution.isAction("session_list"))
        assertTrue(Distribution.beginAction()); assertFalse(Distribution.beginAction()); Distribution.endAction(); assertTrue(Distribution.beginAction()); Distribution.endAction()
    }
}

class BudgetCoreEmbedTest {
    /** ONE source: the budget block inside the signed core must be exactly services/wksig/src/budget-core.js (run scripts/sync-harness-core.py after editing). */
    @Test fun coreJsEmbedsTheWorkersBudgetSourceExactly() {
        val src = java.io.File("../../services/wksig/src/budget-core.js").readText().replace(Regex("(?m)^export "), "").trimEnd('\n')
        val core = java.io.File("src/main/assets/core/core.js").readText()
        val block = core.substringAfter("var budgetCore = (function () {\n").substringBefore("\nreturn { budget: budget, version: BUDGET_CORE_VERSION };")
        assertEquals(src, block)
    }
}

class SessionRedactAndExportTest {
    @org.junit.Test fun gitShasStayReadableAndSecretsAreMasked() {
        val sha40 = "0e83942a1b2c3d4e5f60718293a4b5c6d7e8f901"
        val sha7 = "0e83942"
        val token48 = "a".repeat(24) + "1".repeat(24)
        val sha256 = "ab".repeat(32)
        val out = Redact.json(JSONObject().put("expected_head_sha", sha40).put("note", "token=$token48 and $sha256").put("api_key", "abc12345")) as JSONObject
        org.junit.Assert.assertEquals(sha40, out.getString("expected_head_sha"))
        org.junit.Assert.assertEquals(sha7, Redact.json(JSONObject().put("commit", sha7)).let { (it as JSONObject).getString("commit") })
        org.junit.Assert.assertTrue("a 40-hex token in free text is still masked", Redact.string("token $sha40 here").contains("sha256:"))
        org.junit.Assert.assertTrue("a secret-named key is masked even when its value is hex", (Redact.json(JSONObject().put("token", sha7)) as JSONObject).getString("token").startsWith("sha256:"))
        org.junit.Assert.assertFalse(out.getString("note").contains(token48)); org.junit.Assert.assertFalse(out.getString("note").contains(sha256))
        org.junit.Assert.assertTrue(out.getString("api_key").startsWith("sha256:"))
        org.junit.Assert.assertTrue(Redact.string("Authorization: Bearer abcdefgh12345678").contains("sha256:"))
    }

    @org.junit.Test fun exportCountsRowsPairsAndUnmatched() {
        val use = { id: String -> """{"sessionId":"s1","message":{"content":[{"type":"tool_use","id":"$id"}]}}""" }
        val res = { id: String -> """{"sessionId":"s1","message":{"content":[{"type":"tool_result","tool_use_id":"$id"}]}}""" }
        val text = listOf("""{"sessionId":"s1","subtype":"init","appbotClient":{"claudeSessionId":"c1"}}""", use("1"), res("1"), use("2")).joinToString("\n")
        val c = SessionExport.count(text)
        org.junit.Assert.assertEquals(listOf(4, 2, 1, 1), listOf(c.rows, c.toolUse, c.toolResult, c.unmatched))
        org.junit.Assert.assertTrue(c.hasInit); org.junit.Assert.assertEquals("c1", c.claudeSessionId)
    }

    @org.junit.Test fun sharedSessionIdsAcrossClientFoldersAreFlagged() {
        val root = java.nio.file.Files.createTempDirectory("sx").toFile()
        for (client in listOf("claude-code", "Anthropic_ClaudeAI")) {
            File(root, client).mkdirs()
            File(root, "$client/e1.jsonl").writeText("""{"sessionId":"e1","subtype":"init"}""" + "\n")
            File(root, "$client/e1.owner").writeText("k")
        }
        // both read by one client: the second stands as a record it pulled, which keeps the folder it came from
        File(root, "Anthropic_ClaudeAI/e1.client").writeText("claude-code")
        val m = SessionExport.manifest(root, sc("k", "claude-code"))
        org.junit.Assert.assertEquals(2, m.getJSONObject("totals").getInt("files"))
        org.junit.Assert.assertEquals("e1", m.getJSONArray("sharedSessionIds").getJSONObject(0).getString("sessionId"))
        org.junit.Assert.assertEquals(0, SessionExport.manifest(root, sc("other", "claude-code")).getJSONObject("totals").getInt("files"))
    }
}
