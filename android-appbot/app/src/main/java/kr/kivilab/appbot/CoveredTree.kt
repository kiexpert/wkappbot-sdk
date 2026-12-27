package kr.kivilab.appbot

/**
 * The last tree a caller read from each app, so an app that is covered later can still be answered, marked stale.
 *
 * Android exposes no window and no node for a fully covered activity (measured, API 34 and 36), so this is a copy of
 * text already returned to a paired caller. Nothing is captured on its own: only a11y_tree / a11y_snapshot reads fill it.
 * Memory only, bounded by packages, lines, characters and age; never written to disk or to the session log.
 */
internal class CoveredTreeStore(private val clock: () -> Long) {
    class Entry(val packageName: String, val displayId: Int, val lines: List<String>, val truncated: Boolean, val ageMs: Long)

    private class Kept(val displayId: Int, val lines: List<String>, val truncated: Boolean, val at: Long)

    /** Insertion order is read order: [put] removes before adding, so the first key is the oldest. */
    private val kept = LinkedHashMap<String, Kept>()

    @Synchronized
    fun put(packageName: String, displayId: Int, lines: List<String>, truncated: Boolean) {
        expire()
        kept.remove(packageName)
        if (lines.isEmpty()) return
        val held = ArrayList<String>()
        var chars = 0
        for (line in lines) {
            if (held.size >= MAX_LINES || chars + line.length > MAX_CHARS) break
            chars += line.length
            held.add(line)
        }
        kept[packageName] = Kept(displayId, held, truncated || held.size < lines.size, clock())
        while (kept.size > MAX_PACKAGES) kept.remove(kept.keys.first())
    }

    @Synchronized
    fun get(packageName: String): Entry? {
        expire()
        return kept[packageName]?.let { Entry(packageName, it.displayId, it.lines, it.truncated, clock() - it.at) }
    }

    @Synchronized
    fun entries(): List<Entry> {
        expire()
        return kept.keys.toList().mapNotNull(::get)
    }

    @Synchronized
    fun clear() = kept.clear()

    private fun expire() {
        val now = clock()
        kept.entries.removeIf { now - it.value.at >= MAX_AGE_MS }
    }

    companion object {
        const val MAX_AGE_MS = 10 * 60_000L
        const val MAX_PACKAGES = 8
        const val MAX_LINES = 400
        const val MAX_CHARS = 32_000
    }
}

/** How a live window was obtained. Cached answers say "cached" and never go through here. */
internal object Obtained {
    class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun overlaps(o: Box) = left < o.right && o.left < right && top < o.bottom && o.top < bottom
    }

    /** "split" when another application window shares the display side by side; else "live-display-N". */
    fun live(displayId: Int, window: Box, otherAppWindows: List<Box>): String =
        if (otherAppWindows.any { !it.overlaps(window) }) "split" else "live-display-$displayId"
}
