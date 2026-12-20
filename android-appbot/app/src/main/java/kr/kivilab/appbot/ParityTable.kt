package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Desktop-parity table shown in tools/list (`result._meta["wkappbot/parity"]`): for every desktop wkappbot family
 * what the phone offers and, for each gap, the reason. Status is "full", "partial" or "none". Keep it honest:
 * a gap that is only "not built yet" says so.
 */
object ParityTable {
    private fun row(family: String, status: String, android: List<String>, reason: String) = JSONObject()
        .put("family", family).put("status", status).put("androidTools", JSONArray(android)).put("reason", reason)

    val ROWS: List<JSONObject> = listOf(
        row("a11y", "partial",
            listOf("a11y_snapshot", "a11y_inspect", "a11y_ocr", "a11y_tree", "a11y_find", "a11y_click", "a11y_type", "a11y_scroll", "a11y_scroll_to", "a11y_wait",
                "a11y_windows", "a11y_window_tree", "a11y_tap", "a11y_long_press", "a11y_swipe", "global_action", "ime_type", "ime_key", "ime_action"),
            "Every verb targets a package, windowId or displayId. Coordinate gestures (a11y_tap by x,y, a11y_swipe) need the accessibility service re-enabled once after an update that turned them on. a11y_ocr reads the text of a window that draws its own pixels (on-device, offline); gaps: no window move/resize/maximize (Android accessibility cannot move another app's window)."),
        row("file", "partial", listOf("saf_grant", "saf_list", "saf_read", "saf_write", "saf_stat", "saf_revoke"),
            "Scoped storage: only folders the owner grants through the system picker (Documents, Download); text read is capped at 256 KiB; no grep, glob, edit or undo verbs."),
        row("skill", "partial", listOf("wkappbot_cli"),
            "skill search/read/list is answered by the public gateway (/skills/mcp); there is no on-phone skill authoring or edit, skills are authored in the repository."),
        row("speak", "full", listOf("speak"),
            "Reads text aloud through the phone's text-to-speech engine (no permission, the engine's own length limit, optional language and rate); a phone with no engine answers no_engine."),
        row("screenshot", "full", listOf("a11y_screenshot", "browser_screenshot"),
            "a11y_screenshot captures any display or one window (Android 11+, secure windows come back blank); browser_screenshot captures the in-app browser."),
        row("clipboard", "partial", listOf("a11y_select", "a11y_copy", "a11y_cut", "a11y_paste"),
            "Copy, cut, paste and select act on an input through accessibility node actions and report what Android does with them; copy and cut say the text they took (read from the node, as a11y_snapshot shows it). Android 10+ lets only the foreground app or the default keyboard read the clipboard, so there is no tool that returns clipboard content or sets it from outside an input."),
        row("notification", "partial", listOf("perm_status", "perm_request", "global_action", "ai_list", "ai_send",
            "ai_recv", "ai_ack", "ai_status"),
            "Paired AI messages support delivery acknowledgments. Android notification permission can be checked and requested, and global_action opens the shade; reading other apps' notifications needs a NotificationListenerService the owner has not enabled."),
        row("app launch", "full", listOf("app_list", "app_launch", "app_focus"),
            "Launches an app by package or unique label and verifies its foreground window; only apps this uid may start. app_focus brings AppBot's own screen to the front and verifies it is the top resumed activity."),
        row("intent", "full", listOf("intent"),
            "Fires a generic intent (action, data URI, string extras); only intents Android lets this app start without a permission it lacks."),
        row("settings", "partial", listOf("app_launch", "intent", "perm_request", "open_portal"),
            "Opens settings pages (android.settings.* intents) and requests runtime permissions; it cannot change system settings itself (that needs WRITE_SECURE_SETTINGS, granted only over adb)."),
    )

    fun json(): JSONArray = JSONArray().also { arr -> ROWS.forEach { arr.put(it) } }
}
