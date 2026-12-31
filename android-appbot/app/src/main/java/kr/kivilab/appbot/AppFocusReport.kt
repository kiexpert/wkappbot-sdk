package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * The answer `app_focus` gives about which display AppBot really came to the front on. Pure rules
 * (no Android types) so JVM unit tests cover them: a phone can have several displays (the phone
 * screen is 0, a DeX monitor has another id), and "top resumed" alone does not say which one.
 */
internal object AppFocusReport {
    const val ERROR_UNVERIFIED = "foreground_unconfirmed"
    const val ERROR_DISPLAY_MISMATCH = "display_mismatch"
    const val ERROR_UNKNOWN_DISPLAY = "unknown_display"

    /** The optional `displayId` argument, or null when the caller did not ask for a display or gave a bad one. */
    fun requestedDisplay(args: JSONObject): Int? {
        if (!args.has("displayId") || args.isNull("displayId")) return null
        return when (val v = args.opt("displayId")) {
            is Int -> v.takeIf { it >= 0 }
            is Long -> if (v in 0..Int.MAX_VALUE.toLong()) v.toInt() else null
            is Double -> if (v.isFinite() && v % 1.0 == 0.0 && v >= 0.0 && v <= Int.MAX_VALUE.toDouble()) v.toInt() else null
            else -> null
        }
    }

    /** True when the argument list names a display but not as a whole non-negative integer id (1.5, -1, "0", true). */
    fun badDisplayArgument(args: JSONObject): Boolean =
        args.has("displayId") && !args.isNull("displayId") && requestedDisplay(args) == null

    /** Active display ids plus the one AppBot landed on, sorted: the hint a caller needs to ask for a display. */
    fun displays(active: List<Int>, actual: Int?): List<Int> =
        (active + listOfNotNull(actual)).filter { it >= 0 }.distinct().sorted()

    /** A requested display must be one Android reports; an empty list (cannot tell) lets the launch be tried. */
    fun displayKnown(requested: Int, active: List<Int>): Boolean = active.isEmpty() || requested in active

    /**
     * The display that settles the poll, or null while it is not settled yet: two equal observations in
     * a row, and that display must be [requested] when one was asked for. Waiting for the asked display
     * (instead of stopping at the first display seen) lets Android move an existing task there first.
     */
    fun confirmed(requested: Int?, observed: List<Int?>): Int? {
        for (i in 1 until observed.size) {
            val a = observed[i - 1]
            val b = observed[i]
            if (a != null && a == b && (requested == null || a == requested)) return a
        }
        return null
    }

    /** The display to report after polling: the confirmed one; with a requested display, else the last one seen. */
    fun finalDisplay(requested: Int?, observed: List<Int?>): Int? =
        confirmed(requested, observed) ?: if (requested == null) null else observed.lastOrNull { it != null }

    /**
     * Builds the answer. [actual] is the display of AppBot's top resumed window, or null when AppBot
     * did not become the top resumed activity. Without a requested display the call keeps its old
     * meaning (any display is fine) and now names the display it landed on; with one, only that
     * display counts, so a task left on a DeX monitor no longer reads as "brought to the phone".
     */
    fun report(packageName: String, requested: Int?, actual: Int?, active: List<Int>): JSONObject {
        val out = JSONObject().put("package", packageName)
            .put("requestedDisplayId", requested ?: JSONObject.NULL)
            .put("displays", JSONArray(displays(active, actual)))
        if (actual == null) {
            return out.put("ok", false).put("foregroundVerified", false).put("actualDisplayId", JSONObject.NULL)
                .put("displayMatches", false).put("error", ERROR_UNVERIFIED)
                .put("detail", "AppBot was asked to come forward; it is not the top resumed activity")
        }
        out.put("foregroundVerified", true).put("actualDisplayId", actual)
        val matches = requested == null || requested == actual
        out.put("displayMatches", matches)
        if (matches) return out.put("ok", true)
        return out.put("ok", false).put("error", ERROR_DISPLAY_MISMATCH)
            .put("detail", "AppBot came to the front on display $actual, not on the requested display $requested")
    }

    /** The requested display is not attached: nothing was launched. */
    fun unknownDisplay(requested: Int, active: List<Int>): JSONObject =
        rejected(ERROR_UNKNOWN_DISPLAY, "display $requested is not attached; active displays are ${displays(active, null)}",
            requested, active)

    /** Nothing was launched (Android rejected the start, no accessibility service): same fields as a finished call. */
    fun rejected(code: String, detail: String, requested: Int?, active: List<Int>): JSONObject = JSONObject()
        .put("ok", false).put("error", code).put("detail", detail).put("foregroundVerified", false)
        .put("requestedDisplayId", requested ?: JSONObject.NULL).put("actualDisplayId", JSONObject.NULL)
        .put("displayMatches", false).put("displays", JSONArray(displays(active, null)))
}
