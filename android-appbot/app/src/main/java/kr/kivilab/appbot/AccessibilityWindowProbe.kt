package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/** Bounded OS evidence, not a running-app or installed-app detector. */
internal object AccessibilityWindowProbe {
    private val androidId = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")
    private val unresolved = setOf("root_missing", "root_id_mismatch", "package_missing", "invalid_window")

    fun androidPackage(raw: Any?): String? =
        (raw as? String)?.takeIf { it.length <= 250 && androidId.matches(it) }

    fun android(appId: String, snapshot: JSONObject): JSONObject {
        val out = JSONObject().put("schemaVersion", 1).put("platform", "android")
            .put("target", JSONObject().put("appId", appId))
        val rows = JSONArray()
        out.put("windows", rows)
        if (snapshot.optString("error") == "accessibility_unavailable") {
            return out.put("availability", "unavailable")
                .put("coverage", JSONObject().put("source", "os_exposed_windows")
                    .put("reason", "accessibility_service_unavailable"))
        }
        val inventory = snapshot.getJSONArray("windows")
        for (i in 0 until inventory.length()) {
            val w = inventory.getJSONObject(i)
            if (w.optString("type") != "application" || w.opt("packageName") != appId) continue
            rows.put(JSONObject().put("packageName", appId)
                .put("displayId", w.getInt("displayId")).put("windowId", w.getInt("windowId"))
                .put("focused", w.getBoolean("focused")).put("treeAvailable", w.getBoolean("treeAvailable")))
        }
        val summaries = snapshot.getJSONArray("displaySummary")
        var hasUnresolvedWindows = false
        for (i in 0 until summaries.length()) {
            val outcomes = summaries.getJSONObject(i).getJSONObject("applicationOutcomes")
            hasUnresolvedWindows = hasUnresolvedWindows || unresolved.any { outcomes.optInt(it) > 0 }
        }
        val truncated = snapshot.getBoolean("truncated")
        val allDisplays = snapshot.getBoolean("allDisplaysSupported")
        val coverage = JSONObject().put("source", "os_exposed_windows")
            .put("allDisplaysSupported", allDisplays)
            .put("truncated", truncated).put("hasUnresolvedWindows", hasUnresolvedWindows)
        val anyReadable = (0 until rows.length()).any { rows.getJSONObject(it).getBoolean("treeAvailable") }
        val status = when {
            anyReadable -> "readable"
            rows.length() > 0 -> "window_only"
            truncated || !allDisplays || hasUnresolvedWindows -> "indeterminate"
            else -> "not_exposed"
        }
        return out.put("availability", status).put("coverage", coverage)
    }
}
