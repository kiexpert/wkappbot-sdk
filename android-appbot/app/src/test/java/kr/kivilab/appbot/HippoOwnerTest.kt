package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** wkhippo answers only over the recordings of the caller whose tool call started it, and reads no more than its bounds. */
class HippoOwnerTest {
    private val root: File = Files.createTempDirectory("hippo-owner").toFile()
    private val dir = File(root, "client").apply { mkdirs() }

    private fun file(name: String, owner: String?, vararg lines: String): File {
        val f = File(dir, name)
        f.writeText(lines.joinToString("\n") + "\n")
        if (owner != null) File(dir, name.substringBefore('.') + ".owner").writeText(owner)
        return f
    }
    private fun two() {
        file("mine.jsonl", "kA", "secret word of A")
        file("mine.1.jsonl", null, "older secret word of A")
        file("theirs.jsonl", "kB", "secret word of B", "another row")
    }
    private fun ask(token: String?, vararg argv: String) = JSONObject(
        HippoBroker.answer(listOf(token ?: "-") + argv) { a, key -> HippoCore.run(root, a, key) }.first)
    private fun <T> launch(key: String, use: (String) -> T): T = CallerScope.during(CallerScope(key, "client", null)) {
        val token = HippoCallers.issue()!!
        try { use(token) } finally { HippoCallers.release(token) }
    }
    private fun files(o: JSONObject, field: String) =
        (0 until o.getJSONArray(field).length()).map { o.getJSONArray(field).getJSONObject(it).getString("file") }.sorted()

    @Test fun listHoldsOnlyTheCallersFilesRotatedOnesIncluded() {
        two()
        launch("kA") { assertEquals(listOf("mine.1.jsonl", "mine.jsonl"), files(ask(it, "list"), "sessions")) }
        launch("kB") { assertEquals(listOf("theirs.jsonl"), files(ask(it, "list"), "sessions")) }
    }

    @Test fun searchNeverAnswersWithAnotherCallersText() {
        two()
        launch("kA") {
            val o = ask(it, "search", "secret", "word")
            assertEquals(listOf("mine.1.jsonl", "mine.jsonl"), files(o, "hits"))
            assertFalse(o.toString(), o.toString().contains("of B"))
        }
    }

    @Test fun statsCountOnlyTheCallersFiles() {
        two()
        launch("kB") { assertEquals(1, ask(it, "stats").getJSONObject("total").getInt("sessions")) }
    }

    private fun seesNothing(token: String?) {
        assertEquals(0, ask(token, "list").getInt("total"))
        assertEquals(0, ask(token, "search", "secret").getInt("matches"))
        assertEquals(0, ask(token, "stats").getJSONObject("total").getInt("sessions"))
    }

    @Test fun noTokenSeesNothing() { two(); seesNothing(null) }

    @Test fun aWrongOrEndedTokenSeesNothing() {
        two()
        seesNothing("0123456789abcdef0123456789abcdef")
        seesNothing("kA") // a caller key is not a token
        val ended = launch("kA") { it }
        seesNothing(ended)
    }

    @Test fun outsideAToolCallNoTokenIsGiven() {
        assertEquals(null, HippoCallers.issue())
        CallerScope.during(null) { assertEquals(null, HippoCallers.issue()) }
    }

    @Test fun aHugeLineIsNotSearchedAndTheAnswerSaysSo() {
        file("mine.jsonl", "kA", "x".repeat(2 * HippoCore.MAX_LINE) + " needle", "needle after it")
        launch("kA") {
            val o = ask(it, "search", "needle")
            assertEquals(1, o.getInt("matches"))
            assertEquals(2, o.getJSONArray("hits").getJSONObject(0).getInt("line"))
            assertTrue(o.getBoolean("truncated"))
        }
    }

    @Test fun nothingPastTheByteCapIsRead() {
        val f = File(dir, "mine.jsonl")
        val row = "y".repeat(1023) + "\n"
        f.bufferedWriter().use { w ->
            repeat((HippoCore.SEARCH_BYTES / row.length).toInt() + 10) { w.write(row) }
            w.write("needle past the cap\n")
        }
        File(dir, "mine.owner").writeText("kA")
        launch("kA") {
            val o = ask(it, "search", "needle")
            assertEquals(0, o.getInt("matches"))
            assertTrue(o.getJSONObject("scanned").getLong("bytes") <= HippoCore.SEARCH_BYTES)
            assertTrue(o.getBoolean("truncated"))
        }
    }
}
