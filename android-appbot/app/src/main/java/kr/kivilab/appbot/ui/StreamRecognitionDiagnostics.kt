package kr.kivilab.appbot.ui

/** Current-route-only supplemental numeric evidence. Existing DictationLiveStats
 * remains canonical for selected streams, emitted word revisions and failures.
 * No text, PCM, absolute time, source IDs or per-utterance identity is returned. */
internal class StreamRecognitionDiagnostics(
    private val currentRoute: () -> Any?,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    data class Snapshot(
        val beginAttempts: Long = 0,
        val beginUnavailable: Long = 0,
        val feedCalls: Long = 0,
        val feedSamples: Long = 0,
        val feedTokenBearingCalls: Long = 0,
        val feedWallUs: Long = 0,
        val maxFeedWallUs: Long = 0,
        val finishCalls: Long = 0,
        val finishTokenBearingCalls: Long = 0,
        val finishWallUs: Long = 0,
        val maxFinishWallUs: Long = 0,
        val fallbackEligibleChecks: Long = 0,
        val fallbackIneligibleChecks: Long = 0,
    )

    internal data class Mark(val route: Any, val start: Long)
    private var route: Any? = null
    private var counters = Snapshot()

    // A diagnostic failure must not alter native recognition, nor allow a
    // partial same-route aggregate to look complete. If route identity is
    // unknown (or conflicts with retained evidence), poison the next observed
    // route conservatively. Only a different route can recover.
    private var latestObservedRoute: Any? = null
    private var poisonedRoute: Any? = null
    private var poisonNextRoute = false
    @Synchronized private fun invalidate(known: Any?) {
        // A delayed failure from a revoked route cannot invalidate a newer
        // route already observed under this same lock.
        if (known != null && latestObservedRoute != null && latestObservedRoute !== known) return
        val certain = known != null && !poisonNextRoute && latestObservedRoute === known
        poisonedRoute = known.takeIf { certain }
        poisonNextRoute = !certain
        route = null; counters = Snapshot()
    }

    // Called under the same monitor as invalidation (mark/snapshot/record).
    private fun observeRoute(): Any? = currentRoute().also {
        if (it != null) latestObservedRoute = it
    }

    @Synchronized private fun usable(observed: Any): Boolean {
        if (poisonNextRoute) {
            poisonNextRoute = false; poisonedRoute = observed
            return false
        }
        if (poisonedRoute === observed) return false
        poisonedRoute = null
        return true
    }

    // Plain functions on purpose: a return out of nested inline lambdas around a monitor and a try is legal on a
    // desktop JVM, but the phone checks such a method more strictly.
    private fun <T> bestEffort(fallback: T, known: Any? = null, work: () -> T): T =
        try { work() } catch (_: RuntimeException) { invalidate(known); fallback }

    @Synchronized fun mark(): Mark? {
        val observed = bestEffort<Any?>(null) { observeRoute() } ?: return null
        if (!usable(observed)) return null
        return bestEffort<Mark?>(null, observed) { Mark(observed, nanoTime()) }
    }

    private fun record(mark: Mark?, update: (Snapshot) -> Snapshot) {
        if (mark == null) return
        bestEffort(Unit, mark.route) { if (currentRoute() === mark.route) apply(mark.route, update) }
    }

    @Synchronized private fun apply(marked: Any, update: (Snapshot) -> Snapshot) {
        if (observeRoute() !== marked || !usable(marked)) return
        if (route !== marked) { route = marked; counters = Snapshot() }
        counters = update(counters)
    }

    fun begin(mark: Mark?, selected: Boolean) = record(mark) {
        it.copy(beginAttempts = add(it.beginAttempts, 1),
            beginUnavailable = add(it.beginUnavailable, if (selected) 0 else 1))
    }

    /** Measures actual existing streaming engine call only, not reducer/rendering.
     * Failed calls retain their attempted wall/input-span count; the existing
     * CountedLiveWordStream remains the source of failure/visible-word counters. */
    fun tokens(samples: Int, finish: Boolean, read: () -> List<StreamingAsr.Token>): List<StreamingAsr.Token> {
        val mark = mark()
        var tokenBearing = false
        try { return read().also { tokenBearing = it.isNotEmpty() } }
        finally {
            if (mark != null) bestEffort(Unit, mark.route) {
                val us = (nanoTime() - mark.start).coerceAtLeast(0L) / 1000L
                record(mark) { old ->
                    if (finish) old.copy(
                        finishCalls = add(old.finishCalls, 1),
                        finishTokenBearingCalls = add(old.finishTokenBearingCalls, if (tokenBearing) 1 else 0),
                        finishWallUs = add(old.finishWallUs, us), maxFinishWallUs = maxOf(old.maxFinishWallUs, us))
                    else old.copy(
                        feedCalls = add(old.feedCalls, 1),
                        feedSamples = add(old.feedSamples, samples.coerceAtLeast(0).toLong()),
                        feedTokenBearingCalls = add(old.feedTokenBearingCalls, if (tokenBearing) 1 else 0),
                        feedWallUs = add(old.feedWallUs, us), maxFeedWallUs = maxOf(old.maxFeedWallUs, us))
                }
            }
        }
    }

    /** Only existing cadence's evaluated gate checks; not decoder attempts.
     * Ineligible may include capture pressure, final busy or revoked route. */
    fun fallbackCheck(eligible: Boolean) = record(mark()) {
        if (eligible) it.copy(fallbackEligibleChecks = add(it.fallbackEligibleChecks, 1))
        else it.copy(fallbackIneligibleChecks = add(it.fallbackIneligibleChecks, 1))
    }

    @Synchronized fun snapshot(): Snapshot? {
        val observed = bestEffort<Any?>(null) { observeRoute() } ?: return null
        if (!usable(observed)) return null
        return bestEffort<Snapshot?>(null, observed) {
            counters.takeIf { route === observed && observeRoute() === observed }
        }
    }
    private fun add(a: Long, b: Long) = if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b
}
