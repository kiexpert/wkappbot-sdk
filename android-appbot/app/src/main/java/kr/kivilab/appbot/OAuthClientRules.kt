package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Which AI apps may register, the name each one is shown under, and the ones that were turned away. */
object OAuthClientRules {
    private const val KEPT = 5
    private val refused = ArrayDeque<JSONObject>()

    // RFC 8252 section 7.3: a native program on this device may receive the sign-in answer on the loopback interface
    // (for example the Codex CLI: http://127.0.0.1:<port>/callback/<id>). One exact shape only: plain http, the host
    // 127.0.0.1 or localhost, an explicit unprivileged port, and the path /callback or /callback/<id>, with nothing
    // else. https, any other host or address form (0.0.0.0, 127.0.0.2, 127.1, [::1], a decimal IP), a missing, zero,
    // zero-padded, privileged or out-of-range port, userinfo, a query, a fragment, and any path trick are refused.
    private val LOOPBACK = Regex("^http://(127[.]0[.]0[.]1|localhost):([1-9][0-9]{3,4})(/callback(?:/[A-Za-z0-9_-]{8,64})?)$")

    private fun loopback(uri: String): Boolean {
        val m = LOOPBACK.matchEntire(uri) ?: return false
        val port = m.groupValues[2].toIntOrNull() ?: return false
        return port in 1024..65535
    }

    fun redirectAllowed(uri: String) =
        uri == "https://claude.ai/api/mcp/auth_callback" ||
        uri == "https://claude.com/api/mcp/auth_callback" ||
        uri == "https://chatgpt.com/connector_platform_oauth_redirect" ||
        Regex("^https://chatgpt[.]com/connector/oauth/[A-Za-z0-9_-]{8,160}$").matches(uri) ||
        loopback(uri)

    /**
     * The name follows the address the sign-in returns to, which was checked; the claimed name is used for no known service.
     * A loopback return address is a program on this device, not the cloud service whose name it might claim: it keeps a
     * "(local)" mark and never takes the bare Claude or ChatGPT name.
     */
    fun label(redirect: String, clientName: String): String {
        val h = host(redirect)
        return when {
            h == "claude.ai" || h == "claude.com" -> "Claude"
            h == "chatgpt.com" -> "ChatGPT"
            loopback(redirect) -> clean(clientName).let { if (it.isEmpty()) "Local CLI" else "$it (local)" }
            else -> clean(clientName).ifEmpty { h }.ifEmpty { "AI" }
        }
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
