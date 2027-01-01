package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class BrowserToolsTest {
    private fun asset(name: String): String = File("src/main/assets/browser/$name").readText(Charsets.UTF_8)
    private fun refusal(block: () -> Unit): String {
        try { block() } catch (e: IllegalArgumentException) { return e.message ?: "" }
        fail("expected an IllegalArgumentException")
        return ""
    }
    private fun contractNames(): List<String> {
        val arr = JSONArray(File("../scripts/mcp-tools-contract.json").readText(Charsets.UTF_8))
        return (0 until arr.length()).map { arr.getString(it) }
    }

    @Test fun browserToolsAreAdvertisedAndMatchTheContractFile() {
        val contract = contractNames()
        assertEquals("contract names are unique", contract.size, contract.toSet().size)
        for (name in BrowserTools.NAMES) assertTrue("$name is in mcp-tools-contract.json", name in contract)
        for (name in listOf("browser_snapshot", "browser_act", "browser_find", "browser_fill_form")) assertTrue(name in BrowserTools.NAMES)
        assertEquals(10, BrowserTools.NAMES.size)
        println("PASS browserToolsAreAdvertisedAndMatchTheContractFile ${BrowserTools.NAMES.size} browser tools")
    }

    @Test fun readsAreNotDestructiveAndActIs() {
        assertFalse("browser_snapshot" in BrowserTools.DESTRUCTIVE)
        assertFalse("browser_screenshot" in BrowserTools.DESTRUCTIVE)
        assertFalse("browser_find" in BrowserTools.DESTRUCTIVE)
        assertTrue("browser_act" in BrowserTools.DESTRUCTIVE)
        assertTrue("browser_fill_form" in BrowserTools.DESTRUCTIVE)
        assertTrue("browser_type" in BrowserTools.DESTRUCTIVE)
        assertTrue("browser_click" in BrowserTools.DESTRUCTIVE)
    }

    @Test fun openModeAcceptsDesktopOrMobileAndRefusesAnythingElse() {
        assertNull(BrowserTools.openMode(JSONObject().put("url", "https://a.test/")))
        assertEquals(BrowserMode.DESKTOP, BrowserTools.openMode(JSONObject().put("mode", "desktop")))
        assertEquals(BrowserMode.MOBILE, BrowserTools.openMode(JSONObject().put("mode", "mobile")))
        assertTrue(refusal { BrowserTools.openMode(JSONObject().put("mode", "tablet")) }.contains("mode must be desktop or mobile"))
        assertTrue(refusal { BrowserTools.openMode(JSONObject().put("mode", true)) }.contains("mode must be desktop or mobile"))
        val props = BrowserTools.TOOLS.first { it.first == "browser_open" }.third
        val values = props.getJSONObject("mode").getJSONArray("enum")
        assertEquals(listOf("desktop", "mobile"), (0 until values.length()).map { values.getString(it) })
        println("PASS openModeAcceptsDesktopOrMobileAndRefusesAnythingElse")
    }

    @Test fun snapshotDeltaMustBeBoolean() {
        val dom = asset("dom.js")
        val js = asset("snapshot.js")
        assertTrue(BrowserTools.snapshotExpression(dom, js, JSONObject()).contains("window.__wkSnapOpts={\"delta\":false}"))
        assertTrue(BrowserTools.snapshotExpression(dom, js, JSONObject().put("delta", true)).contains("window.__wkSnapOpts={\"delta\":true}"))
        assertTrue(refusal { BrowserTools.snapshotExpression(dom, js, JSONObject().put("delta", "yes")) }.contains("delta must be true or false"))
        assertTrue(refusal { BrowserTools.snapshotExpression(dom, js, JSONObject().put("delta", 1)) }.contains("delta"))
        println("PASS snapshotDeltaMustBeBoolean")
    }

    @Test fun unknownOpIsRefusedBeforeAnythingRuns() {
        val msg = refusal { BrowserTools.actOptions(JSONObject().put("op", "drag").put("ref", "e1")) }
        assertTrue(msg, msg.contains("unknown op: drag"))
        assertTrue(refusal { BrowserTools.actOptions(JSONObject()) }.contains("(none)"))
        println("PASS unknownOpIsRefusedBeforeAnythingRuns")
    }

    @Test fun pageActionsNeedARef() {
        for (op in listOf("click", "type", "press", "scroll")) {
            val msg = refusal { BrowserTools.actOptions(JSONObject().put("op", op).put("text", "x").put("key", "Enter")) }
            assertTrue(msg, msg.contains("$op needs a ref"))
        }
        println("PASS pageActionsNeedARef")
    }

    @Test fun typeNeedsTextAndPressNeedsKey() {
        assertTrue(refusal { BrowserTools.actOptions(JSONObject().put("op", "type").put("ref", "e2")) }.contains("type needs a text string"))
        assertTrue(refusal { BrowserTools.actOptions(JSONObject().put("op", "press").put("ref", "e2")) }.contains("press needs a key"))
    }

    @Test fun clickUsesTheActionField() {
        val o = BrowserTools.actOptions(JSONObject().put("op", "click").put("ref", "e3"))
        assertEquals("click", o.getString("action")); assertEquals("e3", o.getString("ref")); assertFalse(o.has("op"))
    }

    @Test fun scrollDefaultsDyToZero() {
        assertEquals(0, BrowserTools.actOptions(JSONObject().put("op", "scroll").put("ref", "e4")).getInt("dy"))
        assertEquals(-240, BrowserTools.actOptions(JSONObject().put("op", "scroll").put("ref", "e4").put("dy", -240)).getInt("dy"))
    }

    @Test fun expectUsesTheOpFieldAndValidatesKind() {
        val o = BrowserTools.actOptions(JSONObject().put("op", "expect").put("kind", "text").put("value", "Saved").put("timeoutMs", 2000))
        assertEquals("expect", o.getString("op")); assertFalse(o.has("action"))
        assertEquals("Saved", o.getString("value")); assertEquals(2000L, o.getLong("timeoutMs"))
        assertTrue(refusal { BrowserTools.actOptions(JSONObject().put("op", "expect").put("kind", "gone").put("value", "x")) }.contains("expect needs kind"))
        assertTrue(refusal { BrowserTools.actOptions(JSONObject().put("op", "expect").put("kind", "url")) }.contains("string value"))
        println("PASS expectUsesTheOpFieldAndValidatesKind")
    }

    @Test fun findOptionsAreValidated() {
        val o = BrowserTools.findOptions(JSONObject().put("query", "Sign In"))
        assertEquals("Sign In", o.getString("query")); assertFalse(o.getBoolean("regex")); assertEquals(20, o.getInt("limit")); assertFalse(o.has("role"))
        val r = BrowserTools.findOptions(JSONObject().put("query", "buy\\s+now").put("regex", true).put("role", " Link ").put("limit", 5))
        assertTrue(r.getBoolean("regex")); assertEquals("link", r.getString("role")); assertEquals(5, r.getInt("limit"))
        assertTrue(refusal { BrowserTools.findOptions(JSONObject()) }.contains("non-empty query"))
        assertTrue(refusal { BrowserTools.findOptions(JSONObject().put("query", "")) }.contains("non-empty query"))
        assertTrue(refusal { BrowserTools.findOptions(JSONObject().put("query", "x").put("regex", "yes")) }.contains("regex must be true or false"))
        assertTrue(refusal { BrowserTools.findOptions(JSONObject().put("query", "x").put("role", 3)) }.contains("role must be a string"))
        assertTrue(refusal { BrowserTools.findOptions(JSONObject().put("query", "x").put("limit", 0)) }.contains("limit must be from 1 to 100"))
        assertTrue(refusal { BrowserTools.findOptions(JSONObject().put("query", "x").put("limit", 101)) }.contains("limit must be from 1 to 100"))
        assertTrue(refusal { BrowserTools.findOptions(JSONObject().put("query", "x").put("limit", "5")) }.contains("limit must be an integer"))
        println("PASS findOptionsAreValidated")
    }

    @Test fun fillOptionsAreValidated() {
        val fields = JSONArray()
            .put(JSONObject().put("ref", "e1").put("value", "Will"))
            .put(JSONObject().put("ref", "e2").put("checked", true))
            .put(JSONObject().put("ref", "e3").put("value", "Option B").put("clear", false))
        val o = BrowserTools.fillOptions(JSONObject().put("fields", fields))
        assertEquals(3, o.getJSONArray("fields").length())
        assertEquals("Will", o.getJSONArray("fields").getJSONObject(0).getString("value"))
        assertTrue(o.getJSONArray("fields").getJSONObject(1).getBoolean("checked"))
        assertFalse(o.getJSONArray("fields").getJSONObject(2).getBoolean("clear"))
        assertTrue(refusal { BrowserTools.fillOptions(JSONObject()) }.contains("fields array"))
        assertTrue(refusal { BrowserTools.fillOptions(JSONObject().put("fields", JSONArray())) }.contains("1 to 50"))
        assertTrue(refusal { BrowserTools.fillOptions(JSONObject().put("fields", JSONArray().put("e1"))) }.contains("fields[0] must be an object"))
        assertTrue(refusal { BrowserTools.fillOptions(JSONObject().put("fields", JSONArray().put(JSONObject().put("ref", "").put("value", "x")))) }.contains("needs a ref"))
        assertTrue(refusal { BrowserTools.fillOptions(JSONObject().put("fields", JSONArray().put(JSONObject().put("ref", "e1")))) }.contains("needs a value or checked"))
        assertTrue(refusal { BrowserTools.fillOptions(JSONObject().put("fields", JSONArray().put(JSONObject().put("ref", "e1").put("value", 3)))) }.contains("value must be a string"))
        assertTrue(refusal { BrowserTools.fillOptions(JSONObject().put("fields", JSONArray().put(JSONObject().put("ref", "e1").put("checked", "yes")))) }.contains("checked must be true or false"))
        assertTrue(refusal { BrowserTools.fillOptions(JSONObject().put("fields", JSONArray().put(JSONObject().put("ref", "e1").put("value", "x").put("clear", 1)))) }.contains("clear must be true or false"))
        println("PASS fillOptionsAreValidated")
    }

    @Test fun textWithQuotesAndLineBreaksStaysIntact() {
        val text = "He said \"hi\"\nline two\t\\ and </script> \u2028 end"
        val o = BrowserTools.actOptions(JSONObject().put("op", "type").put("ref", "e5").put("text", text))
        assertEquals(text, o.getString("text"))
        val expr = BrowserTools.actExpression(asset("act.js"), o)
        val json = o.toString()
        assertTrue("the options are the JSON library's own text", expr.contains("window.__wkOp=$json;"))
        assertFalse("no raw line break inside the option literal", json.contains("\n"))
        assertTrue(expr.startsWith("(function(){window.__wkOp=") && expr.endsWith("\n);})()"))
        println("PASS textWithQuotesAndLineBreaksStaysIntact")
    }

    @Test fun snapshotFindAndFillCarryTheirOwnScriptsOnce() {
        val dom = asset("dom.js"); val snap = asset("snapshot.js"); val find = asset("find.js"); val fill = asset("fill.js"); val settle = asset("settle.js"); val act = asset("act.js")
        assertTrue(dom.contains("window.__wkDom"))
        assertTrue("the refs live in the shared page state", dom.contains("window.__wkSnap") && act.contains("window.__wkSnap"))
        assertTrue(snap.contains("D.collect"))
        assertTrue(snap.contains("reset"))
        assertTrue(find.contains("window.__wkFindOpts"))
        assertTrue(fill.contains("window.__wkFillOpts"))
        assertTrue(settle.contains("window.__wkSettle") && settle.contains("MutationObserver"))
        assertTrue(act.contains("window.__wkOp") && act.contains("requestSubmit"))
        val snapExpr = BrowserTools.snapshotExpression(dom, snap, JSONObject())
        assertTrue(snapExpr.contains(dom) && snapExpr.contains(snap))
        val findExpr = BrowserTools.wrapped("window.__wkFindOpts", BrowserTools.findOptions(JSONObject().put("query", "go")), BrowserTools.combined(dom, find))
        assertTrue(findExpr.contains(dom) && findExpr.contains(find))
        val fillExpr = BrowserTools.wrapped("window.__wkFillOpts", BrowserTools.fillOptions(JSONObject().put("fields", JSONArray().put(JSONObject().put("ref", "e1").put("value", "x")))), BrowserTools.combined(dom, fill))
        assertTrue(fillExpr.contains(dom) && fillExpr.contains(fill))
        assertTrue(BrowserTools.actExpression(act, JSONObject().put("action", "press").put("ref", "e1").put("key", "Enter")).contains(act))
    }
}
