package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Which AI apps may register, the name each one is shown under, and the ones that were turned away. */
object OAuthClientRules {
    private const val KEPT = 5
    private val refused = ArrayDeque<JSONObject>()

    fun redirectAllowed(uri: String) =
        uri == "https://claude.ai/api/mcp/auth_callback" ||
        uri == "https://claude.com/api/mcp/auth_callback" ||
        uri == "https://chatgpt.com/connector_platform_oauth_redirect" ||
        Regex("^https://chatgpt[.]com/connector/oauth/[A-Za-z0-9_-]{8,160}$").matches(uri)

    /** The name follows the address the sign-in returns to, which was checked; the claimed name is used for no known service. */
    fun label(redirect: String, clientName: String): String = when (host(redirect)) {
        "claude.ai", "claude.com" -> "Claude"
        "chatgpt.com" -> "ChatGPT"
        else -> clean(clientName).ifEmpty { host(redirect) }.ifEmpty { "AI" }
    }

    /**
     * Anyone who knows the public address can try to register, so a refusal raises no notification: the last few are kept in memory
     * for the owner's own status call. Only the host is kept, never the path or the query, which may carry a secret.
     */
    @Synchronized fun noteRefused(uris: JSONArray, clientName: String, now: Long) {
        val hosts = (0 until minOf(uris.length(), 4)).map { host(uris.optString(it)) }.filter { it.isNotEmpty() }.distinct()
        val name = clean(clientName)
        refused.removeAll { it.optString("name") == name && it.optJSONArray("hosts").toString() == JSONArray(hosts).toString() }
        refused.addLast(JSONObject().put("name", name).put("hosts", JSONArray(hosts)).put("at", now))
        while (refused.size > KEPT) refused.removeFirst()
    }

    @Synchronized fun refusedReport(): JSONArray = JSONArray().also { out -> refused.forEach { out.put(JSONObject(it.toString())) } }

    @Synchronized internal fun clearForTest() = refused.clear()

    private fun clean(v: String) = v.filter { it.isLetterOrDigit() || it in " ._-()" }.trim().take(40)

    private fun host(uri: String): String {
        val h = runCatching { URI(uri).host }.getOrNull().orEmpty().lowercase()
        return if (h.length <= 100 && Regex("^[a-z0-9.-]+$").matches(h)) h else ""
    }
}
