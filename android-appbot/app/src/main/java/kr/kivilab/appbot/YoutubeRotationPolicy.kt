package kr.kivilab.appbot

/** Only the same foreground player can recover, once per observed ad. No Android dependencies. */
internal class YoutubeRotationPolicy {
    private data class Baseline(val window: Int, val landscape: Boolean, val pose: Int, val since: Long)
    private var baseline: Baseline? = null
    private var candidate: Baseline? = null
    private var adAt: Long? = null
    private var tried = false
    private var blockedUntil = 0L

    fun reset() {
        baseline = null
        candidate = null
        adAt = null
        tried = false
    }

    fun userAction(now: Long) {
        reset()
        blockedUntil = now + 3500
    }

    /** Returns the prior orientation only if a unique, direction-specific player control is ready. */
    fun observe(now: Long, window: Int?, landscape: Boolean, pose: Int?, ad: Boolean,
                enterReady: Boolean, exitReady: Boolean): Boolean? {
        if (window == null || pose == null || now < blockedUntil) {
            reset()
            return null
        }
        if (baseline?.let { it.window != window || it.pose != pose } == true) reset()
        if (ad) adAt = now
        val recentAd = adAt?.let { now - it <= 2500 } == true
        if (!recentAd) {
            if (tried) reset()
            adAt = null
            val old = candidate
            if (old == null || old.window != window || old.pose != pose || old.landscape != landscape) {
                candidate = Baseline(window, landscape, pose, now)
            } else if (now - old.since >= 1500) {
                baseline = old
            }
            return null
        }

        candidate = null
        val before = baseline ?: return null
        if (tried || before.landscape == landscape) return null
        if (before.landscape && !enterReady || !before.landscape && !exitReady) return null
        tried = true
        return before.landscape
    }
}
