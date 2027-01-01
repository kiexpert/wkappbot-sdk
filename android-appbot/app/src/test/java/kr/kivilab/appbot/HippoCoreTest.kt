package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * `exec wkhippo ...` (HippoCore): the read-only session reader over files/sessions — list, search, stats — the hidden
 * file rule session_list also uses, and that every other verb is refused without touching anything.
 */
class HippoCoreTest {
    private val root: File = Files.createTempDirectory("hippo").toFile()
    private val ME = CallerScope("k1", "client-a", null)
    private val a = File(root, "client-a").apply { mkdirs() }
    private val b = File(root, "client-b").apply { mkdirs() }

    private fun session(file: File, owner: String?, vararg lines: String, modified: Long = 1_700_000_000_000L): File {
        file.writeText(lines.joinToString("\n") + "\n")
        file.setLastModified(modified)
        val id = file.name.removeSuffix(".jsonl").replace(Regex("\\.\\d+$"), "")
        if (owner != null) File(file.parentFile, "$id.owner").writeText(owner)
        return file
    }

    private fun row(type: String, text: String) =
        """{"type":"$type","uuid":"u","sessionId":"s","message":{"role":"assistant","content":[{"type":"text","text":"$text"}]}}"""

    private fun toolUse(id: String) = """{"type":"assistant","uuid":"u","message":{"role":"assistant","content":[{"type":"tool_use","id":"$id","name":"a11y_tree","input":{}}]}}"""
    private fun toolResult(id: String) = """{"type":"user","uuid":"u","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"$id","content":"ok"}]}}"""

    private fun fixture() {
        session(File(a, "s1.jsonl"), "k1",
            row("system", "init"), row("assistant", "Hippo memory question"), toolUse("t1"), toolResult("t1"),
            modified = 1_700_000_300_000L)
        // a rotated file shares its session's owner sidecar
        session(File(a, "s1.1.jsonl"), null, row("assistant", "older HIPPO row"), modified = 1_700_000_100_000L)
        File(a, "s1.owner").writeText("k1")
        session(File(b, "s2.jsonl"), "k1", row("assistant", "Hippo from another client 말"), modified = 1_700_000_200_000L)
        File(b, "s2.client").writeText("client-a") // a pulled record: its folder names where it came from, not who reads it
        // no owner sidecar: hidden from every reader (the same rule as session_list)
        session(File(b, "orphan.jsonl"), null, row("assistant", "Hippo without an owner"), modified = 1_700_000_400_000L)
        // not a plain session name: never opened
        session(File(b, "odd name.jsonl"), "k2", row("assistant", "Hippo odd"), modified = 1_700_000_500_000L)
    }

    @Test fun helpIsTheUsageAndEveryOtherVerbIsRefused() {
        fixture()
        assertEquals(HippoCore.USAGE to false, HippoCore.run(root, listOf("help"), ME))
        assertEquals(HippoCore.USAGE to false, HippoCore.run(root, listOf("--help"), ME))
        assertEquals(HippoCore.USAGE to true, HippoCore.run(root, emptyList(), ME))
        // write-shaped or unknown verbs: a fixed refusal, none of them the usage and none touching the files
        for (argv in listOf(listOf("remember", "x"), listOf("add", "x"), listOf("forget", "s1"), listOf("delete", "s1"),
            listOf("trace", "s1"), listOf("recall", "topic"), listOf("studied"), listOf("exec", "bash")))
            assertEquals(argv.toString(), HippoCore.READ_ONLY to true, HippoCore.run(root, argv, ME))
        assertEquals(HippoCore.USAGE to true, HippoCore.run(root, listOf("stats", "extra"), ME))
        assertEquals(HippoCore.USAGE to true, HippoCore.run(root, listOf("list", "--limit", "x"), ME))
        assertEquals(HippoCore.USAGE to true, HippoCore.run(root, listOf("list", "--bogus", "1"), ME))
        assertEquals(HippoCore.USAGE to true, HippoCore.run(root, listOf("search"), ME))
        assertEquals(HippoCore.USAGE to true, HippoCore.run(root, listOf("search", "--limit", "5"), ME))
    }

    @Test fun onlyOwnedSessionFilesAreSeen() {
        fixture()
        assertEquals(listOf("s1.jsonl", "s2.jsonl", "s1.1.jsonl"), HippoCore.sessions(root, ME).map { it.name })
    }

    @Test fun listPagesNewestFirstWithRowsAndBytes() {
        fixture()
        val (text, failed) = HippoCore.run(root, listOf("list"), ME)
        assertFalse(failed)
        val o = JSONObject(text)
        assertTrue(o.getBoolean("ok"))
        assertEquals(3, o.getInt("total"))
        val list = o.getJSONArray("sessions")
        assertEquals(3, list.length())
        val first = list.getJSONObject(0)
        assertEquals("s1.jsonl", first.getString("file"))
        assertEquals("client-a", first.getString("client"))
        assertEquals(4, first.getInt("rows"))
        assertEquals(File(a, "s1.jsonl").length(), first.getLong("bytes"))
        assertEquals(1_700_000_300_000L, first.getLong("modifiedAt"))

        val (pageText, _) = HippoCore.run(root, listOf("list", "--limit", "2", "--offset", "1"), ME)
        val page = JSONObject(pageText)
        assertEquals(2, page.getJSONArray("sessions").length())
        assertEquals("s2.jsonl", page.getJSONArray("sessions").getJSONObject(0).getString("file"))
        assertFalse(page.has("nextOffset"))
        val (one, _) = HippoCore.run(root, listOf("list", "--limit", "1"), ME)
        assertEquals(1, JSONObject(one).getInt("nextOffset"))
    }

    @Test fun searchFindsMatchingLinesInVisibleSessionsOnly() {
        fixture()
        val (text, failed) = HippoCore.run(root, listOf("search", "hippo"), ME)
        assertFalse(failed)
        val o = JSONObject(text)
        assertTrue(o.getBoolean("ok"))
        assertEquals("hippo", o.getString("query"))
        // three visible matches: s1.jsonl, s1.1.jsonl and s2.jsonl; the orphan and the odd-named file never answer
        assertEquals(3, o.getInt("matches"))
        val hits = o.getJSONArray("hits")
        assertEquals(3, hits.length())
        val files = (0 until hits.length()).map { hits.getJSONObject(it).getString("file") }
        assertTrue(files.toString(), files.containsAll(listOf("s1.jsonl", "s1.1.jsonl", "s2.jsonl")))
        assertFalse(files.toString(), files.contains("orphan.jsonl"))
        val hit = (0 until hits.length()).map { hits.getJSONObject(it) }.first { it.getString("file") == "s1.jsonl" }
        assertEquals("client-a", hit.getString("client"))
        assertEquals(2, hit.getInt("line"))
        assertTrue(hit.getString("snippet"), hit.getString("snippet").contains("Hippo memory question"))
        assertFalse(o.getBoolean("truncated"))
    }

    @Test fun searchKeepsTheLimitAndSaysWhenItStoppedEarly() {
        fixture()
        val (text, _) = HippoCore.run(root, listOf("search", "hippo", "--limit", "1"), ME)
        val o = JSONObject(text)
        assertEquals(1, o.getJSONArray("hits").length())
        assertTrue(o.getBoolean("truncated"))
        // several words are one query
        val (two, _) = HippoCore.run(root, listOf("search", "another", "client"), ME)
        assertEquals(1, JSONObject(two).getInt("matches"))
        // no match is an ok answer with no hits
        val (none, failed) = HippoCore.run(root, listOf("search", "없는단어123"), ME)
        assertFalse(failed)
        assertEquals(0, JSONObject(none).getInt("matches"))
        assertEquals(0, JSONObject(none).getJSONArray("hits").length())
    }

    @Test fun aLongSnippetIsCutAroundTheMatch() {
        fixture()
        val long = "x".repeat(500) + " needle " + "y".repeat(500)
        session(File(a, "long.jsonl"), "k1", row("assistant", long), modified = 1_700_000_600_000L)
        val (text, _) = HippoCore.run(root, listOf("search", "needle"), ME)
        val hit = JSONObject(text).getJSONArray("hits").getJSONObject(0)
        val snippet = hit.getString("snippet")
        assertTrue(snippet, snippet.contains("needle"))
        assertTrue(snippet.length.toString(), snippet.length <= HippoCore.SNIPPET_MAX + 2)
        assertTrue(snippet, snippet.startsWith("…") && snippet.endsWith("…"))
    }

    @Test fun statsCountsSessionsRowsToolUseAndToolResultPerClient() {
        fixture()
        val (text, failed) = HippoCore.run(root, listOf("stats"), ME)
        assertFalse(failed)
        val o = JSONObject(text)
        assertTrue(o.getBoolean("ok"))
        assertFalse(o.getBoolean("truncated"))
        val total = o.getJSONObject("total")
        assertEquals(3, total.getInt("sessions"))
        assertEquals(6, total.getInt("rows"))
        assertEquals(1, total.getInt("toolUse"))
        assertEquals(1, total.getInt("toolResult"))
        val clients = o.getJSONArray("clients")
        assertEquals(2, clients.length())
        val ca = (0 until clients.length()).map { clients.getJSONObject(it) }.first { it.getString("client") == "client-a" }
        assertEquals(2, ca.getInt("sessions"))
        assertEquals(5, ca.getInt("rows"))
        assertEquals(1, ca.getInt("toolUse"))
        assertEquals(1, ca.getInt("toolResult"))
    }

    @Test fun anEmptyOrMissingFolderIsAnEmptyAnswerNeverAFailure() {
        val empty = Files.createTempDirectory("hippo-empty").toFile()
        assertEquals(0, JSONObject(HippoCore.run(empty, listOf("list"), ME).first).getInt("total"))
        assertEquals(0, JSONObject(HippoCore.run(empty, listOf("stats"), ME).first).getJSONObject("total").getInt("sessions"))
        assertEquals(0, JSONObject(HippoCore.run(empty, listOf("search", "x"), ME).first).getInt("matches"))
        val missing = File(empty, "gone")
        assertEquals(0, JSONObject(HippoCore.run(missing, listOf("list"), ME).first).getInt("total"))
    }
}
