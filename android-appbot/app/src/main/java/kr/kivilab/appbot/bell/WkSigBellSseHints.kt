package kr.kivilab.appbot.bell

import java.io.IOException
import java.io.Reader
import org.json.JSONException
import org.json.JSONObject

/** WkSig v1 inbox signal only. It is never a message, cursor, permission, or receipt. */
internal class WkSigBellSseHints(private val source: Reader) {
    class Hint(val eventId: String)

    /** Consume one valid signal, ignoring comments and unsupported event types. */
    fun next(active: () -> Boolean = { true }, onKeepalive: () -> Unit = {}): Hint? {
        var type: String? = null
        val data = StringBuilder()
        while (true) {
            if (!active()) return null
            val line = readBoundedLine() ?: return null // Do not dispatch an incomplete frame at EOF.
            if (line.isEmpty()) {
                val hint = if (type == "bell") parse(data.toString()) else null
                if (hint != null) return hint
                type = null
                data.setLength(0)
                continue
            }
            if (line.startsWith(":")) {
                if (line == ": keepalive") onKeepalive()
                continue
            }
            val end = line.indexOf(':')
            val field = if (end < 0) line else line.substring(0, end)
            val value = if (end < 0) "" else line.substring(end + 1).removePrefix(" ")
            when (field) {
                "event" -> type = value
                "data" -> {
                    if (data.length + value.length + 1 > 512) throw IOException("bell_hint_too_large")
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(value)
                }
                // SSE id is intentionally ignored; inbox owns the actual pagination cursor.
            }
        }
    }

    private fun parse(data: String): Hint? = try {
        val json = JSONObject(data)
        val id = json.opt("eventId") as? String
        if (json.length() == 3 && json.opt("v") == 1 && json.opt("type") == "inbox_hint" &&
            id != null && id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) Hint(id) else null
    } catch (_: JSONException) {
        null
    }

    private fun readBoundedLine(): String? {
        val line = StringBuilder()
        while (true) {
            val next = source.read()
            if (next < 0) return null
            if (next == '\n'.code) return line.toString().removeSuffix("\r")
            if (line.length >= 1024) throw IOException("bell_sse_line_too_large")
            line.append(next.toChar())
        }
    }
}
