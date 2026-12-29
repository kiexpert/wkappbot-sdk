package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class McpIsolatedDiagnosticTest {
    private fun request(argv: Any, meta: Any = true, tool: String = "wkappbot_cli", budget: Any? = null): JSONObject {
        val args = JSONObject().put("args", argv)
        if (budget != null) args.put("budget", budget)
        return JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
            .put("params", JSONObject().put("name", tool).put("arguments", args)
                .put("_meta", JSONObject().put(McpIsolatedDiagnostic.META, meta)))
    }
    private fun classify(vararg argv: String) = McpIsolatedDiagnostic.classify(request(JSONArray(argv.toList())))

    @Test fun exactReadOnlyStatusCommands() {
        for (argv in listOf(listOf("git", "status"), listOf("apk-update", "status"),
            listOf("dictation", "status"), listOf("dictation", "model-status"),
            listOf("dictation", "review-status"), listOf("dictation", "archive-status"))) {
            assertEquals(argv.toString(), McpIsolatedDiagnostic.Isolation.DIAGNOSTIC, classify(*argv.toTypedArray()))
        }
    }
    @Test fun gitWritesAndAmbiguousSelectorsAreNeverDiagnostics() {
        for (argv in listOf(listOf("git", "login"), listOf("git", "status", "extra"), listOf("git", "push", "x"),
            listOf("git", "branch-create", "x"), listOf("git", "file-write", "x", "y"), listOf("git", "file-edit", "x", "y", "z"),
            listOf("git", "commit", "x", "msg"), listOf("Git", "status"), listOf("git", "STATUS"), listOf("git", " status"))) {
            assertEquals(argv.toString(), McpIsolatedDiagnostic.Isolation.INVALID, classify(*argv.toTypedArray()))
        }
    }
    @Test fun typedWrapperAndBudgetRemainStrict() {
        val argv = JSONArray(listOf("git", "status"))
        val invalid = McpIsolatedDiagnostic.Isolation.INVALID
        assertEquals(invalid, McpIsolatedDiagnostic.classify(request("git status")))
        assertEquals(invalid, McpIsolatedDiagnostic.classify(request(argv, meta = "true")))
        assertEquals(invalid, McpIsolatedDiagnostic.classify(request(argv, tool = "github_fetch_pr")))
        assertEquals(invalid, McpIsolatedDiagnostic.classify(request(argv, budget = 199)))
        assertEquals(invalid, McpIsolatedDiagnostic.classify(request(argv, budget = 4000001)))
        assertEquals(invalid, McpIsolatedDiagnostic.classify(request(argv, budget = 1000.5)))
        assertEquals(McpIsolatedDiagnostic.Isolation.DIAGNOSTIC, McpIsolatedDiagnostic.classify(request(argv, budget = 40000)))
        val extra = request(argv)
        extra.getJSONObject("params").getJSONObject("arguments").put("keep", "x")
        assertEquals(invalid, McpIsolatedDiagnostic.classify(extra))
    }
    @Test fun unmarkedRequestRemainsNormal() {
        val r = request(JSONArray(listOf("git", "status")))
        r.getJSONObject("params").remove("_meta")
        assertEquals(McpIsolatedDiagnostic.Isolation.NORMAL, McpIsolatedDiagnostic.classify(r))
    }
}
