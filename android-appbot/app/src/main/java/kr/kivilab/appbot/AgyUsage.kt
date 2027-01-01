package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Read-only Antigravity (agy) usage for `wkappbot_cli agent usage --model agy` / `Agent.cmd --usage --model agy`
 * (pure Kotlin, no Android imports). Contract: `android-appbot/docs/agent-usage-contract.md`.
 *
 * Quota figures come only from the CLI's own `antigravity usage --json` command: `command.data.groups[].buckets[]`
 * carries `remaining_fraction` (0..1) and `reset_time`. Every percentage is that server figure; a bucket outside 0..1 is
 * dropped, never clamped or derived. Local counters (`agy_busy` refusals, sector starts and outcomes, rate-limit hits and
 * the backoff release time) are read from [AgyUsageLedger], the append-only event file AgyDispatch writes. Anything the
 * phone cannot measure is reported as `status: "unmeasured"` with `available: false` and a reason - never a made-up number.
 */
internal object AgyUsage {
    const val MODEL = "agy"
    const val SOURCE_CLI = "agy-cli-usage"
    const val STATUS_VERIFIED = "verified"
    const val STATUS_UNVERIFIED = "unverified"
    const val STATUS_UNMEASURED = "unmeasured"
    /** A `usage --json` invocation on the phone finishes in under a second; this is only a runaway ceiling. */
    const val USAGE_MS = 15_000L
    private const val MAX_EPOCH = 4_102_444_800L
    private const val MAX_NAME = 80
    private const val WEEK_MINUTES = 7 * 24 * 60
    private const val FIVE_HOUR_MINUTES = 5 * 60
    private val SAFE_TOKEN = Regex("[A-Za-z0-9_-]{1,40}")
    private val NOT_SIGNED_IN = Regex("(?i)not (signed|logged) in|login required|sign-in required")
    /** The spent-family-quota wording the desktop harness already recognises (wkroot-launch `quotaResetHours`). */
    private val QUOTA_WORDS = Regex("(?i)individual quota reached|resource_exhausted|quota.*exceeded|usage limit|rate.?limit|too many requests")
    /** A bare number in a sentence is not an HTTP 429: the number has to sit beside an HTTP/rate-limit word. */
    private val HTTP_429 = Regex("(?i)(?:http|status|error|code)\\D{0,12}429\\b|\\b429\\b\\D{0,20}(?:too many|rate|quota|limit)")
    private val RESETS_IN = Regex("(?i)resets? in\\s+(?:(\\d+)\\s*h)?\\s*(?:(\\d+)\\s*m)?")

    /** A rate-limit sign in agy's own output; [resetAt] is Unix seconds only when the text states "Resets in NhMm". */
    class RateLimit(val resetAt: Long?)

    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0

    private fun iso(epochSeconds: Long) = Instant.ofEpochSecond(epochSeconds).toString()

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
                ?: runCatching { Instant.parse(s).epochSecond }.getOrNull()
        }
        else -> null
    }

    private fun safeName(raw: String?): String? =
        raw?.replace(Regex("[\\p{Cntrl}]"), " ")?.trim()?.take(MAX_NAME)?.takeIf { it.isNotEmpty() }

    /** The honest "no percentage" answer for agy: same core fields as the codex answer plus empty groups. */
    fun unverified(model: String, reason: String, message: String, source: String = SOURCE_CLI): JSONObject =
        JSONObject().put("ok", true).put("model", model).put("status", STATUS_UNVERIFIED).put("source", source)
            .put("reason", reason).put("message", message)
            .put("weekly", JSONObject.NULL).put("fiveHour", JSONObject.NULL)
            .put("groups", JSONArray()).put("windows", JSONArray())

    /**
     * Reads the CLI's `usage --json` answer. The command prints its `ERROR: logging before google.Init ...` line on the
     * merged stream before the JSON document, so the document is taken from the last JSON line (or the outer braces).
     * Only the group/bucket fields are echoed; stdout, the free-text `response` and any log line are never copied into
     * the answer, so a sign-in URL, a one-time code or any other text from the CLI cannot leak through it.
     */
    fun fromCliOutput(model: String, exit: Int, timedOut: Boolean, output: String, nowMillis: Long = 0): JSONObject {
        if (timedOut) return unverified(model, "usage_command_timeout",
            "the agy usage command did not finish within ${USAGE_MS / 1000}s; no percentage was read")
        if (exit != 0) {
            if (NOT_SIGNED_IN.containsMatchIn(output)) return unverified(model, "not_signed_in",
                "the agy CLI is not signed in on this phone; no usage percentage was read")
            return unverified(model, "usage_command_exit_$exit",
                "the agy usage command exited with code $exit; no percentage was read")
        }
        val root = findJson(output)
            ?: return unverified(model, "invalid_usage_response",
                "the agy usage command returned no readable JSON; no percentage was read")
        val declared = str(root, "status")
        if (declared != null && !declared.equals("SUCCESS", ignoreCase = true)) {
            val safe = declared.uppercase().takeIf { SAFE_TOKEN.matches(it) } ?: "ERROR"
            return unverified(model, "usage_command_status_$safe",
                "the agy usage command answered $safe; no percentage was read")
        }
        val groupsArr = root.optJSONObject("command")?.optJSONObject("data")?.optJSONArray("groups")
        val groups = ArrayList<JSONObject>()
        val all = ArrayList<JSONObject>()
        if (groupsArr != null) {
            for (g in 0 until groupsArr.length()) {
                val gObj = groupsArr.optJSONObject(g) ?: continue
                val gName = safeName(str(gObj, "name")) ?: continue
                val buckets = gObj.optJSONArray("buckets") ?: continue
                val windows = ArrayList<JSONObject>()
                for (b in 0 until buckets.length()) {
                    val w = window(buckets.optJSONObject(b), gName) ?: continue
                    windows += w
                    all += w
                }
                if (windows.isEmpty()) continue
                val group = JSONObject().put("name", gName)
                group.put("windows", JSONArray().also { a -> windows.forEach { a.put(JSONObject(it.toString())) } })
                group.put("weekly", copyOrNull(windows.firstOrNull { it.optString("kind") == "weekly" }))
                group.put("fiveHour", copyOrNull(windows.firstOrNull { it.optString("kind") == "fiveHour" }))
                groups += group
            }
        }
        if (all.isEmpty()) return unverified(model, "no_usage_in_response",
            "the agy usage response carried no readable remaining quota; no percentage was read")
        val weekly = all.firstOrNull { it.optString("kind") == "weekly" }
        val fiveHour = all.firstOrNull { it.optString("kind") == "fiveHour" }
        val windowsArr = JSONArray()
        all.forEach { windowsArr.put(JSONObject(it.toString())) }
        val groupsOut = JSONArray()
        groups.forEach { groupsOut.put(it) }
        return JSONObject().put("ok", true).put("model", model).put("status", STATUS_VERIFIED).put("source", SOURCE_CLI)
            .put("weekly", copyOrNull(weekly)).put("fiveHour", copyOrNull(fiveHour))
            .put("groups", groupsOut).put("windows", windowsArr)
            .put("message", summary(model, groups))
    }

    private fun copyOrNull(o: JSONObject?): Any = if (o == null) JSONObject.NULL else JSONObject(o.toString())

    private fun window(b: JSONObject?, group: String): JSONObject? {
        if (b == null) return null
        val fraction = num(b, "remaining_fraction") ?: return null
        if (!fraction.isFinite() || fraction < 0.0 || fraction > 1.0) return null
        val remaining = fraction * 100.0
        val used = 100.0 - remaining
        val raw = str(b, "window").orEmpty().trim().lowercase()
        val kind = when (raw) {
            "weekly" -> "weekly"
            "5h", "5-hour", "5_hour", "fivehour", "five-hour" -> "fiveHour"
            else -> "window"
        }
        val o = JSONObject().put("group", group).put("kind", kind)
            .put("remainingPct", round2(remaining)).put("usedPct", round2(used))
        when (kind) {
            "weekly" -> o.put("windowMinutes", WEEK_MINUTES)
            "fiveHour" -> o.put("windowMinutes", FIVE_HOUR_MINUTES)
        }
        safeName(str(b, "id"))?.takeIf { SAFE_TOKEN.matches(it) }?.let { o.put("bucketId", it) }
        val resets = epochSeconds(b.opt("reset_time"))?.takeIf { it in 1..MAX_EPOCH }
        if (resets != null) {
            o.put("resetsAt", resets)
            o.put("resetAt", iso(resets))
        }
        return o
    }

    private fun summary(model: String, groups: List<JSONObject>): String {
        val parts = groups.mapNotNull { g ->
            val windows = g.optJSONArray("windows") ?: return@mapNotNull null
            val list = ArrayList<String>()
            for (i in 0 until windows.length()) {
                val w = windows.optJSONObject(i) ?: continue
                val label = when (w.optString("kind")) {
                    "weekly" -> "weekly"
                    "fiveHour" -> "5h"
                    else -> "window"
                }
                val resets = if (w.has("resetsAt")) " (resets ${w.optString("resetAt")})" else ""
                list += "$label ${w.optDouble("remainingPct")}% left$resets"
            }
            if (list.isEmpty()) null else "${g.optString("name")} " + list.joinToString(", ")
        }
        return "$model: " + parts.joinToString("; ")
    }

    /** The last JSON document in the merged CLI output (after the `ERROR: logging before google.Init` line). */
    private fun findJson(output: String): JSONObject? {
        val lines = output.lines()
        for (i in lines.indices.reversed()) {
            val line = lines[i].trim()
            if (!line.startsWith("{") || !line.endsWith("}")) continue
            runCatching { JSONObject(line) }.getOrNull()?.let { if (it.has("command") || it.has("status")) return it }
        }
        val from = output.indexOf('{')
        val to = output.lastIndexOf('}')
        if (from >= 0 && to > from) {
            runCatching { JSONObject(output.substring(from, to + 1)) }.getOrNull()?.let { if (it.has("command") || it.has("status")) return it }
        }
        return null
    }

    /**
     * A rate-limit sign in the text agy printed: a spent-quota / rate-limit phrase, or an HTTP 429 next to an HTTP or
     * rate-limit word. A reset time is returned only when the text states `Resets in NhMm` (the harness's existing
     * family-quota wording); otherwise the limitation is reported without a time rather than guessed.
     */
    fun detectRateLimit(text: String, nowMillis: Long): RateLimit? {
        if (text.isEmpty()) return null
        if (!QUOTA_WORDS.containsMatchIn(text) && !HTTP_429.containsMatchIn(text)) return null
        val m = RESETS_IN.find(text) ?: return RateLimit(null)
        val hours = m.groupValues.getOrNull(1)?.toLongOrNull() ?: 0L
        val minutes = m.groupValues.getOrNull(2)?.toLongOrNull() ?: 0L
        val seconds = hours * 3600L + minutes * 60L
        if (seconds <= 0L) return RateLimit(null)
        val nowSec = nowMillis / 1000L
        val at = nowSec + seconds
        val valid = nowSec in 1..MAX_EPOCH && at <= MAX_EPOCH
        return RateLimit(if (valid) at else null)
    }

    /** The codex answer with the agy section added beside its own fields; every codex field is left as it was. */
    fun attach(codexAnswer: JSONObject, agySection: JSONObject): JSONObject =
        JSONObject(codexAnswer.toString()).put("agy", agySection)

    /**
     * Counts the local agy facts the phone can measure: sector starts and outcomes, `agy_busy` refusals and rate-limit
     * hits recorded in the ledger (today in the device's time zone, and all time), the live busy state, the backoff
     * release time, and the agy CLI's own `cli-*.log` files. [ledgerLines] is the ledger file's lines; a line that is
     * not a valid event is skipped. Nothing here is derived from any other source.
     */
    fun measured(
        ledgerLines: List<String>,
        logDir: File?,
        nowMillis: Long,
        runningSectors: Int,
        processRunning: Boolean
    ): JSONObject {
        val nowSec = nowMillis / 1000L
        val today = localDate(nowMillis)
        var startsToday = 0; var okToday = 0; var failedToday = 0; var timeoutToday = 0; var stoppedToday = 0
        var needsLoginToday = 0; var busyToday = 0; var limitedToday = 0
        var startsTotal = 0; var okTotal = 0; var failedTotal = 0; var timeoutTotal = 0; var stoppedTotal = 0
        var needsLoginTotal = 0; var busyTotal = 0; var limitedTotal = 0
        var lastStart: Long? = null; var lastEnd: Long? = null; var lastBusy: Long? = null; var lastLimited: Long? = null
        var lastOutcome: String? = null
        var firstEvent: Long? = null
        var lastLimitedResetAt: Long? = null
        var lastLimitedHadReset = false
        var lastLimitedWasRate = false
        for (line in ledgerLines) {
            val o = runCatching { JSONObject(line) }.getOrNull() ?: continue
            val ts = o.optLong("ts", -1L).takeIf { it > 0L } ?: continue
            if (firstEvent == null || ts < firstEvent) firstEvent = ts
            val isToday = localDate(ts) == today
            when (o.optString("e")) {
                "refused" -> {
                    val code = o.optString("code")
                    if (code == "agy_busy") {
                        busyTotal++; if (isToday) busyToday++
                        if (lastBusy == null || ts > lastBusy) lastBusy = ts
                    } else if (code == "needs_login") {
                        needsLoginTotal++; if (isToday) needsLoginToday++
                    }
                }
                "start" -> {
                    startsTotal++; if (isToday) startsToday++
                    if (lastStart == null || ts > lastStart) lastStart = ts
                }
                "end" -> {
                    val outcome = o.optString("outcome").takeIf { SAFE_TOKEN.matches(it) } ?: "failed"
                    when (outcome) {
                        "ok" -> { okTotal++; if (isToday) okToday++ }
                        "timeout" -> { timeoutTotal++; if (isToday) timeoutToday++ }
                        "stopped" -> { stoppedTotal++; if (isToday) stoppedToday++ }
                        "needs_login" -> { needsLoginTotal++; if (isToday) needsLoginToday++ }
                        else -> { failedTotal++; if (isToday) failedToday++ }
                    }
                    if (lastEnd == null || ts > lastEnd) { lastEnd = ts; lastOutcome = outcome }
                    if (o.optBoolean("rateLimited", false)) {
                        limitedTotal++; if (isToday) limitedToday++
                        if (lastLimited == null || ts > lastLimited) {
                            lastLimited = ts
                            lastLimitedHadReset = o.has("resetAt")
                            lastLimitedResetAt = epochSeconds(o.opt("resetAt"))?.takeIf { it in 1..MAX_EPOCH }
                            lastLimitedWasRate = true
                        }
                    }
                }
            }
        }
        fun isoOrNull(ms: Long?): Any = if (ms == null) JSONObject.NULL else iso(ms / 1000L)
        val todayObj = JSONObject().put("starts", startsToday).put("ok", okToday).put("failed", failedToday)
            .put("timeout", timeoutToday).put("stopped", stoppedToday).put("needsLogin", needsLoginToday)
            .put("busyRefusals", busyToday).put("rateLimitHits", limitedToday)
        val totalObj = JSONObject().put("starts", startsTotal).put("ok", okTotal).put("failed", failedTotal)
            .put("timeout", timeoutTotal).put("stopped", stoppedTotal).put("needsLogin", needsLoginTotal)
            .put("busyRefusals", busyTotal).put("rateLimitHits", limitedTotal)
        val last = JSONObject().put("startAt", isoOrNull(lastStart)).put("endAt", isoOrNull(lastEnd))
            .put("busyRefusalAt", isoOrNull(lastBusy)).put("rateLimitAt", isoOrNull(lastLimited))
            .put("outcome", lastOutcome ?: JSONObject.NULL)
        val backoff = JSONObject()
        if (lastLimitedWasRate && !lastLimitedHadReset) {
            backoff.put("available", false).put("status", STATUS_UNMEASURED)
                .put("reason", "reset_time_not_reported_by_agy")
                .put("active", JSONObject.NULL).put("until", JSONObject.NULL)
        } else if (lastLimitedWasRate && lastLimitedResetAt == null) {
            backoff.put("available", false).put("status", STATUS_UNMEASURED)
                .put("reason", "reset_time_out_of_range")
                .put("active", JSONObject.NULL).put("until", JSONObject.NULL)
        } else if (lastLimitedResetAt != null) {
            val active = lastLimitedResetAt > nowSec
            backoff.put("available", true).put("status", "measured").put("active", active)
                .put("until", if (active) iso(lastLimitedResetAt) else JSONObject.NULL)
                .put("lastRateLimitAt", iso(lastLimited!! / 1000L))
        } else {
            backoff.put("available", true).put("status", "measured").put("active", false).put("until", JSONObject.NULL)
        }
        val measured = JSONObject()
            .put("today", todayObj).put("total", totalObj).put("last", last)
            .put("since", isoOrNull(firstEvent))
            .put("backoff", backoff)
            .put("now", JSONObject().put("runningSectors", runningSectors).put("processRunning", processRunning))
            .put("agyCliLogs", cliLogCounts(logDir, nowMillis))
        return measured
    }

    /** The agy CLI writes one `cli-YYYYMMDD_HHMMSS.log` per run under `<home>/.gemini/antigravity-cli/log`. */
    private fun cliLogCounts(logDir: File?, nowMillis: Long): JSONObject {
        if (logDir == null || !logDir.isDirectory) return JSONObject().put("available", false).put("status", STATUS_UNMEASURED)
            .put("reason", "agy_log_dir_missing")
        val today = localDate(nowMillis)
        val files = runCatching { logDir.listFiles { f -> f.isFile && f.name.startsWith("cli-") && f.name.endsWith(".log") } }
            .getOrNull() ?: return JSONObject().put("available", false).put("status", STATUS_UNMEASURED).put("reason", "agy_log_dir_unreadable")
        var todayCount = 0
        var latest = 0L
        for (f in files) {
            val t = f.lastModified()
            if (t > 0L && localDate(t) == today) todayCount++
            if (t > latest) latest = t
        }
        val o = JSONObject().put("available", true).put("status", "measured")
            .put("total", files.size).put("today", todayCount)
        if (latest > 0L) o.put("latestAt", iso(latest / 1000L)) else o.put("latestAt", JSONObject.NULL)
        return o
    }

    private fun localDate(epochMillis: Long): LocalDate =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).toLocalDate()

    /**
     * Adds the local measurements and the honest `unmeasured` block to a quota answer from [fromCliOutput] or
     * [unverified]. A quota answer that is not `verified` is marked `available: false` and its reason is repeated under
     * `unmeasured.quota`; a backoff whose reset time the CLI did not state is listed as unmeasured too.
     */
    fun withLocal(
        quota: JSONObject,
        ledgerLines: List<String>,
        logDir: File?,
        nowMillis: Long,
        runningSectors: Int,
        processRunning: Boolean
    ): JSONObject {
        val measured = measured(ledgerLines, logDir, nowMillis, runningSectors, processRunning)
        quota.put("measured", measured)
        val unmeasured = JSONObject()
        val verified = quota.optString("status") == STATUS_VERIFIED
        quota.put("available", verified)
        if (!verified) {
            unmeasured.put("quota", JSONObject().put("available", false).put("status", STATUS_UNMEASURED)
                .put("reason", quota.optString("reason").ifBlank { "usage_unavailable" }))
        }
        val backoff = measured.optJSONObject("backoff")
        if (backoff != null && !backoff.optBoolean("available", true)) {
            unmeasured.put("backoffUntil", JSONObject().put("available", false).put("status", STATUS_UNMEASURED)
                .put("reason", backoff.optString("reason").ifBlank { "reset_time_not_reported_by_agy" }))
        }
        val logs = measured.optJSONObject("agyCliLogs")
        if (logs != null && !logs.optBoolean("available", true)) {
            unmeasured.put("agyCliLogs", JSONObject().put("available", false).put("status", STATUS_UNMEASURED)
                .put("reason", logs.optString("reason").ifBlank { "agy_log_dir_missing" }))
        }
        unmeasured.put("historyBeforeLedger", JSONObject().put("available", false).put("status", STATUS_UNMEASURED)
            .put("reason", "local sector, busy and rate-limit events are counted from the build that records them; earlier events were not recorded"))
        unmeasured.put("perModelQuota", JSONObject().put("available", false).put("status", STATUS_UNMEASURED)
            .put("reason", "agy_cli_reports_quota_per_model_group_only"))
        unmeasured.put("tokenUsage", JSONObject().put("available", false).put("status", STATUS_UNMEASURED)
            .put("reason", "agy_usage_command_reports_no_token_count"))
        quota.put("unmeasured", unmeasured)
        return quota
    }
}

/**
 * Append-only local event file for the agy road (`<files>/agy/usage-events.jsonl`), one JSON object per line:
 * `{"ts":millis,"e":"refused","code":"agy_busy"}`, `{"ts":millis,"e":"start","sector":"..."}` and
 * `{"ts":millis,"e":"end","sector":"...","outcome":"ok|failed|timeout|stopped","rateLimited":true,"resetAt":epochSec}`.
 * Writes are best-effort: a measurement failure never stops or alters a sector. The file is trimmed to its newest
 * entries when it grows past [MAX_BYTES].
 */
internal class AgyUsageLedger(private val file: File) {
    fun record(event: String, nowMillis: Long = System.currentTimeMillis(), fields: JSONObject.() -> Unit = {}) {
        val o = JSONObject().put("ts", nowMillis).put("e", event).apply(fields)
        synchronized(LOCK) {
            try {
                file.parentFile?.mkdirs()
                if (file.isFile && file.length() > MAX_BYTES) compact()
                file.appendText(o.toString() + "\n", Charsets.UTF_8)
            } catch (e: IOException) {
                // a measurement is never worth breaking a sector for
            }
        }
    }

    fun lines(): List<String> = synchronized(LOCK) {
        try {
            if (file.isFile && file.length() <= MAX_READ) file.readLines(Charsets.UTF_8) else emptyList()
        } catch (e: IOException) {
            emptyList()
        }
    }

    private fun compact() {
        val keep = file.readLines(Charsets.UTF_8).takeLast(MAX_KEEP)
        file.writeText(if (keep.isEmpty()) "" else keep.joinToString("\n") + "\n", Charsets.UTF_8)
    }

    companion object {
        private val LOCK = Any()
        const val MAX_BYTES = 512_000L
        const val MAX_KEEP = 500
        const val MAX_READ = 1_000_000L
    }
}
