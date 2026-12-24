package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Default reply trim for provider objects: users become login + id, nested repositories keep identity only, and App
 * permission/event blocks and API URLs are dropped. Content (body, times, html_url, association, state) stays.
 */
internal object GitHubTrim {
    private val dropped = setOf("permissions", "events", "performed_via_github_app", "node_id", "gravatar_id", "_links", "_has_next", "url")
    private val keptUrls = setOf("html_url", "display_url", "target_url", "details_url", "archive_download_url")
    private val repositoryKeys = listOf("id", "full_name", "private", "fork", "default_branch", "html_url")

    fun row(o: JSONObject): JSONObject {
        if (o.opt("login") is String && o.has("id")) return pick(o, listOf("login", "id"))
        if (o.opt("full_name") is String && o.has("owner")) return pick(o, repositoryKeys)
        val out = JSONObject()
        for (key in o.keys()) {
            if (key in dropped || key.endsWith("_url") && key !in keptUrls) continue
            out.put(key, value(o.get(key)))
        }
        return out
    }

    fun rows(a: JSONArray) = JSONArray().also { out -> for (i in 0 until a.length()) out.put(value(a.get(i))) }

    private fun value(v: Any): Any = when (v) {
        is JSONObject -> row(v)
        is JSONArray -> rows(v)
        else -> v
    }

    private fun pick(o: JSONObject, keys: List<String>) = JSONObject().also { out -> keys.filter(o::has).forEach { out.put(it, o.get(it)) } }
}
