package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolErrorDetailsTest {
    private fun reply(text: String, failed: Boolean = true) = JSONObject()
        .put("isError", failed)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private fun assertCode(expected: String, tool: String, text: String) {
        val r = reply(text)
        ToolErrorDetails.attach(r, tool)
        assertEquals(true, r.getBoolean("isError"))
        assertEquals(text, r.getJSONArray("content").getJSONObject(0).getString("text"))
        val diag = r.getJSONObject("structuredContent")
        assertEquals(setOf("schemaVersion", "ok", "error"), diag.keys().asSequence().toSet())
        assertEquals(1, diag.getInt("schemaVersion"))
        assertFalse(diag.getBoolean("ok"))
        assertEquals(expected, diag.getString("error"))
    }

    @Test fun allowlistedReasonsArePreserved() {
        val cases = listOf(
            Triple("no_window", "a11y_inspect", """{"ok":false,"error":"no_window","message":"private text"}"""),
            Triple("secure_window", "a11y_screenshot", """{"error":"secure_window","message":"private text"}"""),
            Triple("pairing_required", "ai_list", """{"error":"pairing_required","access":"PRIVATE"}"""),
            Triple("unexpected_arguments", "apk_update_status", "unexpected_arguments"),
            Triple("WRITE_UNVERIFIED", "a11y_type", """{"ok":false,"code":"WRITE_UNVERIFIED","message":"inspect before retry"}"""),
            Triple("github_network_error", "github_actions_job", """{"error":"github_network_error","url":"PRIVATE"}"""),
            Triple("window_not_available", "kakao_rooms", """{"error":"window_not_available","detail":"PRIVATE"}""")
        )
        cases.forEach { (expected, tool, text) -> assertCode(expected, tool, text) }
    }

    @Test fun unknownReasonsCannotReflectData() {
        assertCode("tool_failed", "a11y_find", """{"error":"PRIVATE_VALUE","detail":"PRIVATE"}""")
        assertCode("tool_failed", "a11y_find", "token=PRIVATE")
        assertCode("tool_failed", "a11y_find", """{"error":"no_window","data":"${"a".repeat(9_000)}"}""")
        assertCode("tool_failed", "a11y_find", """{"code":"WRITE_UNVERIFIED"}""")
    }

    @Test fun permissionReasonsAreScopedToProducer() {
        assertCode("folder_grant_required", "saf_list", """{"error":"path SECRET","needsGrant":true}""")
        assertCode("permission_required", "media_read", """{"error":"PRIVATE","needsPermission":["PRIVATE"]}""")
        assertCode("tool_failed", "a11y_find", """{"error":"PRIVATE","needsGrant":true,"needsPermission":[]}""")
    }

    @Test fun successAndExistingStructuredPayloadAreUntouched() {
        val success = reply("""{"ok":true,"count":0}""", false)
        ToolErrorDetails.attach(success, "a11y_find")
        assertFalse(success.has("structuredContent"))
        val r = reply("legacy").put("structuredContent", JSONObject().put("error", "existing"))
        ToolErrorDetails.attach(r, "a11y_tree")
        assertEquals("existing", r.getJSONObject("structuredContent").getString("error"))
    }

    @Test fun explicitNullIsFilledButImagePayloadIsNotCopied() {
        val r = JSONObject().put("isError", true).put("structuredContent", JSONObject.NULL)
            .put("content", JSONArray().put(JSONObject().put("type", "image").put("data", "PRIVATE")))
        ToolErrorDetails.attach(r, "a11y_screenshot")
        assertEquals("tool_failed", r.getJSONObject("structuredContent").getString("error"))
        assertFalse(r.getJSONObject("structuredContent").toString().contains("PRIVATE"))
        assertEquals("PRIVATE", r.getJSONArray("content").getJSONObject(0).getString("data"))
    }

    @Test fun explicitGateReasonDoesNotCopyVerdict() {
        val r = reply("private gate details")
        ToolErrorDetails.attach(r, "a11y_tree", "harness_denied")
        val diagnostic = r.getJSONObject("structuredContent")
        assertEquals("harness_denied", diagnostic.getString("error"))
        assertEquals(3, diagnostic.length())
        assertFalse(diagnostic.toString().contains("private"))
    }
}
