package kr.kivilab.appbot

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Screen metadata for the precheck block: the focused window (package, window id, display id) and the input-method
 * (keyboard) window when it is up (visible, package, bounds).
 *
 * Metadata only. The Android reader touches window id, display id, type, focused/active flags, bounds and the window
 * root's packageName. It never reads node text, content descriptions, hints, editable contents, keyboard suggestions
 * or password fields: input content is 0 bytes here by construction.
 */
internal data class ScreenMeta(
    val focusedPackage: String?,
    val focusedWindowId: Int?,
    val displayId: Int?,
    val imeVisible: Boolean,
    val imePackage: String?,
    val imeBounds: List<Int>?,
)

/** The placeholder when no accessibility service is bound: nothing focused, no keyboard seen. */
internal val NO_SCREEN_META = ScreenMeta(null, null, null, false, null, null)

internal object ScreenMetaCore {
    private const val MAX_TEXT = 120

    /** One window as plain metadata; [bounds] is [left, top, right, bottom] on screen. */
    data class WindowMeta(
        val id: Int,
        val displayId: Int,
        val type: String, // "application", "ime" or "other"
        val focused: Boolean,
        val active: Boolean,
        val packageName: String?,
        val bounds: List<Int>,
    )

    /** True for an input-method (keyboard) window. Keys off the OS window type only, never off any text. */
    fun isIme(type: String): Boolean = type == "ime"

    /**
     * Picks the focused window (focused first, then active; an application window before any other) and the visible
     * input-method window. The keyboard is reported only when the system lists an input-method window right now.
     */
    fun pick(windows: List<WindowMeta>): ScreenMeta {
        val focused = windows.firstOrNull { it.type == "application" && it.focused }
            ?: windows.firstOrNull { it.type == "application" && it.active }
            ?: windows.firstOrNull { it.focused }
            ?: windows.firstOrNull { it.active }
        val ime = windows.firstOrNull { isIme(it.type) }
        return ScreenMeta(
            focusedPackage = focused?.packageName?.takeIf { it.isNotBlank() }?.take(MAX_TEXT),
            focusedWindowId = focused?.id,
            displayId = focused?.displayId,
            imeVisible = ime != null,
            imePackage = ime?.packageName?.takeIf { it.isNotBlank() }?.take(MAX_TEXT),
            imeBounds = ime?.bounds?.let { b -> if (b.size == 4) b.toList() else null },
        )
    }

    fun json(meta: ScreenMeta): JSONObject = JSONObject()
        .put("focusedPackage", meta.focusedPackage ?: JSONObject.NULL)
        .put("focusedWindowId", meta.focusedWindowId ?: JSONObject.NULL)
        .put("displayId", meta.displayId ?: JSONObject.NULL)
        .put("imeVisible", meta.imeVisible)
        .put("imePackage", meta.imePackage ?: JSONObject.NULL)
        .put("imeBounds", meta.imeBounds?.let { JSONArray(it) } ?: JSONObject.NULL)

    /**
     * What changed from [previous] to [next] between two snapshots (empty on the first snapshot and when unchanged):
     * `focus_changed`, `ime_visible`, `ime_hidden`, `ime_package_changed`, `ime_bounds_changed` (height, position or both).
     */
    fun changes(previous: ScreenMeta?, next: ScreenMeta): List<String> {
        if (previous == null) return emptyList()
        val out = ArrayList<String>()
        if (previous.focusedPackage != next.focusedPackage || previous.focusedWindowId != next.focusedWindowId ||
            previous.displayId != next.displayId) out.add("focus_changed")
        if (previous.imeVisible != next.imeVisible) out.add(if (next.imeVisible) "ime_visible" else "ime_hidden")
        if (previous.imeVisible && next.imeVisible) {
            if (previous.imePackage != next.imePackage) out.add("ime_package_changed")
            if (previous.imeBounds != next.imeBounds) out.add("ime_bounds_changed")
        }
        return out
    }
}

/**
 * Change detection over consecutive screen metadata snapshots (pure Kotlin, no Android types). Only window metadata
 * is ever compared or kept: focused package/window/display, keyboard visibility, keyboard package and bounds.
 */
internal class ScreenMetaHistory {
    private val lock = Any()
    private var last: ScreenMeta? = null
    private var lastKinds: List<String> = emptyList()
    private var lastAtMs: Long? = null
    private var count = 0

    /** Records [meta] as the newest snapshot; returns what changed against the previous snapshot. */
    fun record(meta: ScreenMeta, nowMs: Long): List<String> = synchronized(lock) {
        val kinds = ScreenMetaCore.changes(last, meta)
        last = meta
        if (kinds.isNotEmpty()) {
            lastKinds = kinds
            lastAtMs = nowMs
            count += 1
        }
        kinds
    }

    /** Records [meta] and returns the change summary for the precheck block. */
    fun describe(meta: ScreenMeta, nowMs: Long): JSONObject {
        record(meta, nowMs)
        return synchronized(lock) {
            JSONObject()
                .put("count", count)
                .put("lastKinds", JSONArray(lastKinds))
                .put("lastAtElapsedMs", lastAtMs ?: JSONObject.NULL)
        }
    }
}

/**
 * The process-wide snapshot watcher: the accessibility event stream refreshes metadata off the main thread when
 * window focus or the keyboard changes, and every precheck read records the live snapshot too. Debounced to one
 * snapshot per 200 ms so a burst of window events costs one read.
 */
internal object ScreenMetaWatch {
    private val history = ScreenMetaHistory()
    @Volatile private var lastEventAtMs = 0L
    private val pending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Called from the accessibility event stream on window/focus/IME changes. Never blocks the caller. */
    fun onWindowEvent(svc: AppBotA11yService) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastEventAtMs < 200) return
        lastEventAtMs = now
        if (!pending.compareAndSet(false, true)) return
        Thread({
            try {
                history.record(ScreenMetaReader.read(svc), android.os.SystemClock.elapsedRealtime())
            } catch (_: Exception) {
            } finally {
                pending.set(false)
            }
        }, "appbot-screen-meta").apply { isDaemon = true }.start()
    }

    /** The change summary for the precheck block after recording [meta] as the newest snapshot. */
    fun describe(meta: ScreenMeta, nowMs: Long): JSONObject = history.describe(meta, nowMs)
}

/** The Android side of [ScreenMetaCore]: maps the accessibility service's window list to plain metadata. */
internal object ScreenMetaReader {
    fun read(svc: AppBotA11yService): ScreenMeta {
        val metas = ArrayList<ScreenMetaCore.WindowMeta>()
        for ((displayId, windows) in WindowInventory.displays(svc)) {
            for (w in windows) {
                val type = when (w.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "ime"
                    else -> "other"
                }
                val bounds = Rect().also { w.getBoundsInScreen(it) }
                // Only a focused/active application or an IME window can be a candidate; read its root packageName
                // (metadata) and nothing else from the node.
                val candidate = type == "ime" || ((type == "application") && (w.isFocused || w.isActive))
                val pkg = if (candidate) w.root?.packageName?.toString()?.takeIf { it.isNotBlank() } else null
                metas.add(ScreenMetaCore.WindowMeta(w.id, displayId, type, w.isFocused, w.isActive, pkg,
                    listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            }
        }
        return ScreenMetaCore.pick(metas)
    }
}
