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
        assertEquals(6000, OutputBudget.take("a11y_tree", JSONObject())!!.budget)
        assertEquals(200, OutputBudget.take("a11y_tree", JSONObject().put("budget", 3))!!.budget)
        assertEquals(4_000_000, OutputBudget.take("a11y_tree", JSONObject().put("budget", Int.MAX_VALUE))!!.budget)
    }

    @Test fun otherToolsAreNotBudgetedAndKeepTheirArguments() {
        val a = JSONObject().put("budget", 5)
        assertNull(OutputBudget.take("a11y_inspect", a)); assertNull(OutputBudget.take("session_read", a)); assertNull(OutputBudget.take("a11y_click", a))
        assertTrue(a.has("budget"))
    }

    @Test fun safReadWithAnExplicitLengthIsNotCutBelowThatLengthButAnExplicitBudgetWins() {
        assertEquals(262144 * 6 + 2048, OutputBudget.take("saf_read", JSONObject().put("length", 262144))!!.budget)
        assertEquals(1000, OutputBudget.take("saf_read", JSONObject().put("length", 262144).put("budget", 1000))!!.budget)
        assertEquals(6000, OutputBudget.take("saf_read", JSONObject().put("path", "x"))!!.budget)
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
}
