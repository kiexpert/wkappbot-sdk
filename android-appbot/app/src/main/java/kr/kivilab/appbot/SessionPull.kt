package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pulls the session files the Cloudflare Worker recorded for calls that landed THERE (GET /v1/sessions, GET /v1/sessions/<id>.jsonl, authenticated
 * with a pairing that holds the sessions.read scope) and merges them into the local store, so the owner has one local history:
 *   files/sessions/wksig-<label>/<sessionId>.jsonl
 * The Worker file is the whole session (its retention is the cap), so the local copy is replaced atomically; rows keep their uuid/parentUuid chain.
 * The token is used for the requests only: it is never stored, logged or echoed.
 */
object SessionPull {
    fun interface Http { fun get(url: String, token: String): Pair<Int, String> }

    /** Plain HttpURLConnection; https only, bounded body. */
    val URL_HTTP = Http { url, token ->
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000; c.instanceFollowRedirects = false
        c.setRequestProperty("authorization", "Bearer $token")
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readNBytes(MAX_FILE_BYTES + 1).toString(Charsets.UTF_8) } ?: ""
        code to body
    }
    const val MAX_FILE_BYTES = 20 * 1024 * 1024
    const val MAX_SESSIONS = 100
    private val ID = Regex("^[0-9a-f]{32}~[A-Za-z0-9._:-]{1,128}$")

    fun pull(root: File, baseUrl: String, token: String, scope: CallerScope?, http: Http = URL_HTTP): JSONObject {
        val base = baseUrl.trim().trimEnd('/')
        if (!base.startsWith("https://") || token.isBlank()) return JSONObject().put("ok", false).put("error", "invalid_arguments").put("message", "baseUrl must be https:// and token is required")
        val list = http.get("$base/v1/sessions", token)
        if (list.first != 200) return JSONObject().put("ok", false).put("error", "list_failed").put("status", list.first)
        val sessions = runCatching { JSONObject(list.second).getJSONArray("sessions") }.getOrNull() ?: return JSONObject().put("ok", false).put("error", "bad_list")
        var pulled = 0; var bytes = 0L; val errors = JSONArray()
        for (i in 0 until minOf(sessions.length(), MAX_SESSIONS)) {
            val s = sessions.getJSONObject(i)
            val id = s.optString("id")
            if (!ID.matches(id)) { errors.put("bad id"); continue }
            val label = Caller.sanitize("wksig-" + s.optString("label", "unknown"))
            var sid = Caller.sanitize(id.substringAfter('~'))
            val r = runCatching { http.get("$base/v1/sessions/$id.jsonl", token) }.getOrNull()
            if (r == null || r.first != 200) { errors.put("fetch " + sid + " status " + (r?.first ?: -1)); continue }
            if (r.second.length > MAX_FILE_BYTES) { errors.put("too large $sid"); continue }
            if (!validJsonl(r.second)) { errors.put("not jsonl $sid"); continue }
            val dir = File(root, label).also { it.mkdirs() }
            // a session file another caller already pulled stays theirs: this caller gets its own copy
            val owner = File(dir, "$sid.owner")
            // another caller's or another app's copy is never written over: this one gets a name of its own
            val app = File(dir, "$sid.client")
            if (scope != null && owner.exists() && (owner.readText().trim() != scope.owner || app.exists() && app.readText().trim() != scope.client))
                sid = "$sid-${scope.owner}-${scope.client}"
            if (scope != null) {
                File(dir, "$sid.owner").also { if (!it.exists()) it.writeText(scope.owner) }
                File(dir, "$sid.client").also { if (!it.exists()) it.writeText(scope.client) } // the app that pulled it reads it
            }
            val tmp = File(dir, "$sid.jsonl.tmp"); tmp.writeText(r.second)
            if (!tmp.renameTo(File(dir, "$sid.jsonl"))) { File(dir, "$sid.jsonl").delete(); tmp.renameTo(File(dir, "$sid.jsonl")) }
            pulled++; bytes += r.second.length
        }
        return JSONObject().put("ok", true).put("pulled", pulled).put("bytes", bytes).put("errors", errors)
    }

    /** Every non-blank line is a JSON object carrying the transcript keys, or the file is refused. */
    fun validJsonl(text: String): Boolean = text.lineSequence().filter { it.isNotBlank() }.all { l ->
        runCatching { JSONObject(l) }.getOrNull()?.let { it.has("type") && it.has("uuid") && it.has("sessionId") } == true
    }
}
