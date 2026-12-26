package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * What the app itself wrote and has not yet pushed: file paths, commit ids and the last push result.
 * Never file content, messages or credentials. It starts with the APK that records it.
 */
internal object OwnerGitJournal {
    private const val LIMIT = 50

    fun record(journal: JSONObject, verb: String, file: String?, commit: String?, ok: Boolean,
               error: String?, branch: String, now: Long): JSONObject {
        val next = JSONObject(journal.toString())
        fun list(key: String) = next.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        fun put(key: String, values: List<String>) { next.put(key, JSONArray(values.distinct().takeLast(LIMIT))) }
        if (verb == "push") next.put("last_push", JSONObject().put("ok", ok).put("branch", branch).put("at_ms", now)
            .put("error", error?.let(OwnerGitReads::redact) ?: JSONObject.NULL))
        if (!ok) return next
        when (verb) {
            "file-write", "file-edit" -> file?.let { put("uncommitted", list("uncommitted") + it) }
            "commit" -> {
                put("uncommitted", list("uncommitted") - setOfNotNull(file))
                commit?.let { put("unpushed", list("unpushed") + it) }
            }
            "push" -> put("unpushed", emptyList())
        }
        return next
    }

    fun describe(journal: JSONObject, out: JSONObject) {
        out.put("uncommitted_files", journal.optJSONArray("uncommitted") ?: JSONArray())
            .put("unpushed_commits", journal.optJSONArray("unpushed") ?: JSONArray())
            .put("last_push", journal.optJSONObject("last_push") ?: JSONObject.NULL)
    }
}
