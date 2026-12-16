package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PublicSkillRelayTest {
    private fun reply(error: Boolean) = JSONObject().put("jsonrpc", "2.0")
        .put("id", "public-catalog")
        .put("result", JSONObject().put("isError", error)
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "fixture"))))
        .toString()

    @Test fun onlyPublicArgumentsReachTheFixedTransport() {
        val args = listOf("skill", "read", "test-fixture", "--keep", "two words")
        val result = PublicSkillRelay.call(args) { request ->
            val parsed = JSONObject(request)
            assertEquals("tools/call", parsed.getString("method"))
            assertEquals("public-catalog", parsed.getString("id"))
            val params = parsed.getJSONObject("params")
            assertEquals("wkappbot_cli", params.getString("name"))
            assertEquals(1, params.getJSONObject("arguments").length())
            assertEquals(JSONArray(args).toString(), params.getJSONObject("arguments").getJSONArray("args").toString())
            reply(false)
        }
        assertFalse(result!!.getBoolean("isError"))
    }

    @Test fun failuresCannotBecomeEvidence() {
        val args = listOf("skill", "read", "test-fixture")
        val valid = reply(false)
        for (raw in listOf(reply(true), valid.replace("public-catalog", "wrong-id"),
            JSONObject(valid).also { it.getJSONObject("result").remove("isError") }.toString(),
            valid.replace("\"type\":\"text\"", "\"type\":\"resource\""), "{", " ".repeat(524_289))) {
            assertTrue(PublicSkillRelay.call(args) { raw }!!.getBoolean("isError"))
        }
        assertTrue(PublicSkillRelay.call(args) { throw java.io.IOException("fixture") }!!.getBoolean("isError"))
    }

    @Test fun writesAndUnrelatedCommandsNeverLeaveThroughThePublicCatalog() {
        var calls = 0
        val fixture: (String) -> String = { calls++; reply(false) }
        assertTrue(PublicSkillRelay.call(listOf("skill", "edit", "fixture", "--like", "x"), fixture)!!.getBoolean("isError"))
        assertNull(PublicSkillRelay.call(listOf("a11y", "tree"), fixture))
        assertEquals(0, calls)
    }

    @Test fun actualJournalPairsBothOutcomesUnderConcurrencyRotationAndSharedRpcIds() {
        val root = java.nio.file.Files.createTempDirectory("appbot-skill-journal-test").toFile()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val log = SessionLog(root, "fixture", maxBytes = 2048)
            val callers = listOf(Caller("openai-mcp", ownerKey = "fixture-a"), Caller("openai-mcp", ownerKey = "fixture-b"))
            val sid = "same-session-fixture"
            callers.forEach { log.recordInit(it, sid, "2025-11-25", null) }
            val tasks = (0 until 20).flatMap { n -> callers.mapIndexed { offset, caller ->
                java.util.concurrent.Callable {
                    val id = "rpc-$n"
                    val argv = listOf("skill", "read", "fixture")
                    val args = JSONObject().put("args", JSONArray(argv))
                    log.recordToolUse(caller, sid, id, "wkappbot_cli", args)
                    val result = PublicSkillRelay.call(argv) { reply((offset + n) % 2 == 0) }!!
                    log.recordToolResult(caller, sid, id, result)
                }
            } }
            executor.invokeAll(tasks).forEach { it.get() }
            callers.forEachIndexed { offset, caller ->
                val (rows, _) = log.reviewSource(caller, sid).readSince(null, 1024 * 1024)
                assertEquals(41, rows.size)
                val use = rows.filter { it.optString("type") == "assistant" }.associateBy {
                    it.getJSONObject("message").getJSONArray("content").getJSONObject(0).getString("id")
                }
                val outcomes = rows.filter { it.optString("type") == "user" }.associateBy {
                    it.getJSONObject("message").getJSONArray("content").getJSONObject(0).getString("tool_use_id")
                }
                assertEquals(20, use.size)
                assertEquals(use.keys, outcomes.keys)
                use.keys.forEach { id ->
                    val result = outcomes.getValue(id).getJSONObject("message").getJSONArray("content").getJSONObject(0)
                    assertEquals((offset + id.substringAfter("-").toInt()) % 2 == 0, result.getBoolean("is_error"))
                }
                val own = SessionTools.list(root, caller.ownerKey).getJSONArray("sessions")
                assertTrue(own.length() > 1)
                val first = own.getJSONObject(0)
                assertEquals("not_found", SessionTools.read(root, first, callers[1 - offset].ownerKey).getString("error"))
                assertTrue(SessionTools.read(root, first, caller.ownerKey).getBoolean("ok"))
            }
        } finally {
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }
}
