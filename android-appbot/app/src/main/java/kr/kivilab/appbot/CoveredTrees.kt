package kr.kivilab.appbot

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

/** The phone side of [CoveredTreeStore]. Cleared when the accessibility service or the MCP server stops, and while locked. */
internal object CoveredTrees {
    val store = CoveredTreeStore { SystemClock.elapsedRealtime() }

    /** A locked phone shows no app, so nothing kept from before the lock is answered after it. */
    private fun locked(ctx: Context): Boolean {
        val locked = ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        if (locked) store.clear()
        return locked
    }

    private fun onScreen(svc: AppBotA11yService): Set<String> =
        svc.allWindows().mapNotNullTo(HashSet()) { it.root?.packageName?.toString() }

    /** The stale answer for a package that has no window now, or null when nothing is kept (or it is on screen). */
    fun answer(svc: AppBotA11yService, packageName: String): JSONObject? {
        if (locked(svc) || packageName in onScreen(svc)) return null
        val e = store.get(packageName) ?: return null
        return JSONObject().put("ok", true).put("obtained", "cached").put("live", false).put("ageMs", e.ageMs)
            .put("package", e.packageName).put("lastDisplayId", e.displayId)
            .put("message", "Not on screen now. This is the tree read ${e.ageMs} ms ago; the app may have changed. " +
                "Lines carry no refs: nothing here can be clicked or typed into.")
            .put("nodes", e.lines.size).put("truncated", e.truncated).put("lines", JSONArray(e.lines))
    }

    /** Covered apps with a kept tree, for a11y_windows: names and ages only, never listed among the live windows. */
    fun covered(svc: AppBotA11yService): JSONArray {
        val out = JSONArray()
        if (locked(svc)) return out
        val visible = onScreen(svc)
        for (e in store.entries()) if (e.packageName !in visible) {
            out.put(JSONObject().put("packageName", e.packageName).put("obtained", "cached").put("live", false)
                .put("ageMs", e.ageMs).put("lastDisplayId", e.displayId))
        }
        return out
    }

    fun obtained(svc: AppBotA11yService, windowId: Int): String? {
        val window = svc.allWindows().firstOrNull { it.id == windowId } ?: return null
        val display = svc.displayOf(window)
        fun box(w: AccessibilityWindowInfo) = Rect().also { w.getBoundsInScreen(it) }
            .let { Obtained.Box(it.left, it.top, it.right, it.bottom) }
        return Obtained.live(display, box(window), svc.windowsOfDisplay(display)
            .filter { it.id != windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.map(::box))
    }
}
