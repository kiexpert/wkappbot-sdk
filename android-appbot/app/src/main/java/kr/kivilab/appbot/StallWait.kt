package kr.kivilab.appbot

/**
 * The wait for one open, watching for a load that stopped moving. Seen in the field: a data: page at progress 20,
 * "loading", in a view attached to no window, until the 45 s cap. The cause is not known.
 */
internal object StallWait {
    /** data: pages: twice the slowest honest open measured (965 ms in 145 opens), rounded up. */
    const val DATA_STALL_MS = 2_000L
    /** http(s) pages: chosen, not measured. */
    const val WEB_STALL_MS = 10_000L
    const val CAP_MS = 45_000L
    private const val STEP_MS = 250L

    interface Page {
        /** Waits up to [ms] for the load to end. */
        fun awaitDone(ms: Long): Boolean
        /** Progress 0..100, and whether the view is attached to a window. */
        fun look(): Pair<Int, Boolean>
        /** Loads the same page once more; false when it may not (the owner holds it, another open took the tab). */
        fun reload(): Boolean
    }

    class Outcome(val finished: Boolean, val retried: Boolean, val stuck: Boolean, val progress: Int)

    /**
     * [data] pages only are loaded again, once: an http(s) address may be a one-time link, so it is never loaded
     * twice and the caller decides.
     */
    fun wait(data: Boolean, page: Page, now: () -> Long): Outcome {
        val limit = if (data) DATA_STALL_MS else WEB_STALL_MS
        val start = now()
        var since = start
        var last = -1
        var retried = false
        while (true) {
            if (page.awaitDone(STEP_MS)) return Outcome(true, retried, false, 100)
            val (progress, attached) = page.look()
            val at = now()
            if (progress != last) { last = progress; since = at }
            if (at - since >= limit && !(data && attached)) {
                if (data && !retried && page.reload()) { retried = true; last = -1; since = now(); continue }
                return Outcome(false, retried, true, progress)
            }
            if (at - start >= CAP_MS) return Outcome(false, retried, false, progress)
        }
    }
}
