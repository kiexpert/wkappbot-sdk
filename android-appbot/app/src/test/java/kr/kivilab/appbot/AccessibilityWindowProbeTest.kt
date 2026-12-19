package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AccessibilityWindowProbeTest {
    private val target = "org.example.fixture"
    private fun window(app: String, display: Int, id: Int, type: String = "application", tree: Boolean = true) =
        JSONObject().put("packageName", app).put("displayId", display).put("windowId", id)
            .put("type", type).put("focused", false).put("treeAvailable", tree).put("text", "hidden text")
    private fun inventory(
        rows: List<JSONObject> = emptyList(), unreadable: Int = 0,
        truncated: Boolean = false, allDisplays: Boolean = true,
    ) = JSONObject().put("windows", JSONArray(rows)).put("truncated", truncated)
        .put("allDisplaysSupported", allDisplays).put("displaySummary", JSONArray().put(
            JSONObject().put("applicationOutcomes", JSONObject().put("root_missing", unreadable))))
    private fun probe(input: JSONObject) = AccessibilityWindowProbe.android(target, input)

    @Test fun secondaryDisplayMatchDoesNotNeedFocusAndReturnsNoTextOrOtherApps() {
        val result = probe(inventory(listOf(window("org.other.app", 0, 12), window(target, 45, 19),
            window(target, 0, 9, type = "ime"))))
        val windows = result.getJSONArray("windows")
        assertEquals("readable", result.getString("availability"))
        assertEquals(1, windows.length())
        assertEquals(45, windows.getJSONObject(0).getInt("displayId"))
        assertFalse(windows.getJSONObject(0).getBoolean("focused"))
        assertFalse(result.toString().contains("org.other.app"))
        assertFalse(result.toString().contains("hidden text"))
    }

    @Test fun distinguishesMissingTreeFromMissingWindow() {
        assertEquals("window_only", probe(inventory(listOf(window(target, 0, 22, tree = false)))).getString("availability"))
        assertEquals("not_exposed", probe(inventory()).getString("availability"))
    }

    @Test fun incompleteCoverageNeverReportsNotExposed() {
        for (snapshot in listOf(inventory(unreadable = 1), inventory(truncated = true), inventory(allDisplays = false))) {
            assertEquals("indeterminate", probe(snapshot).getString("availability"))
        }
    }

    @Test fun probeDoesNotDiscloseUnrelatedWindowCounts() {
        assertEquals(probe(inventory(unreadable = 1)).toString(), probe(inventory(unreadable = 9)).toString())
        assertTrue(probe(inventory(unreadable = 9)).getJSONObject("coverage").getBoolean("hasUnresolvedWindows"))
    }

    @Test fun unavailableServiceIsNotAnEmptyWindowListClaim() {
        val result = probe(JSONObject().put("error", "accessibility_unavailable"))
        assertEquals("unavailable", result.getString("availability"))
        assertEquals("accessibility_service_unavailable", result.getJSONObject("coverage").getString("reason"))
    }

    @Test fun packageIsExactAndValidated() {
        assertEquals(target, AccessibilityWindowProbe.androidPackage(target))
        for (invalid in listOf(null, 42, "", "org.*", "org.example/path", " org.example", "x".repeat(251))) {
            assertNull(AccessibilityWindowProbe.androidPackage(invalid))
        }
        assertEquals("not_exposed", probe(inventory(listOf(window("$target.suffix", 0, 7)))).getString("availability"))
    }
}
