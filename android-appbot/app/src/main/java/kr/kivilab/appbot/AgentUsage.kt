package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.Locale

/**
 * Read-only Codex usage for `wkappbot_cli agent usage` / `exec Agent.cmd --usage` (pure Kotlin, no Android imports).
 * Contract: `android-appbot/docs/agent-usage-contract.md`.
 *
 * Every percentage is the server's own figure: `remainingPct = 100 - used_percent` from the ChatGPT/Codex usage endpoint
 * or a codex_balance snapshot. A source that carries only USED tokens (codex_balance.json `source=sqlite-auto`), a
 * percentage outside 0..100, a snapshot with no recorded time or with an elapsed reset time, or no window at all answers
 * `unverified` with a reason; no percentage is computed or shown.
 */
internal object AgentUsage {
    const val STATUS_VERIFIED = "verified"
    const val STATUS_UNVERIFIED = "unverified"
    const val WEEK_MINUTES = 7 * 24 * 60
    const val SESSION_MINUTES = 5 * 60
    /** A window is called `fiveHour` only near five hours; any other length keeps its own `windowMinutes` and kind `window`. */
    const val FIVE_HOUR_MIN = 240
    const val FIVE_HOUR_MAX = 360
    const val SOURCE_WHAM = "chatgpt-wham-usage"
    const val SOURCE_SESSION_LOG = "codex-session-log"
    const val SOURCE_CLI_STATUS = "codex-cli-status"
    const val SOURCE_BALANCE = "codex-balance"
    const val SOURCE_NONE = "none"

    private val SAFE_ACCOUNT = Regex("[A-Za-z0-9_-]{1,128}")
    /** A reset time after 2100-01-01 cannot be real and would overflow Instant; such a value is dropped. */
    private const val MAX_EPOCH = 4_102_444_800L
    private const val MAX_RESET_AFTER_SECONDS = 315_360_000.0

    /** One server-reported rate-limit window. [remainingPct] is what is left, [usedPct] what the server says is used. */
    class Window(val remainingPct: Double, val usedPct: Double, val windowMinutes: Int?, val resetsAt: Long?)

    /** weekly | fiveHour | window (any other length, or a length the source omitted). */
    fun kindOf(w: Window): String {
        val m = w.windowMinutes ?: return "window"
        return when {
            m >= WEEK_MINUTES -> "weekly"
            m in FIVE_HOUR_MIN..FIVE_HOUR_MAX -> "fiveHour"
            else -> "window"
        }
    }

    /** The honest "no percentage" answer: the query ran, the data did not back a number. */
    fun unverified(model: String, reason: String, message: String, source: String = SOURCE_NONE): JSONObject =
        JSONObject().put("ok", true).put("model", model).put("status", STATUS_UNVERIFIED).put("source", source)
            .put("reason", reason).put("message", message).put("weekly", JSONObject.NULL).put("fiveHour", JSONObject.NULL)
            .put("windows", JSONArray())

    fun verified(model: String, source: String, windows: List<Window>, planType: String? = null): JSONObject {
        val weekly = windows.firstOrNull { kindOf(it) == "weekly" }
        val fiveHour = windows.firstOrNull { kindOf(it) == "fiveHour" }
        val o = JSONObject().put("ok", true).put("model", model).put("status", STATUS_VERIFIED).put("source", source)
        if (!planType.isNullOrBlank()) o.put("planType", planType.trim())
        o.put("weekly", weekly?.let { windowJson(it) } ?: JSONObject.NULL)
        o.put("fiveHour", fiveHour?.let { windowJson(it) } ?: JSONObject.NULL)
        o.put("windows", JSONArray().also { arr -> windows.forEach { arr.put(windowJson(it).put("kind", kindOf(it))) } })
        o.put("message", summary(model, windows))
        return o
    }

    private fun windowJson(w: Window): JSONObject {
        val o = JSONObject().put("remainingPct", round2(w.remainingPct)).put("usedPct", round2(w.usedPct))
        w.windowMinutes?.let { o.put("windowMinutes", it) }
        w.resetsAt?.let { o.put("resetsAt", it); o.put("resetAt", iso(it)) }
        return o
    }

    private fun summary(model: String, windows: List<Window>): String {
        val parts = windows.map { w ->
            val name = when (kindOf(w)) {
                "weekly" -> "weekly"
                "fiveHour" -> "5h"
                else -> w.windowMinutes?.let { "window ${it}m" } ?: "window"
            }
            val resets = w.resetsAt?.let { epoch -> " (resets ${iso(epoch)})" }.orEmpty()
            "$name ${round2(w.remainingPct)}% left$resets"
        }
        return "$model: " + parts.joinToString(", ")
    }

    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0

    private fun iso(epochSeconds: Long) = java.time.Instant.ofEpochSecond(epochSeconds).toString()

    /** A string member, or null when missing or JSON null (Android's optString would return the text "null"). */
    private fun str(o: JSONObject?, key: String): String? {
        val v = o?.opt(key) ?: return null
        if (v == JSONObject.NULL) return null
        return v.toString().takeIf { it.isNotBlank() }
    }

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
        return Window(100.0 - used, used, minutes?.takeIf { it > 0 }, resetsAt?.takeIf { it in 1..MAX_EPOCH })
    }

    private fun epochSeconds(v: Any?): Long? = when (v) {
        is Number -> {
            val d = v.toDouble()
            when {
                !d.isFinite() || d <= 0.0 -> null
                d > 100_000_000_000.0 -> (d / 1000.0).toLong()
                else -> d.toLong()
            }
        }
        is String -> {
            val s = v.trim()
            s.toLongOrNull()?.let { epochSeconds(it) }
                ?: runCatching { java.time.Instant.parse(s).epochSecond }.getOrNull()
        }
        else -> null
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
        val windows = ArrayList<Window>()
        whamWindow(rate?.optJSONObject("primary_window"), nowSeconds)?.let { windows += it }
        whamWindow(rate?.optJSONObject("secondary_window"), nowSeconds)?.let { windows += it }
        if (windows.isEmpty()) {
            val h = headers.entries.associate { it.key.lowercase(Locale.ROOT) to it.value.trim() }
            headerWindow(h, "primary")?.let { windows += it }
            headerWindow(h, "secondary")?.let { windows += it }
        }
        if (windows.isEmpty()) return unverified(model, "no_usage_in_response",
            "the usage response carried no rate-limit window; no percentage was read")
        return verified(model, SOURCE_WHAM, windows, str(root, "plan_type"))
    }

    private fun whamWindow(o: JSONObject?, nowSeconds: Long): Window? {
        if (o == null) return null
        val used = num(o, "used_percent") ?: return null
        val seconds = num(o, "limit_window_seconds")?.takeIf { it.isFinite() && it > 0 }
        val minutes = seconds?.let { Math.ceil(it / 60.0).toInt() }
        var resetsAt = long(o, "reset_at")
        val after = num(o, "reset_after_seconds")?.takeIf { it.isFinite() && it > 0.0 && it <= MAX_RESET_AFTER_SECONDS }
        if ((resetsAt == null || resetsAt <= 0) && after != null && nowSeconds > 0 && nowSeconds <= MAX_EPOCH) resetsAt = nowSeconds + after.toLong()
        return window(used, minutes, resetsAt)
    }

    private fun headerWindow(h: Map<String, String>, slot: String): Window? {
        val used = h["x-codex-$slot-used-percent"]?.toDoubleOrNull() ?: return null
        val minutes = h["x-codex-$slot-window-minutes"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }?.toInt()
        val resetsAt = h["x-codex-$slot-reset-at"]?.toLongOrNull()
        return window(used, minutes, resetsAt)
    }

    /**
     * The desktop harness `codex_balance.json` snapshot. Only a real `remainingPct` inside 0..100 is trusted (a
     * `source=sqlite-auto` snapshot carries USED tokens `tokM` and no limit, so no percentage is derived from it). A snapshot
     * is `verified` only when it records when it was written (`capturedAt`/`asOf`) and its reset time has not passed
     * ([nowSeconds]); otherwise it is `unverified`. [liveReason] is the live lookup's failure reason, kept in the answer.
     */
    fun fromBalanceJson(model: String, text: String, nowSeconds: Long = 0, liveReason: String? = null): JSONObject {
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return annotate(unverified(model, "invalid_balance_snapshot",
                "the codex_balance snapshot was not readable JSON; no percentage was read"), null, liveReason)
        val declared = str(root, "source").orEmpty().trim()
        val source = if (declared == SOURCE_SESSION_LOG || declared == SOURCE_CLI_STATUS) declared else SOURCE_BALANCE
        val asOf = epochSeconds(root.opt("capturedAt") ?: root.opt("asOf"))?.takeIf { it in 1..MAX_EPOCH }
        var invalid = false
        fun balanceWindow(o: JSONObject?, minutes: Int): Window? {
            if (o == null) return null
            val left = num(o, "remainingPct") ?: return null
            if (!left.isFinite() || left < 0.0 || left > 100.0) { invalid = true; return null }
            val resetsAt = epochSeconds(o.opt("resetAt") ?: o.opt("resets_at"))
            return Window(left, 100.0 - left, minutes, resetsAt?.takeIf { it in 1..MAX_EPOCH })
        }
        val windows = listOfNotNull(
            balanceWindow(root.optJSONObject("weekly"), WEEK_MINUTES),
            balanceWindow(root.optJSONObject("fiveHour") ?: root.optJSONObject("five_hour"), SESSION_MINUTES))
        if (windows.isEmpty()) {
            val answer = when {
                invalid -> unverified(model, "remaining_pct_out_of_range",
                    "the snapshot's remaining percentage is outside 0..100; it is not trusted and no percentage is shown", source)
                declared == "sqlite-auto" -> unverified(model, "limit_unverified",
                    "the codex_balance snapshot (source sqlite-auto) carries USED tokens only and no remaining percentage; no percentage is calculated", source)
                else -> unverified(model, "no_remaining_pct",
                    "the codex_balance snapshot carries no remaining percentage; no percentage is calculated", source)
            }
            return annotate(answer, asOf, liveReason)
        }
        if (asOf == null) return annotate(unverified(model, "snapshot_time_unknown",
            "the codex_balance snapshot records no time (capturedAt); it cannot be shown as current", source), null, liveReason)
        // A window ends at its resetAt; when the snapshot records none, it ends one window length after asOf (weekly 7 days, 5h 5 hours).
        val expired = nowSeconds > 0 && windows.any { w ->
            val end = w.resetsAt ?: w.windowMinutes?.let { asOf + it * 60L }
            end != null && end <= nowSeconds
        }
        if (expired) return annotate(unverified(model, "snapshot_expired",
            "the codex_balance snapshot's reset time has already passed (asOf ${iso(asOf)}); it is not shown as current", source), asOf, liveReason)
        return annotate(verified(model, source, windows, str(root, "plan_type")), asOf, liveReason)
    }

    private fun annotate(answer: JSONObject, asOf: Long?, liveReason: String?): JSONObject {
        asOf?.let { answer.put("asOf", iso(it)) }
        if (!liveReason.isNullOrBlank()) answer.put("liveReason", liveReason)
        return answer
    }

    /** The ChatGPT account id (`https://api.openai.com/auth.chatgpt_account_id`) for the `ChatGPT-Account-Id` header; null when absent. */
    fun accountIdFromIdToken(idToken: String): String? {
        val pieces = idToken.split('.')
        if (pieces.size < 2) return null
        val payload = runCatching { String(Base64.getUrlDecoder().decode(pieces[1]), Charsets.UTF_8) }.getOrNull() ?: return null
        val claims = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        val auth = claims.optJSONObject("https://api.openai.com/auth")
        val raw = str(auth, "chatgpt_account_id") ?: str(claims, "chatgpt_account_id") ?: return null
        return raw.trim().takeIf { SAFE_ACCOUNT.matches(it) }
    }
}
