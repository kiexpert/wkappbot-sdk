package kr.kivilab.appbot

/** Only the same foreground player can recover, once per observed ad. No Android dependencies. */
internal class YoutubeRotationPolicy {
    private data class Baseline(val window: Int, val landscape: Boolean, val pose: Int, val since: Long)
    private var baseline: Baseline? = null
    private var candidate: Baseline? = null
    private var adAt: Long? = null
    private var adStartedAt: Long? = null
    private var tried = false
    private var blockedUntil = 0L

    fun reset() {
        baseline = null
        candidate = null
        adAt = null
        adStartedAt = null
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
        if (ad) {
            if (adAt?.let { now - it > 2500 } != false) adStartedAt = now
            adAt = now
        }
        val recentAd = adAt?.let { now - it <= 2500 } == true
        if (!recentAd) {
            if (tried) reset()
            adAt = null
            adStartedAt = null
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
        // Seeing an ad for a long time does not make an unrelated late rotation ad-caused.
        if (tried || before.landscape == landscape || adStartedAt?.let { now - it > 4000 } != false)
            return null
        if (before.landscape && !enterReady || !before.landscape && !exitReady) return null
        tried = true
        return before.landscape
    }
}
