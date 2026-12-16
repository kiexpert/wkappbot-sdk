package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI

/** Public, read-only catalog commands executed inside the authenticated phone's normal call/reply journal. */
internal object PublicSkillRelay {
    private const val ENDPOINT = "https://wkappbot-mcp.kiexpert.workers.dev/skills/mcp"
    private const val ID = "public-catalog"
    private const val MAX_REPLY = 512 * 1024

    private fun failure(message: String) = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
        .put("isError", true)

    fun call(argv: List<String>, request: (String) -> String = ::fetch): JSONObject? {
        val verb = argv.firstOrNull()?.lowercase()
        val sub = argv.getOrNull(1)?.lowercase()
        if (verb != "skill" && verb != "reflex") return null
        if (verb == "skill" && sub !in setOf("search", "find", "read", "show", "list", "ls")) {
            // The public transport is not a write backend. In particular, do not send skill edits
            // or their values to this endpoint as a substitute for an existing owned writer.
            return failure("Public catalog supports skill search, read, list, and reflex; skill edits need an owned writer.")
        }
        return runCatching {
            val payload = JSONObject().put("jsonrpc", "2.0").put("id", ID).put("method", "tools/call")
                .put("params", JSONObject().put("name", "wkappbot_cli")
                    .put("arguments", JSONObject().put("args", JSONArray(argv))))
            val raw = request(payload.toString())
            require(raw.length <= MAX_REPLY)
            val response = JSONObject(raw)
            require(response.optString("id") == ID && response.optString("jsonrpc") == "2.0" && !response.has("error"))
            val result = response.getJSONObject("result")
            require(result.opt("isError") is Boolean)
            val content = result.getJSONArray("content")
            require(content.length() > 0)
            for (i in 0 until content.length()) {
                val block = content.getJSONObject(i)
                require(block.optString("type") == "text" && block.opt("text") is String)
            }
            // Only accept the tool result fields the app can journal, not remote extensions.
            JSONObject().put("content", content).put("isError", result.getBoolean("isError"))
        }.getOrElse { failure("The public skill catalog did not return a valid response.") }
    }

    private fun fetch(body: String): String {
        // Fixed endpoint, no forwarded OAuth/session headers, no redirects.
        val c = URI.create(ENDPOINT).toURL().openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.requestMethod = "POST"
            c.connectTimeout = 2500
            c.readTimeout = 8000
            c.setRequestProperty("Content-Type", "application/json")
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            require(c.responseCode == 200)
            return c.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val out = StringBuilder()
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    require(out.length + n <= MAX_REPLY)
                    out.append(buf, 0, n)
                }
                out.toString()
            }
        } finally {
            c.disconnect()
        }
    }
}
