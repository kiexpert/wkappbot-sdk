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
        for (name in listOf("browser_snapshot", "browser_act")) assertTrue(name in BrowserTools.NAMES)
        println("PASS browserToolsAreAdvertisedAndMatchTheContractFile ${BrowserTools.NAMES.size} browser tools")
    }

    @Test fun readsAreNotDestructiveAndActIs() {
        assertFalse("browser_snapshot" in BrowserTools.DESTRUCTIVE)
        assertFalse("browser_screenshot" in BrowserTools.DESTRUCTIVE)
        assertTrue("browser_act" in BrowserTools.DESTRUCTIVE)
        assertTrue("browser_type" in BrowserTools.DESTRUCTIVE)
        assertTrue("browser_click" in BrowserTools.DESTRUCTIVE)
    }

    @Test fun snapshotDeltaMustBeBoolean() {
        val js = asset("snapshot.js")
        assertTrue(BrowserTools.snapshotExpression(js, JSONObject()).contains("window.__wkSnapOpts={\"delta\":false}"))
        assertTrue(BrowserTools.snapshotExpression(js, JSONObject().put("delta", true)).contains("window.__wkSnapOpts={\"delta\":true}"))
        assertTrue(refusal { BrowserTools.snapshotExpression(js, JSONObject().put("delta", "yes")) }.contains("delta must be true or false"))
        assertTrue(refusal { BrowserTools.snapshotExpression(js, JSONObject().put("delta", 1)) }.contains("delta"))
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

    @Test fun snapshotAndActCarryTheirOwnScriptOnce() {
        val snap = asset("snapshot.js"); val act = asset("act.js")
        assertTrue(snap.contains("window.__wkSnap"))
        assertTrue(act.contains("window.__wkOp"))
        assertTrue(BrowserTools.snapshotExpression(snap, JSONObject()).contains(snap))
        assertTrue(BrowserTools.actExpression(act, JSONObject().put("action", "press").put("ref", "e1").put("key", "Tab")).contains(act))
    }
}
