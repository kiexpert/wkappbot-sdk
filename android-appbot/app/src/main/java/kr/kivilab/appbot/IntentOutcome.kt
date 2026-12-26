package kr.kivilab.appbot

import org.json.JSONObject

/**
 * One look at the screen. [windows] are the application windows ("id:package:title"), [front] is the window in the
 * foreground (same shape), [target] is set only when a package the intent resolves to is verified to be that foreground.
 */
internal data class IntentScreen(val windows: Set<String>, val front: String?, val target: ForegroundWindow? = null)

/** The answer for a started intent: verified only when the resolved target itself came to the front. */
internal object IntentOutcome {
    private const val LOOKS = 30
    private const val SYSTEM = "android"

    /** A chooser or resolver belongs to the framework, which newer Android forwards to its own resolver package. */
    fun expectedPackages(resolved: String?): Set<String> = when {
        resolved.isNullOrEmpty() -> emptySet()
        resolved == SYSTEM -> setOf(SYSTEM, "com.android.intentresolver")
        else -> setOf(resolved)
    }

    /**
     * startActivity returns quietly when Android drops the start, so something new must be seen. [before] is read before
     * the start, [look] reads the screen fresh after it; both are null when the screen cannot be read.
     */
    fun of(action: String, expected: Set<String>, before: IntentScreen?, look: () -> IntentScreen?, pause: () -> Unit): JSONObject {
        val reply = JSONObject().put("ok", true).put("action", action)
        if (before == null) return reply.put("verified", false)
        var changed = false
        var seen: String? = null
        val arrived = awaitVerifiedForeground(poll = {
            val now = look()
            val fresh = now?.windows?.filter { it !in before.windows }.orEmpty()
            val moved = now?.front != null && now.front != before.front
            if (fresh.isNotEmpty() || moved) changed = true
            seen = now?.front ?: fresh.firstOrNull() ?: seen
            now?.target?.takeIf { moved || fresh.any { packageOf(it) in expected } }
        }, pause = pause, attempts = LOOKS)
        val window = seen
        if (arrived != null && window != null) {
            return reply.put("verified", true).put("window", window).put("package", packageOf(window))
        }
        if (!changed) {
            return reply.put("ok", false).put("error", "activity_not_observed").put("launchRequested", true)
                .put("detail", "The intent was sent but no new window appeared: Android may have dropped the start, " +
                    "or that screen was already in front. Read a11y_windows before retrying.")
        }
        return reply.put("verified", false).put("window", window ?: "").put("package", window?.let(::packageOf) ?: "")
            .put("expectedPackages", expected.joinToString(","))
            .put("detail", if (expected.isEmpty())
                "The intent was sent and the screen changed, but Android did not say which app handles it. Read a11y_windows."
            else "The intent was sent, but the app that handles it was not seen in front; window names what was. Read a11y_windows.")
    }

    private fun packageOf(name: String): String = name.substringAfter(':').substringBefore(':')
}
