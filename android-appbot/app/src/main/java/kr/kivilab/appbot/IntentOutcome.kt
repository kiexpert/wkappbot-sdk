package kr.kivilab.appbot

import org.json.JSONObject

/** The answer for a started intent. [windows] names what is on screen ("id:package:title"), null when it cannot be read. */
internal object IntentOutcome {
    fun of(action: String, before: Set<String>?, windows: () -> Set<String>?, pause: () -> Unit): JSONObject =
        judge(action, before, windows, pause)

    private const val LOOKS = 12

    /** startActivity returns quietly when Android drops the start, so only a new or renamed window counts. */
    private fun judge(action: String, before: Set<String>?, windows: () -> Set<String>?, pause: () -> Unit): JSONObject {
        val reply = JSONObject().put("ok", true).put("action", action)
        if (before == null) return reply.put("verified", false)
        repeat(LOOKS) {
            val fresh = windows()?.firstOrNull { it !in before }
            if (fresh != null) return reply.put("verified", true).put("window", fresh)
            pause()
        }
        return reply.put("ok", false).put("error", "activity_not_observed").put("launchRequested", true)
            .put("detail", "The intent was sent but no new window appeared: Android may have dropped the start, " +
                "or that screen was already in front. Read a11y_windows before retrying.")
    }
}
