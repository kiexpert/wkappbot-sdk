package kr.kivilab.appbot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * `skill search|read|list` and `reflex <words>` for a session that lives inside the phone (a local ChatGPT-plan sector, a loopback client).
 *
 * A remote session meets the gateway first, and the gateway answers these verbs itself from this repository's public skills. A session
 * inside the phone never meets the gateway, so the phone asks the same public catalogue (/skills/mcp) here and returns that text to the
 * caller. The phone's own gate (McpActionGate, through McpDispatcher) records the read or search for the verified session that got the
 * answer, exactly as it does for any phone-served skill command. Nothing else is answered here and nothing is cached or granted.
 */
internal object SkillCatalogue {
    const val URL = "https://wkappbot-mcp.kiexpert.workers.dev/skills/mcp"
    /**
     * The notice the anonymous catalogue puts in front of a required-skill read: a remote caller of that public endpoint has no phone
     * session receipt. Here the phone serves the read to its own verified session and its own gate records it, so the notice is not
     * true for this caller and is removed; the skill body itself is returned unchanged.
     */
    const val PUBLIC_NOTICE = "[on-load read not confirmed] Public catalogue only; no authenticated phone session receipt. Use the authenticated /mcp session.\n\n"
    private const val MAX_BODY = 1_000_000
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    }

    /** The catalogue's verbs, the same split as isGatewayVerb in cloudflare-gateway/src/skills.js: `skill ...` and `reflex ...`. */
    fun owns(argv: List<String>): Boolean = McpActionGate.gatewayVerb(argv)

    private fun httpPost(body: String): Pair<Int, String> =
        client.newCall(Request.Builder().url(URL).header("Accept", "application/json")
            .post(body.toRequestBody(JSON)).build()).execute().use { r -> r.code to (r.body?.string().orEmpty()) }

    /**
     * The answer text and isError for one skill command, or null when [argv] is not a catalogue verb. No budget is asked for: the
     * dispatcher's own output stage bounds the answer, and a read cut there is not counted as read. An unreachable or malformed
     * catalogue answer is an error, never a grant.
     */
    fun answer(argv: List<String>, send: (String) -> Pair<Int, String> = { httpPost(it) }): Pair<String, Boolean>? {
        if (!owns(argv)) return null
        val msg = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
            .put("params", JSONObject().put("name", "wkappbot_cli")
                .put("arguments", JSONObject().put("args", JSONArray(argv))))
        val (status, body) = try {
            send(msg.toString())
        } catch (e: Exception) {
            return "skill catalogue unreachable: ${e.javaClass.simpleName}" to true
        }
        if (status != 200) return "skill catalogue HTTP $status" to true
        if (body.length > MAX_BODY) return "skill catalogue answer too large" to true
        val result = runCatching { JSONObject(body).optJSONObject("result") }.getOrNull()
            ?: return "skill catalogue gave no answer" to true
        val content = result.optJSONArray("content")?.optJSONObject(0)
        var text = content?.optString("text").orEmpty()
        if (content?.optString("type") != "text" || text.isBlank()) return "skill catalogue gave no answer" to true
        if (text.startsWith(PUBLIC_NOTICE)) text = text.removePrefix(PUBLIC_NOTICE)
        return text to result.optBoolean("isError", false)
    }
}
