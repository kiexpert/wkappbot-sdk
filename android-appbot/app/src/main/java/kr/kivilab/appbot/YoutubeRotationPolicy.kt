package kr.kivilab.appbot

/** Only the same foreground player can recover, once per observed ad. No Android dependencies. */
internal class YoutubeRotationPolicy {
    private companion object {
        const val AD_EVIDENCE_MS = 2500L
        const val AD_START_MS = 4000L
        const val MAX_AD_SESSION_MS = 120_000L
        const val MAX_SAMPLE_GAP_MS = 1500L
        const val MIN_CONFIRMED_AD_MS = 1300L
        const val END_TRANSITION_MS = 1300L
    }

    private data class Baseline(val window: Int, val landscape: Boolean, val pose: Int, val since: Long)
    private var baseline: Baseline? = null
    private var candidate: Baseline? = null
    private var adAt: Long? = null
    private var adStartedAt: Long? = null
    private var confirmedAdSince: Long? = null
    private var adEndAt: Long? = null
    private var divergedAt: Long? = null
    private var tried = false
    private var blockedUntil = 0L

    fun reset() {
        baseline = null
        candidate = null
        adAt = null
        adStartedAt = null
        confirmedAdSince = null
        adEndAt = null
        divergedAt = null
        tried = false
    }

    fun userAction(now: Long) {
        reset()
        blockedUntil = now + 3500
    }

    /** Returns the prior orientation only if a unique, direction-specific player control is ready. */
    fun observe(now: Long, window: Int?, landscape: Boolean, pose: Int?, ad: Boolean,
                enterReady: Boolean, exitReady: Boolean, directAd: Boolean = ad): Boolean? {
        if (window == null || pose == null || now < blockedUntil) {
            reset()
            return null
        }
        if (baseline?.let { it.window != window || it.pose != pose } == true) reset()
        val lastAd = adAt
        val before = baseline
        if (ad) {
            if (lastAd == null || now - lastAd > AD_EVIDENCE_MS) {
                adStartedAt = now
                confirmedAdSince = null
            }
            adEndAt = null
            // Require consecutive, closely spaced ad evidence while the player still matches
            // the baseline. An isolated marker or an already-rotated window cannot arm this.
            if (lastAd == null || now - lastAd > MAX_SAMPLE_GAP_MS) confirmedAdSince = null
            if (!directAd) confirmedAdSince = null
            if (directAd && before?.landscape == landscape && confirmedAdSince == null) confirmedAdSince = now
            adAt = now
        } else {
            // Only the first nearby sample losing a confirmed ad marker opens the short
            // end window. Ordinary video completion without observed ad evidence cannot.
            val sustained = confirmedAdSince?.let { since ->
                lastAd != null && lastAd - since >= MIN_CONFIRMED_AD_MS && now - lastAd <= MAX_SAMPLE_GAP_MS
            } == true
            if (sustained && adStartedAt?.let { now - it <= MAX_AD_SESSION_MS } == true) adEndAt = now
            confirmedAdSince = null
        }
        val recentAd = adAt?.let { now - it <= AD_EVIDENCE_MS } == true
        if (!recentAd) {
            if (tried) reset()
            adAt = null
            adStartedAt = null
            confirmedAdSince = null
            adEndAt = null
            divergedAt = null
            val old = candidate
            if (old == null || old.window != window || old.pose != pose || old.landscape != landscape) {
                candidate = Baseline(window, landscape, pose, now)
            } else if (now - old.since >= 1500) {
                baseline = old
            }
            return null
        }

        candidate = null
        if (before == null) return null
        if (before.landscape == landscape) {
            divergedAt = null
            return null
        }
        val changed = divergedAt ?: now.also { divergedAt = it }
        val nearStart = adStartedAt?.let { now - it <= AD_START_MS } == true
        val nearEnd = adEndAt?.let { end ->
            now - end <= END_TRANSITION_MS && kotlin.math.abs(changed - end) <= END_TRANSITION_MS
        } == true
        if (tried || (!nearStart && !nearEnd)) return null
        if (before.landscape && !enterReady || !before.landscape && !exitReady) return null
        tried = true
        return before.landscape
    }
}
