package kr.kivilab.appbot

/**
 * The wait for one open, watching for a load that stopped moving. Seen in the field: a page at progress 20, "loading",
 * in a view attached to no window, until the 45 s cap; a second load of it stopped at the same point. So it is the
 * view, and the SAME load is given a window: the private one a picture uses. Never a second request.
 */
internal object StallWait {
    /** data: pages: twice the slowest honest open measured (965 ms in 145 opens), rounded up. */
    const val DATA_STALL_MS = 2_000L
    /** http(s) pages: chosen, not measured. */
    const val WEB_STALL_MS = 10_000L
    const val CAP_MS = 45_000L
    private const val STEP_MS = 250L

    interface Page {
        /** Waits up to [ms] for the load to end (or to be given up: dropped, page process gone). */
        fun awaitDone(ms: Long): Boolean
        /** Progress 0..100, and whether the view is attached to a window. */
        fun look(): Pair<Int, Boolean>
        /** Gives the view the private window; false when it may not or cannot (owner holds it, attached, no window). */
        fun lend(): Boolean
        /** False once a screen of the owner's took the view out of the private window. */
        fun stillLent(): Boolean
        /** Takes the view back. Called exactly once after a [lend] that answered true. */
        fun giveBack()
    }

    class Outcome(
        val finished: Boolean, val lent: Boolean, val stuck: Boolean, val progress: Int,
        /** After lending: ms until the progress changed, and until the load ended; -1 when it did not. */
        val movedMs: Long = -1, val finishedMs: Long = -1,
    )

    fun wait(data: Boolean, page: Page, now: () -> Long): Outcome {
        val limit = if (data) DATA_STALL_MS else WEB_STALL_MS
        val start = now()
        var since = start
        var last = -1
        var lentAt = -1L
        var moved = -1L
        var holding = false
        fun end() { if (holding) { holding = false; page.giveBack() } }
        try {
            while (true) {
                if (page.awaitDone(STEP_MS)) {
                    val done = if (lentAt < 0) -1L else now() - lentAt
                    return Outcome(true, lentAt >= 0, false, 100, moved, done)
                }
                if (holding && !page.stillLent()) end() // the owner opened the browser: the loan is over
                val (progress, attached) = page.look()
                val at = now()
                if (progress != last) {
                    if (lentAt >= 0 && last >= 0 && moved < 0) moved = at - lentAt
                    last = progress
                    since = at
                }
                // A view on a screen is left alone: a data: page there is only waited for.
                val ours = holding || !attached
                if (at - since >= limit && (ours || !data)) {
                    if (lentAt < 0 && !attached && page.lend()) { holding = true; lentAt = now(); since = lentAt; continue }
                    return Outcome(false, lentAt >= 0, true, progress, moved)
                }
                if (at - start >= CAP_MS) return Outcome(false, lentAt >= 0, false, progress, moved)
            }
        } finally {
            end()
        }
    }
}
