package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal data class ChatGptToolCall(
    val callId: String,
    val name: String,
    val arguments: String
)

internal data class ChatGptStreamResult(
    val text: String,
    val calls: List<ChatGptToolCall>,
    val completed: Boolean,
    val outputItems: List<JSONObject> = emptyList()
)

internal object ChatGptResponses {
    const val ENDPOINT = "https://api.openai.com/v1/responses"
    const val MODELS_ENDPOINT = "https://api.openai.com/v1/models"
    const val NAMESPACE = "wkappbot"
    const val TOOL_NAME = "run_command"

    fun body(history: List<JSONObject>, model: String): String {
        val parameters = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("argv", JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))))
            .put("required", JSONArray().put("argv"))
            .put("additionalProperties", false)
        val function = JSONObject()
            .put("type", "function")
            .put("name", TOOL_NAME)
            .put("description", "Run one wkappbot command line after the app command road checks it.")
            .put("parameters", parameters)
        val tool = JSONObject()
            .put("type", "namespace")
            .put("name", NAMESPACE)
            .put("description", "wkappbot command tools")
            .put("tools", JSONArray().put(function))
        return JSONObject()
            .put("model", model)
            .put("store", false)
            .put("stream", true)
            .put("input", JSONArray().apply { history.forEach { put(it) } })
            .put("tools", JSONArray().put(tool))
            .toString()
    }

    /** The first model the signed-in account may show, in the server's order. */
    fun firstListedModel(network: ChatGptNetwork, accessToken: String): String {
        val response = network.request(
            ChatGptHttpRequest("GET", MODELS_ENDPOINT, mapOf("Authorization" to "Bearer $accessToken"), "")
        )
        if (response.status != 200) {
            throw IllegalStateException("model list failed with status ${response.status}")
        }
        val data = JSONObject(response.body).optJSONArray("models")
            ?: throw IllegalStateException("model list had no models")
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            if (item.optString("visibility") == "list") {
                val slug = item.optString("slug").takeIf { it.isNotBlank() }
                if (slug != null) {
                    return slug
                }
            }
        }
        throw IllegalStateException("model list had no visible model")
    }

    fun read(reader: ChatGptLineReader, cancelled: () -> Boolean = { false }): ChatGptStreamResult {
        val text = StringBuilder()
        val calls = ArrayList<ChatGptToolCall>()
        val outputItems = ArrayList<JSONObject>()
        var completed = false
        val closer = Thread {
            while (!cancelled()) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            reader.close()
        }
        closer.isDaemon = true
        closer.start()
        try {
            while (!cancelled() && !completed) {
                val line = try {
                    reader.readLine()
                } catch (error: IOException) {
                    if (cancelled()) break // the closer above cut the connection
                    throw error
                } ?: break
                if (!line.startsWith("data:")) {
                    continue
                }
                val raw = line.removePrefix("data:").trim()
                if (raw == "[DONE]") {
                    break
                }
                val event = JSONObject(raw)
                when (event.optString("type")) {
                    "response.output_text.delta" -> text.append(event.optString("delta"))
                    "response.output_item.done" -> {
                        val item = event.optJSONObject("item") ?: continue
                        val call = item.optString("type") == "function_call"
                        val callId = item.optString("call_id", item.optString("id"))
                        if (call && calls.any { it.callId == callId }) {
                            continue // the same call sent twice runs once
                        }
                        outputItems += item
                        if (call) {
                            calls += ChatGptToolCall(
                                callId,
                                item.optString("name"),
                                item.optString("arguments")
                            )
                        }
                    }
                    "response.completed" -> completed = true
                    "response.failed" -> failEvent(event, "response.failed")
                    "response.incomplete" -> failEvent(event, "response.incomplete")
                    "error" -> failEvent(event, "error")
                }
            }
        } finally {
            closer.interrupt()
            reader.close()
        }
        if (cancelled()) {
            return ChatGptStreamResult(text.toString(), calls, false, outputItems)
        }
        if (!completed) {
            throw IllegalStateException("Responses stream ended without response.completed")
        }
        return ChatGptStreamResult(text.toString(), calls, true, outputItems)
    }

    private fun failEvent(event: JSONObject, kind: String): Nothing {
        val code = event.optString("code")
            .ifBlank { event.optJSONObject("error")?.optString("code").orEmpty() }
            .ifBlank { event.optJSONObject("response")?.optJSONObject("error")?.optString("code").orEmpty() }
            .ifBlank { event.optJSONObject("response")?.optJSONObject("incomplete_details")?.optString("reason").orEmpty() }
            .ifBlank { "unknown" }
        throw IllegalStateException("$kind: $code")
    }
}
