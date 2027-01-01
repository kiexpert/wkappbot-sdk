package kr.kivilab.appbot

import org.json.JSONObject
import java.util.Base64
import java.util.Locale

/**
 * Read-only Codex usage for `wkappbot_cli agent usage` / `exec Agent.cmd --usage` (pure Kotlin, no Android imports).
 * Every percentage is the server's own figure: `remainingPct = 100 - used_percent` from the ChatGPT/Codex usage endpoint,
 * a codex session rollout, a codex_balance snapshot or the codex `/status` panel. A source that carries only USED tokens
 * (codex_balance.json `source=sqlite-auto`) or no window answers `unverified` with a reason; no percentage is computed.
 */
internal object AgentUsage {
    const val STATUS_VERIFIED = "verified"
    const val STATUS_UNVERIFIED = "unverified"
    const val WEEK_MINUTES = 7 * 24 * 60
    const val SESSION_MINUTES = 5 * 60
    const val SOURCE_WHAM = "chatgpt-wham-usage"
    const val SOURCE_SESSION_LOG = "codex-session-log"
    const val SOURCE_CLI_STATUS = "codex-cli-status"
    const val SOURCE_BALANCE = "codex-balance"
    const val SOURCE_NONE = "none"

    private val ANSI = Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val STATUS_LINE = Regex("""(?i)\b(weekly|5h|5-hour|5 hour)\s+limit\b[^\n%]*?(\d{1,3}(?:\.\d+)?)\s*%\s*left""")
    private val SAFE_ACCOUNT = Regex("[A-Za-z0-9_-]{1,128}")

    /** One server-reported rate-limit window. [remainingPct] is what is left, [usedPct] what the server says is used. */
    class Window(val remainingPct: Double, val usedPct: Double, val windowMinutes: Int?, val resetsAt: Long?)

    /** The honest "no percentage" answer: the query ran, the data did not back a number. */
    fun unverified(model: String, reason: String, message: String, source: String = SOURCE_NONE): JSONObject =
        JSONObject().put("ok", true).put("model", model).put("status", STATUS_UNVERIFIED).put("source", source)
            .put("reason", reason).put("message", message).put("weekly", JSONObject.NULL).put("fiveHour", JSONObject.NULL)

    fun verified(model: String, source: String, weekly: Window?, fiveHour: Window?, planType: String? = null): JSONObject {
        val o = JSONObject().put("ok", true).put("model", model).put("status", STATUS_VERIFIED).put("source", source)
        if (!planType.isNullOrBlank()) o.put("planType", planType.trim())
        o.put("weekly", weekly?.let { windowJson(it) } ?: JSONObject.NULL)
        o.put("fiveHour", fiveHour?.let { windowJson(it) } ?: JSONObject.NULL)
        o.put("message", summary(model, weekly, fiveHour))
        return o
    }

    private fun windowJson(w: Window): JSONObject {
        val o = JSONObject().put("remainingPct", round2(w.remainingPct)).put("usedPct", round2(w.usedPct))
        w.windowMinutes?.let { o.put("windowMinutes", it) }
        w.resetsAt?.let { o.put("resetsAt", it); o.put("resetAt", iso(it)) }
        return o
    }

    private fun summary(model: String, weekly: Window?, fiveHour: Window?): String {
        fun part(name: String, w: Window?): String? = w?.let {
            val left = round2(it.remainingPct)
            val resets = it.resetsAt?.let { epoch -> " (resets ${iso(epoch)})" }.orEmpty()
            "$name $left% left$resets"
        }
        val parts = listOfNotNull(part("weekly", weekly), part("5h", fiveHour))
        return "$model: " + parts.joinToString(", ")
    }

    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0

    private fun iso(epochSeconds: Long) = java.time.Instant.ofEpochSecond(epochSeconds).toString()

    private fun num(o: JSONObject?, key: String): Double? {
        val v = o?.opt(key) ?: return null
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }
    }

    private fun long(o: JSONObject?, key: String): Long? {
        val v = o?.opt(key) ?: return null
        return when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }
    }

    private fun window(used: Double?, minutes: Int?, resetsAt: Long?): Window? {
        if (used == null || !used.isFinite() || used < 0.0 || used > 100.0) return null
        return Window(100.0 - used, used, minutes, resetsAt?.takeIf { it > 0 })
    }

    /** Names each window by its own length: a week or more is Weekly, anything shorter is the 5-hour window. Only a window
     * whose length the source omits falls back to its slot (primary = 5h, secondary = weekly), as codex does. */
    private fun classify(primary: Window?, secondary: Window?): Pair<Window?, Window?> {
        var weekly: Window? = null
        var fiveHour: Window? = null
        fun place(w: Window?, slotIsWeekly: Boolean) {
            if (w == null) return
            val mins = w.windowMinutes
            val isWeekly = if (mins != null) mins >= WEEK_MINUTES else slotIsWeekly
            if (isWeekly) { if (weekly == null) weekly = w } else if (fiveHour == null) fiveHour = w
        }
        place(primary, slotIsWeekly = false)
        place(secondary, slotIsWeekly = true)
        return weekly to fiveHour
    }

    /** `GET /backend-api/wham/usage` (the request Codex's own /status makes): body `rate_limit.primary_window/secondary_window`,
     * falling back to the `x-codex-*` response headers when the body carries no window. */
    fun fromWhamUsage(model: String, status: Int, headers: Map<String, String>, body: String, nowSeconds: Long = 0): JSONObject {
        if (status != 200) return unverified(model, "usage_endpoint_status_$status",
            "the usage endpoint answered HTTP $status; no percentage was read")
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return unverified(model, "invalid_usage_response",
                "the usage endpoint returned no readable JSON; no percentage was read")
        val rate = root.optJSONObject("rate_limit")
        var primary = whamWindow(rate?.optJSONObject("primary_window"), nowSeconds)
        var secondary = whamWindow(rate?.optJSONObject("secondary_window"), nowSeconds)
        if (primary == null && secondary == null) {
            val h = headers.entries.associate { it.key.lowercase(Locale.ROOT) to it.value.trim() }
            primary = headerWindow(h, "primary")
            secondary = headerWindow(h, "secondary")
        }
        if (primary == null && secondary == null) return unverified(model, "no_usage_in_response",
            "the usage response carried no rate-limit window; no percentage was read")
        val (weekly, fiveHour) = classify(primary, secondary)
        return verified(model, SOURCE_WHAM, weekly, fiveHour, root.optString("plan_type"))
    }

    private fun whamWindow(o: JSONObject?, nowSeconds: Long): Window? {
        if (o == null) return null
        val used = num(o, "used_percent") ?: return null
        val seconds = num(o, "limit_window_seconds")
        val minutes = seconds?.takeIf { it > 0 }?.let { Math.ceil(it / 60.0).toInt() }
        var resetsAt = long(o, "reset_at")
        val after = num(o, "reset_after_seconds")
        if ((resetsAt == null || resetsAt <= 0) && after != null && after > 0 && nowSeconds > 0) resetsAt = nowSeconds + after.toLong()
        return window(used, minutes, resetsAt)
    }

    private fun headerWindow(h: Map<String, String>, slot: String): Window? {
        val used = h["x-codex-$slot-used-percent"]?.toDoubleOrNull() ?: return null
        val minutes = h["x-codex-$slot-window-minutes"]?.toDoubleOrNull()?.toInt()
        val resetsAt = h["x-codex-$slot-reset-at"]?.toLongOrNull()
        return window(used, minutes, resetsAt)
    }

    /** A codex session rollout (JSONL): the LAST `token_count` line carrying `rate_limits`. */
    fun fromSessionLog(model: String, text: String, nowSeconds: Long = 0): JSONObject {
        val lines = text.lineSequence().filter { it.contains("\"rate_limits\"") }.toList().asReversed()
        for (line in lines) {
            val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
            val payload = obj.optJSONObject("payload") ?: obj
            val limits = payload.optJSONObject("rate_limits") ?: obj.optJSONObject("rate_limits") ?: continue
            val primary = sessionWindow(limits.optJSONObject("primary"), nowSeconds)
            val secondary = sessionWindow(limits.optJSONObject("secondary"), nowSeconds)
            val (weekly, fiveHour) = classify(primary, secondary)
            if (weekly == null && fiveHour == null) continue
            return verified(model, SOURCE_SESSION_LOG, weekly, fiveHour, limits.optString("plan_type"))
        }
        return unverified(model, "no_usage_in_output", "the codex session log carried no rate-limit snapshot; no percentage was read")
    }

    private fun sessionWindow(o: JSONObject?, nowSeconds: Long): Window? {
        if (o == null) return null
        val used = num(o, "used_percent") ?: return null
        val minutes = num(o, "window_minutes")?.toInt()
        var resetsAt = long(o, "resets_at")
        val after = num(o, "reset_after_seconds")
        if ((resetsAt == null || resetsAt <= 0) && after != null && after > 0 && nowSeconds > 0) resetsAt = nowSeconds + after.toLong()
        return window(used, minutes, resetsAt)
    }

    /** The desktop harness `codex_balance.json` snapshot. Only a real `remainingPct` is trusted: a `source=sqlite-auto`
     * snapshot carries USED tokens (`tokM`) and no limit, so no percentage is derived from it. */
    fun fromBalanceJson(model: String, text: String): JSONObject {
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return unverified(model, "invalid_balance_snapshot", "the codex_balance snapshot was not readable JSON; no percentage was read")
        val declared = root.optString("source").trim()
        val source = if (declared == SOURCE_SESSION_LOG || declared == SOURCE_CLI_STATUS) declared else SOURCE_BALANCE
        var invalid = false
        fun balanceWindow(o: JSONObject?, minutes: Int): Window? {
            if (o == null) return null
            val left = num(o, "remainingPct") ?: return null
            if (!left.isFinite() || left < 0.0 || left > 100.0) { invalid = true; return null }
            val resetsAt = long(o, "resetAt") ?: long(o, "resets_at")
            return Window(left, 100.0 - left, minutes, resetsAt?.takeIf { it > 0 })
        }
        val weekly = balanceWindow(root.optJSONObject("weekly"), WEEK_MINUTES)
        val fiveHour = balanceWindow(root.optJSONObject("fiveHour") ?: root.optJSONObject("five_hour"), SESSION_MINUTES)
        if (weekly == null && fiveHour == null) {
            if (invalid) return unverified(model, "remaining_pct_out_of_range",
                "the snapshot's remaining percentage is outside 0..100; it is not trusted and no percentage is shown", source)
            if (declared == "sqlite-auto") return unverified(model, "limit_unverified",
                "the codex_balance snapshot (source sqlite-auto) carries USED tokens only and no remaining percentage; no percentage is calculated", source)
            return unverified(model, "no_remaining_pct",
                "the codex_balance snapshot carries no remaining percentage; no percentage is calculated", source)
        }
        return verified(model, source, weekly, fiveHour, root.optString("plan_type"))
    }

    /** The codex `/status` panel text (ANSI allowed): `5h limit ... 95% left` and `Weekly limit ... 78% left`. */
    fun fromStatusPanel(model: String, text: String): JSONObject {
        val clean = ANSI.replace(text, "")
        var weekly: Window? = null
        var fiveHour: Window? = null
        for (m in STATUS_LINE.findAll(clean)) {
            val left = m.groupValues[2].toDoubleOrNull() ?: continue
            if (!left.isFinite() || left < 0.0 || left > 100.0) continue
            val isWeekly = m.groupValues[1].lowercase(Locale.ROOT).startsWith("week")
            if (isWeekly && weekly == null) weekly = Window(left, 100.0 - left, WEEK_MINUTES, null)
            if (!isWeekly && fiveHour == null) fiveHour = Window(left, 100.0 - left, SESSION_MINUTES, null)
        }
        if (weekly == null && fiveHour == null) return unverified(model, "no_usage_in_output",
            "the codex status output carried no usage line; no percentage was read")
        return verified(model, SOURCE_CLI_STATUS, weekly, fiveHour)
    }

    /** The ChatGPT account id (`https://api.openai.com/auth.chatgpt_account_id`) for the `ChatGPT-Account-Id` header; null when absent. */
    fun accountIdFromIdToken(idToken: String): String? {
        val pieces = idToken.split('.')
        if (pieces.size < 2) return null
        val payload = runCatching { String(Base64.getUrlDecoder().decode(pieces[1]), Charsets.UTF_8) }.getOrNull() ?: return null
        val claims = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        val auth = claims.optJSONObject("https://api.openai.com/auth")
        val raw = auth?.optString("chatgpt_account_id")?.takeIf { it.isNotBlank() }
            ?: claims.optString("chatgpt_account_id").takeIf { it.isNotBlank() }
            ?: return null
        return raw.trim().takeIf { SAFE_ACCOUNT.matches(it) }
    }
}
