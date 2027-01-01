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
 * Coalesces window events into snapshot reads without dropping any change (pure Kotlin, no Android types).
 *
 * A burst is one leading read (the first event at least [windowMs] after the last read) plus one guaranteed
 * trailing read [windowMs] after the last event of the burst - the same whether that event arrived inside the
 * window or while a read was running. To keep a continuous stream of events (scrolling, animation) from starving
 * the snapshot, a trailing read is also due at most [maxWaitMs] after the last read. Every event therefore ends
 * in a snapshot of the latest window list (for example a keyboard that came up right after a window change).
 */
internal class ScreenMetaCoalescer(private val windowMs: Long = 200L, private val maxWaitMs: Long = 1_000L) {
    sealed class Action {
        object None : Action()
        object ReadNow : Action()
        data class ReadAfter(val delayMs: Long) : Action()
    }

    private val lock = Any()
    private var lastReadAtMs: Long? = null
    private var lastEventAtMs: Long = 0L
    private var reading = false
    private var dirty = false

    /** One window/focus/IME event at [nowMs]. Returns what the watcher should do next. */
    fun onEvent(nowMs: Long): Action = synchronized(lock) {
        lastEventAtMs = nowMs
        dirty = true
        if (reading) return Action.None
        val last = lastReadAtMs
        if (last == null || nowMs - last >= windowMs) {
            begin(nowMs)
            return Action.ReadNow
        }
        val due = dueAtMs()
        if (nowMs >= due) { begin(nowMs); return Action.ReadNow }
        Action.ReadAfter(due - nowMs)
    }

    /** The read that began at [nowMs] finished: an event that arrived during the read gets its trailing read. */
    fun onReadDone(nowMs: Long): Action = synchronized(lock) {
        reading = false
        if (!dirty) return Action.None
        val wait = (dueAtMs() - nowMs).coerceAtLeast(0L)
        if (wait == 0L) { begin(nowMs); return Action.ReadNow }
        Action.ReadAfter(wait)
    }

    /** The trailing timer fired at [nowMs]: read once the window since the last event (or the max wait) has passed. */
    fun onTrailingDue(nowMs: Long): Action = synchronized(lock) {
        if (!dirty || reading) return Action.None
        val due = dueAtMs()
        if (nowMs < due) return Action.ReadAfter(due - nowMs)
        begin(nowMs)
        Action.ReadNow
    }

    /** Forgets the current burst (the accessibility service unbound): the next event reads at once. */
    fun reset() = synchronized(lock) {
        lastReadAtMs = null; lastEventAtMs = 0L; reading = false; dirty = false
    }

    /** The trailing read is due [windowMs] after the last event, but no later than [maxWaitMs] after the last read. */
    private fun dueAtMs(): Long {
        val quiet = lastEventAtMs + windowMs
        val last = lastReadAtMs ?: return quiet
        return minOf(quiet, last + maxWaitMs)
    }

    private fun begin(nowMs: Long) { reading = true; lastReadAtMs = nowMs; dirty = false }
}

/**
 * The process-wide snapshot watcher: the accessibility event stream refreshes metadata off the main thread when
 * window focus or the keyboard changes, and every precheck read records the live snapshot too. A burst of window
 * events [ScreenMetaCoalescer]s into one leading read and one trailing read after the last event, so an event inside
 * the 200 ms window or one arriving while a read is running is never dropped.
 */
internal object ScreenMetaWatch {
    private val history = ScreenMetaHistory()
    private val coalescer = ScreenMetaCoalescer(200L, 1_000L)
    private val scheduler = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "appbot-screen-meta").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val timerGeneration = java.util.concurrent.atomic.AtomicLong()

    /** Called from the accessibility event stream on window/focus/IME changes. Never blocks the caller. */
    fun onWindowEvent() {
        val at = android.os.SystemClock.elapsedRealtime()
        when (val action = coalescer.onEvent(at)) {
            is ScreenMetaCoalescer.Action.ReadNow -> runRead()
            is ScreenMetaCoalescer.Action.ReadAfter -> scheduleTrailing(action.delayMs)
            ScreenMetaCoalescer.Action.None -> {}
        }
    }

    /** Drops pending trailing reads when the accessibility service unbinds: no stale read after the service stops. */
    fun cancel() {
        timerGeneration.incrementAndGet()
        coalescer.reset()
        runCatching { scheduler.purge() }
    }

    private fun runRead() {
        scheduler.execute {
            try {
                // Look the service up at read time: a queued read must not hold a reference to an unbound service.
                val svc = AppBotA11yService.instance
                if (svc != null) history.record(ScreenMetaReader.read(svc), android.os.SystemClock.elapsedRealtime())
            } catch (_: Exception) {
            } finally {
                when (val next = coalescer.onReadDone(android.os.SystemClock.elapsedRealtime())) {
                    is ScreenMetaCoalescer.Action.ReadNow -> runRead()
                    is ScreenMetaCoalescer.Action.ReadAfter -> scheduleTrailing(next.delayMs)
                    ScreenMetaCoalescer.Action.None -> {}
                }
            }
        }
    }

    private fun scheduleTrailing(delayMs: Long) {
        val generation = timerGeneration.incrementAndGet()
        runCatching {
            scheduler.schedule({
                if (generation != timerGeneration.get()) return@schedule
                when (val next = coalescer.onTrailingDue(android.os.SystemClock.elapsedRealtime())) {
                    is ScreenMetaCoalescer.Action.ReadNow -> runRead()
                    is ScreenMetaCoalescer.Action.ReadAfter -> scheduleTrailing(next.delayMs)
                    ScreenMetaCoalescer.Action.None -> {}
                }
            }, delayMs.coerceAtLeast(0L), java.util.concurrent.TimeUnit.MILLISECONDS)
        }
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
