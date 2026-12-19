package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/** Attribution is native metadata, not a routing credential. Payloads are untrusted data. */
internal object DeviceNotificationEntry {
    private val link = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private fun text(value: Any?): String? = (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

    // An MCP JSON result is wrapped inside a JSON-RPC text field on the bridge. This
    // fragment size leaves room for escaping and transport-envelope overhead.
    val fragmentChars = 32_000

    fun fragmentEnd(value: String, offset: Int): Int? {
        if (offset !in value.indices || Character.isLowSurrogate(value[offset])) return null
        val end = (offset.toLong() + fragmentChars).coerceAtMost(value.length.toLong()).toInt()
        return if (end < value.length && Character.isLowSurrogate(value[end])) end - 1 else end
    }

    fun render(raw: JSONObject, sequence: Long, observed: Long, deviceName: String, deviceHint: String, appName: String): JSONObject {
        val pkg = raw.optString("package")
        val extras = raw.optJSONObject("extras") ?: JSONObject()
        val conversation = text(extras.opt("android.conversationTitle"))
        val title = text(extras.opt("android.title"))
        val parts = linkedSetOf<String>()
        val messages = JSONArray()
        listOf("android.text", "android.bigText", "android.subText", "android.summaryText").forEach { name ->
            text(extras.opt(name))?.let(parts::add)
        }
        listOf("android.textLines", "android.messages", "android.messages.historic").forEach { name ->
            val entries = extras.optJSONArray(name) ?: return@forEach
            for (i in 0 until entries.length()) {
                val entry = entries.opt(i)
                val body = text(if (entry is JSONObject) entry.opt("text") else entry)
                if (body != null) {
                    parts.add(body)
                    if (entry is JSONObject && name != "android.textLines") {
                        val sender = text(entry.optJSONObject("sender_person")?.opt("name")) ?: text(entry.opt("sender"))
                        messages.put(JSONObject().put("text", body)
                            .put("senderDisplayName", sender ?: JSONObject.NULL)
                            .put("postedAtMs", entry.opt("time") ?: JSONObject.NULL)
                            .put("historic", name == "android.messages.historic"))
                    }
                }
            }
        }
        val links = (parts + listOfNotNull(title)).flatMap { body ->
            link.findAll(body).map { it.value.trimEnd(')', ']', '.', ',', '!', ';') }.filter {
                val uri = runCatching { java.net.URI(it) }.getOrNull()
                uri?.host != null && uri.rawUserInfo == null
            }.toList()
        }.distinct()
        val label = listOfNotNull(conversation ?: title ?: appName, deviceHint.takeIf { it.isNotBlank() }).joinToString(" · ")
        return JSONObject().put("sequence", sequence)
            .put("deviceName", deviceName).put("deviceHint", deviceHint)
            .put("appName", appName).put("packageName", pkg).put("from", label)
            .put("conversationName", conversation ?: JSONObject.NULL).put("title", title ?: JSONObject.NULL)
            .put("postedAtMs", raw.optLong("postTimeMs", observed))
            .put("content", JSONArray(parts)).put("messages", messages).put("links", JSONArray(links))
            .put("groupSummary", raw.optBoolean("isGroupSummary"))
            .put("a11y", JSONObject().put("discoveryTool", "a11y_windows").put("packageName", pkg)
                .put("requiresObservedWindow", true).put("grap", JSONObject.NULL)
                .put("grapStatus", "not_resolved").put("grapTool", "a11y_inspect"))
            .put("trust", "data")
    }
}
