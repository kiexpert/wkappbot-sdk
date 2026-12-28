package kr.kivilab.appbot

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** Read-only public GitHub Actions. Never reads stored credentials (the owner gate may pass one in) or accepts a URL. */
internal object PublicSdkActions {
    private const val USAGE = "usage: git actions status|wait OWNER/REPO RUN_ID [--expect-sha SHA]"
    private val repositoryPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9_.-]{1,100}")
    private val shaPattern = Regex("[0-9a-fA-F]{40}")
    private val idPattern = Regex("[1-9][0-9]{0,18}")
    private val active = setOf("queued", "in_progress", "waiting", "pending", "requested")
    private val conclusions = setOf("success", "failure", "neutral", "cancelled", "skipped", "timed_out", "action_required", "stale", "startup_failure")
    private val inFlight = java.util.concurrent.Semaphore(1)

    internal data class Query(val wait: Boolean, val repository: String, val id: Long, val sha: String?)
    internal fun parse(args: List<String>): Query? {
        if (args.size !in setOf(5, 7) || args.take(2) != listOf("git", "actions") ||
            args[2] !in setOf("status", "wait") || !repositoryPattern.matches(args[3]) ||
            args[3].substringAfter('/') in setOf(".", "..") || !idPattern.matches(args[4])) return null
        val id = args[4].toLongOrNull() ?: return null
        if (args.size == 7 && (args[5] != "--expect-sha" || !shaPattern.matches(args[6]))) return null
        return Query(args[2] == "wait", args[3].lowercase(Locale.ROOT), id, args.getOrNull(6)?.lowercase(Locale.ROOT))
    }

    private fun error(reason: String) = JSONObject().put("ok", false).put("error", reason)
    fun call(args: List<String>): JSONObject {
        val query = parse(args) ?: return error(USAGE)
        if (!inFlight.tryAcquire()) return error("actions_read_busy")
        return try {
            val started = System.nanoTime()
            evaluate(query, ::getRun, { (System.nanoTime() - started) / 1_000_000 }, { Thread.sleep(it) })
        } finally {
            inFlight.release()
        }
    }

    internal fun evaluate(query: Query, get: (String, Long) -> Pair<Int, JSONObject?>, millis: () -> Long,
                          sleep: (Long) -> Unit): JSONObject {
        for (index in 0..2) {
            val (code, body) = try { get(query.repository, query.id) } catch (_: java.io.IOException) {
                return error("actions_network_error")
            } catch (_: org.json.JSONException) {
                return error("actions_invalid_response")
            }
            if (code != 200) return error(when (code) {
                401, 403, 429 -> "actions_access_denied_or_rate_limited"
                404 -> "actions_run_not_found"
                in 300..399 -> "actions_redirect_refused"
                else -> "actions_http_error"
            }).put("http_status", code)
            val sha = body?.optString("head_sha").orEmpty().lowercase(Locale.ROOT)
            val attempt = body?.optLong("run_attempt", 0) ?: 0
            val status = body?.optString("status").orEmpty()
            val outcome = body?.optString("conclusion").orEmpty()
            val returnedRepo = body?.optJSONObject("repository")?.optString("full_name").orEmpty()
            if (!returnedRepo.equals(query.repository, ignoreCase = true)) return error("actions_repository_mismatch")
            if (body?.optLong("id", -1) != query.id || !shaPattern.matches(sha) || attempt <= 0 ||
                (status != "completed" && status !in active) || (status == "completed" && outcome !in conclusions))
                return error("actions_invalid_response")
            if (query.sha != null && query.sha != sha) return error("actions_head_sha_mismatch")
            val result = JSONObject().put("ok", true).put("repository", query.repository).put("run_id", query.id)
                .put("run_attempt", attempt).put("head_sha", sha).put("status", status)
                .put("terminal", status == "completed")
                .put("url", "https://github.com/${query.repository}/actions/runs/${query.id}")
            if (status == "completed") return result.put("conclusion", outcome)
            if (!query.wait) return result
            if (index == 2 || millis() >= 4000) return result.put("wait_expired", true)
            try { sleep(2000) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return error("actions_wait_interrupted")
            }
            if (millis() >= 6000) return result.put("wait_expired", true)
        }
        return error("actions_wait_expired")
    }

    private fun getRun(repository: String, id: Long): Pair<Int, JSONObject?> {
        return getJson("/repos/$repository/actions/runs/$id", 128 * 1024)
    }

    internal fun getJson(path: String, maxBytes: Int, allowArray: Boolean = false, token: String? = null,
                         deadlineMs: Int = 2500): Pair<Int, JSONObject?> {
        val connection = URL("https://api.github.com$path").openConnection() as HttpsURLConnection
        return try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 2500
            connection.readTimeout = deadlineMs
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connection.setRequestProperty("User-Agent", "WKAppBot-Android")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            val code = connection.responseCode
            if (code != 200) return code to null
            val body = connection.inputStream.use { input ->
                val started = System.nanoTime()
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    if ((System.nanoTime() - started) / 1_000_000 >= deadlineMs) throw java.io.IOException("body deadline")
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > maxBytes) throw java.io.IOException("body limit")
                    out.write(buffer, 0, count)
                }
                out.toString("UTF-8")
            }
            code to if (allowArray && body.trimStart().startsWith("["))
                JSONObject().put("_items", org.json.JSONArray(body))
                    .put("_has_next", connection.getHeaderField("Link")?.contains("rel=\"next\"") == true)
            else JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }
}
