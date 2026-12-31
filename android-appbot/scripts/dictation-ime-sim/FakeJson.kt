package org.json

/** Minimal stand-in for Android's org.json.JSONObject, enough for the IME tool result strings. */
class JSONObject {
    private val fields = LinkedHashMap<String, Any?>()
    fun put(key: String, value: Any?): JSONObject {
        fields[key] = value
        return this
    }
    override fun toString(): String = fields.entries.joinToString(",", "{", "}") { (key, value) ->
        val rendered = if (value is String) {
            "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        } else {
            value.toString()
        }
        "\"$key\":$rendered"
    }
}
