package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Screen reading on the explicit session continuation reaches AppBot's OWN window and nothing else. The phone decides
 * this from the windows it sees itself; nothing the gateway or the caller says about a window is believed.
 * Pure Kotlin (no Android types) so it is unit-tested on the JVM.
 */
internal object OwnWindowPolicy {
    const val PACKAGE = "kr.kivilab.appbot"

    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val empty: Boolean get() = left >= right || top >= bottom
        fun intersects(o: Box) = left < o.right && o.left < right && top < o.bottom && o.top < bottom
    }

    /** One window of one display; [packageName] is null when the window has no readable root of its own. */
    data class Win(val id: Int, val packageName: String?, val application: Boolean, val layer: Int, val box: Box)

    /**
     * The part of the display that may be captured for [windowId], or null to refuse. [windows] is every window of the
     * target's display. The target must be an application window of [PACKAGE]. A window of anything else that is at or
     * above it and overlaps it either covers a whole edge (status bar, navigation bar, taskbar), which is cut off the
     * crop, or the capture is refused.
     */
    fun crop(windows: List<Win>, windowId: Int): Box? {
        val target = windows.singleOrNull { it.id == windowId } ?: return null
        if (!target.application || target.packageName != PACKAGE) return null
        var box = target.box
        val others = windows.filter { it.id != target.id && it.packageName != PACKAGE && it.layer >= target.layer && !it.box.empty }
        while (!box.empty) {
            val over = others.firstOrNull { it.box.intersects(box) } ?: return box
            val o = over.box
            val wide = o.left <= box.left && o.right >= box.right
            val tall = o.top <= box.top && o.bottom >= box.bottom
            box = when {
                wide && o.top <= box.top -> box.copy(top = o.bottom)
                wide && o.bottom >= box.bottom -> box.copy(bottom = o.top)
                tall && o.left <= box.left -> box.copy(left = o.right)
                tall && o.right >= box.right -> box.copy(right = o.left)
                else -> return null
            }
        }
        return null
    }

    /**
     * True when [all] (every window of every display) holds exactly one AppBot application window. With a dialog or a
     * second AppBot screen open, the reported page may not be the captured window's, so the capture is refused.
     */
    fun onlyOwnScreen(all: List<Win>): Boolean = all.count { it.application && it.packageName == PACKAGE } == 1

    /** An a11y_windows answer reduced to [PACKAGE]'s windows: no other package, and no per-display counts of other apps. */
    fun ownWindows(inventory: JSONObject): JSONObject {
        inventory.optString("error").takeIf { it.isNotEmpty() }?.let { return JSONObject().put("error", it) }
        val own = JSONArray()
        val all = inventory.optJSONArray("windows") ?: JSONArray()
        for (i in 0 until all.length()) all.optJSONObject(i)?.takeIf { it.opt("packageName") == PACKAGE }?.let { own.put(it) }
        return JSONObject().put("windows", own).put("onlyPackage", PACKAGE).put("truncated", inventory.optBoolean("truncated"))
    }
}

/**
 * What AppBot's own screens say they are showing. Only the bare Guide page is captured: it shows no access token, pairing
 * code, sign-in code or web page, and no free text that could carry one. Everything else, and anything unreported, refuses.
 *
 * Screens that can show a secret or free text: Settings under the Guide page's advanced section (pairing code, new token),
 * the SDK and web tabs, BrowserActivity, OAuthConsentActivity, OwnerGitEnrollmentActivity (sign-in code), OwnerSignInPageActivity, the chat lines
 * and chat input, and dictation transcripts.
 */
internal class OwnPage(private val clock: () -> Long) {
    private val values = HashMap<String, Any>()
    private var generation = 0L
    private var changedAt = 0L

    /** Whether MainActivity's window has FLAG_SECURE; null (unknown) until it reports. */
    @Volatile var secure: () -> Boolean? = { null }

    @Synchronized
    fun report(key: String, value: Any) {
        if (values[key] == value) return
        values[key] = value
        generation++
        changedAt = clock()
    }

    /**
     * The page's generation when it may be captured, else null. The page must have been unchanged for [QUIET_MS], so
     * pixels of the page before it are gone; the caller compares the generation again after the capture.
     */
    @Synchronized
    fun capturable(): Long? {
        val guide = values[RESUMED] == true && values[SCREEN] == "HOME" && values[GUIDE_TAB] == true &&
            values[ADVANCED] == false && values[CHAT_LINES] == 0 && values[CHAT_DRAFT] == false &&
            (values[TRANSCRIPT_ROWS] ?: 0) == 0 && secure() == false
        return if (guide && clock() - changedAt >= QUIET_MS) generation else null
    }

    companion object {
        const val QUIET_MS = 1_000L
        const val RESUMED = "resumed"
        const val SCREEN = "screen"
        const val GUIDE_TAB = "guideTab"
        const val ADVANCED = "advancedOpen"
        const val CHAT_LINES = "chatLines"
        const val CHAT_DRAFT = "chatDraft"
        const val TRANSCRIPT_ROWS = "transcriptRows"

        /** The running app's page. */
        val current = OwnPage { System.nanoTime() / 1_000_000 }
    }
}
