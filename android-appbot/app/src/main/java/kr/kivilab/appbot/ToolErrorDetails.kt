package kr.kivilab.appbot

import org.json.JSONObject

/** A small MCP diagnostic, not a copy of the legacy tool payload. */
internal object ToolErrorDetails {
    private const val MAX_LEGACY_CHARS = 8_192
    private val codes = setOf(
        "invalid_arguments", "unexpected_arguments", "invalid_target", "invalid_limits",
        "accessibility_unavailable", "no_window", "window_not_available", "tree_unavailable",
        "window_changed", "invalid_window", "ambiguous_window", "a11y_off", "no_list",
        "not_installed", "offscreen_refused", "no_display", "no_bounds", "out_of_display",
        "no_match", "not_found", "ambiguous_target", "stale_ref", "no_scrollable", "no_selection",
        "no_editable", "no_focused_input", "missing_text", "not_editable", "out_of_range",
        "gestures_disabled", "gesture_failed", "click_failed", "type_failed", "scroll_failed",
        "select_failed", "copy_failed", "cut_failed", "paste_failed", "ime_action_failed", "end_of_list", "timeout", "unsupported",
        "no_screenshot_access", "too_frequent", "secure_window", "screenshot_failed", "internal_error",
        "pairing_required", "local_session_required", "unsupported_route", "invalid_wake_target",
        "harness_denied", "not_implemented", "line_too_long",
        "github_no_matching_current_enrollment", "github_invalid_response", "github_network_error",
        "github_log_redirect_refused", "github_output_too_large", "github_auth_required",
        "github_not_found_or_private", "github_not_found_or_no_permission", "github_rate_limited",
        "github_access_denied", "github_access_denied_or_rate_limited", "github_http_error",
        "github_redirect_refused", "github_job_logs_expired", "github_diff_unavailable",
        "github_pr_identity_mismatch", "github_patch_file_limit_or_unknown_count",
        "github_patch_file_list_changed", "github_patch_revision_changed", "github_pr_patch_deadline",
        "github_conflict_verify_before_retry", "github_graphql_operation_unconfirmed",
        "github_pr_not_open", "github_pr_state_unconfirmed", "github_merge_not_confirmed",
        "github_verification_pending", "github_write_outcome_unknown_verify_before_retry",
        "github_write_rejected", "github_write_response_unconfirmed",
        "android_overlay_permission_required", "android_service_start_blocked", "overlay_service_unavailable"
    )
    private val fixedCodes = setOf("tool_busy", "harness_denied", "no_window", "accessibility_unavailable")
    private val nodeWriteCodes = setOf(
        "INVALID_TARGET", "ACCESSIBILITY_DISABLED", "STALE_WINDOW", "TARGET_NOT_FOUND",
        "AMBIGUOUS_TARGET", "INCOMPLETE_TREE", "UNSUPPORTED_TARGET", "STALE_TARGET",
        "WRITE_REJECTED", "WRITE_UNVERIFIED"
    )
    private val folders = setOf("saf_list", "saf_stat", "saf_read", "saf_write")
    private val media = setOf("media_list", "media_read")

    fun attach(result: JSONObject, tool: String, fixedCode: String? = null) {
        if (result.opt("isError") != true || !result.isNull("structuredContent")) return
        val block = result.optJSONArray("content")?.optJSONObject(0)
        val text = if (block?.optString("type") == "text") block.opt("text") as? String else null
        val error = fixedCode?.takeIf { it in fixedCodes }
            ?: classify(tool, text)
        result.put("structuredContent", JSONObject().put("schemaVersion", 1)
            .put("ok", false).put("error", error))
    }

    private fun classify(tool: String, text: String?): String {
        if (text == null || text.length > MAX_LEGACY_CHARS) return "tool_failed"
        if (text in codes) return text
        val payload = runCatching { JSONObject(text) }.getOrNull() ?: return "tool_failed"
        val code = payload.opt("error") as? String
        if (code != null && code in codes) return code
        if (tool == "a11y_type" || tool == "wkappbot_cli") {
            val writeCode = payload.opt("code") as? String
            if (writeCode != null && writeCode in nodeWriteCodes) return writeCode
        }
        if (tool in folders && payload.opt("needsGrant") == true) return "folder_grant_required"
        if (tool in media && payload.optJSONArray("needsPermission") != null) return "permission_required"
        return "tool_failed"
    }
}
