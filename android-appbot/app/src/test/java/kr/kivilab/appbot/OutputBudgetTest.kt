package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OutputBudgetTest {
    @Test fun takeStripsBudgetAndKeepFromTheArgsAndReadsThem() {
        val a = JSONObject().put("query", "x").put("budget", 1000).put("keep", JSONArray().put("skip ad").put(" ").put("ok"))
        val r = OutputBudget.take("a11y_find", a)!!
        assertEquals(1000, r.budget); assertEquals(listOf("skip ad", "ok"), r.keep)
        assertFalse(a.has("budget")); assertFalse(a.has("keep")); assertEquals("x", a.getString("query"))
    }

    @Test fun keepMayBeOneStringSeparatedBySemicolonOrComma() {
        assertEquals(listOf("a", "b", "c"), OutputBudget.take("a11y_tree", JSONObject().put("keep", "a; b,c"))!!.keep)
    }

    @Test fun defaultIs6000AndTheRangeIsClamped() {
        assertEquals(6000, OutputBudget.take("a11y_find", JSONObject())!!.budget)
        assertEquals(200, OutputBudget.take("a11y_tree", JSONObject().put("budget", 3))!!.budget)
        assertEquals(4_000_000, OutputBudget.take("a11y_tree", JSONObject().put("budget", Int.MAX_VALUE))!!.budget)
    }

    @Test fun otherToolsAreNotBudgetedAndKeepTheirArguments() {
        val a = JSONObject().put("budget", 5)
        assertNull(OutputBudget.take("a11y_inspect", a)); assertNull(OutputBudget.take("session_read", a)); assertNull(OutputBudget.take("a11y_click", a))
        assertTrue(a.has("budget"))
    }

    @Test fun exactReadAndOffsetOnlyPagesNeverLoseBytes() {
        assertNull(OutputBudget.take("saf_read", JSONObject().put("path", "x")))
        assertNull(OutputBudget.take("saf_read", JSONObject().put("offset", 262144)))
        assertNull(OutputBudget.take("saf_read", JSONObject().put("length", 262144).put("budget", 1000)))
        assertNull(OutputBudget.take("saf_read", JSONObject().put("offset", 262144).put("keep", "x")))
        assertTrue(OutputBudget.take("saf_read", JSONObject().put("path", "x").put("budget", 1000))!!.filePreview)
    }

    @Test fun shortenedFilePreviewNeverAdvertisesAnExactByteCursor() {
        val file = JSONObject().put("ok", true).put("text", "한글 🧪".repeat(400))
            .put("nextOffset", 3210).put("truncated", true)
        val output = OutputBudget.apply(OutputBudget.Request(500, emptyList(), true),
            result(file.toString())) { _ ->
            JSONObject().put("text", JSONObject().put("text", "한글").put("nextOffset", 3210).toString()).toString()
        }
        val body = JSONObject(output.getJSONArray("content").getJSONObject(0).getString("text"))
        assertTrue(body.getBoolean("preview"))
        assertTrue(body.getBoolean("truncated"))
        assertFalse(body.has("nextOffset"))
    }

    private fun result(text: String, err: Boolean = false) = JSONObject().put("isError", err)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    @Test fun applyUsesTheCoreAnswerAndLeavesSmallAndErrorResultsAlone() {
        val big = "x".repeat(5000)
        val viaCore = OutputBudget.apply(OutputBudget.Request(1000, listOf("k")), result(big)) { input ->
            val i = JSONObject(input); assertEquals(1000, i.getInt("budget")); assertEquals("k", i.getJSONArray("keep").getString(0))
            JSONObject().put("text", "CORE-CUT").toString()
        }
        assertEquals("CORE-CUT", viaCore.getJSONArray("content").getJSONObject(0).getString("text"))
        val small = OutputBudget.apply(OutputBudget.Request(1000, emptyList()), result("tiny")) { _ -> fail("core must not be called"); null }
        assertEquals("tiny", small.getJSONArray("content").getJSONObject(0).getString("text"))
        val err = OutputBudget.apply(OutputBudget.Request(200, emptyList()), result(big, err = true)) { _ -> fail("errors are not cut"); null }
        assertEquals(big, err.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test fun noCoreFallsBackToATruncationWithAMarker() {
        val out = OutputBudget.apply(OutputBudget.Request(300, emptyList()), result("가".repeat(1000))) { _ -> null }
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(out.contains("[budget: kept the first"))
        assertTrue(OutputBudget.utf8Size(out.substringBefore("\n[budget")) <= 300)
        assertFalse(out.contains('�'))
    }

    @Test fun schemaGetsBudgetAndKeepOnBudgetedToolsOnly() {
        val tools = JSONArray().put(JSONObject().put("name", "a11y_tree")).put(JSONObject().put("name", "a11y_click"))
        OutputBudget.extendSchemas(tools)
        assertTrue(tools.getJSONObject(0).getJSONObject("inputSchema").getJSONObject("properties").has("budget"))
        assertFalse(tools.getJSONObject(1).has("inputSchema"))
    }

    @Test fun windowInventoryIsAMachineContractCutOnlyOnRequest() {
        assertNull(OutputBudget.take("a11y_windows", JSONObject()))
        assertNull(OutputBudget.take("a11y_window_tree", JSONObject().put("windowId", 3)))
        assertNull(OutputBudget.take("wkappbot_cli", JSONObject().put("args", JSONArray().put("a11y").put("windows"))))
        assertNull(OutputBudget.take("wkappbot_cli", JSONObject().put("args", "a11y window_tree")))
        assertEquals(1000, OutputBudget.take("a11y_windows", JSONObject().put("budget", 1000))!!.budget)
        assertNull(OutputBudget.take("app_list", JSONObject()))
        assertEquals(1000, OutputBudget.take("app_list", JSONObject().put("budget", 1000))!!.budget)
        assertEquals(OutputBudget.TREE_DEFAULT, OutputBudget.take("wkappbot_cli", JSONObject().put("args", JSONArray().put("a11y").put("tree")))!!.budget)
        assertEquals(6000, OutputBudget.take("wkappbot_cli", JSONObject().put("args", JSONArray().put("a11y").put("find")))!!.budget)
    }

    /**
     * Measured on the emulator (relay run 49057555372): with the 6000-byte default the core's JSON cutter kept a chain of empty Pane nodes
     * and dropped every Text/Button of the HOME screen, so a plain a11y_tree call was useless. A screen structure dump is bounded by the
     * node budget in dumpTree already; its default must hold one screen (about 16 KB in the measured shape), and an explicit budget still wins.
     */
    @Test fun aScreenTreeDefaultHoldsOneWholeScreen() {
        assertEquals(OutputBudget.TREE_DEFAULT, OutputBudget.take("a11y_tree", JSONObject())!!.budget)
        assertTrue("a screen dump is about 16 KB", OutputBudget.TREE_DEFAULT >= 32_000)
        assertEquals(1000, OutputBudget.take("a11y_tree", JSONObject().put("budget", 1000))!!.budget)
        assertEquals(6000, OutputBudget.take("a11y_find", JSONObject())!!.budget)
        assertEquals(6000, OutputBudget.take("a11y_snapshot", JSONObject())!!.budget)
    }
}
