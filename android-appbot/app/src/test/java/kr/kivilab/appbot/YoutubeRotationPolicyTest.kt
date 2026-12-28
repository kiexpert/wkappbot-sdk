package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YoutubeRotationPolicyTest {
    private fun sample(p: YoutubeRotationPolicy, t: Long, landscape: Boolean = false,
                       ad: Boolean = false, pose: Int? = 0, window: Int? = 7,
                       enter: Boolean = true, exit: Boolean = true, directAd: Boolean = ad): Boolean? =
        p.observe(t, window, landscape, pose, ad, enter, exit, directAd)
    private fun ready(p: YoutubeRotationPolicy, landscape: Boolean = false) {
        assertNull(sample(p, 0, landscape))
        assertNull(sample(p, 1600, landscape))
    }

    @Test fun restoresPortraitOnceWhenAnAdRotates() {
        val p = YoutubeRotationPolicy()
        ready(p)
        assertNull(sample(p, 1900, ad = true))
        assertEquals(false, sample(p, 2300, landscape = true, ad = true))
        assertNull(sample(p, 3000, landscape = true, ad = true))
    }

    @Test fun restoresLandscapeWithOnlyTheEnterControl() {
        val p = YoutubeRotationPolicy()
        ready(p, landscape = true)
        assertEquals(true, sample(p, 2100, ad = true, exit = false))
    }

    @Test fun unrelatedRotationDoesNotTriggerAndCanBecomeNewBaseline() {
        val p = YoutubeRotationPolicy()
        ready(p)
        assertNull(sample(p, 2100, landscape = true))
        assertNull(sample(p, 3700, landscape = true))
        assertNull(sample(p, 3800, landscape = true, ad = true))
    }

    @Test fun physicalRotationAndUnknownPoseBothBlock() {
        for (pose in listOf(null, 1)) {
            val p = YoutubeRotationPolicy()
            ready(p)
            assertNull(sample(p, 2000, landscape = true, pose = pose, ad = true))
        }
    }

    @Test fun deliberateUiInteractionDoesNotTrigger() {
        val p = YoutubeRotationPolicy()
        ready(p)
        p.userAction(1700)
        assertNull(sample(p, 2000, landscape = true, ad = true))
    }

    @Test fun foregroundExitAndWindowChangeDoNotTrigger() {
        for (next in listOf(null, 8)) {
            val p = YoutubeRotationPolicy()
            ready(p)
            assertNull(sample(p, 1900, landscape = true, window = next, ad = true))
        }
    }

    @Test fun lateControlCanRestoreButWrongOrAmbiguousControlCannot() {
        val p = YoutubeRotationPolicy()
        ready(p)
        assertNull(sample(p, 2100, landscape = true, ad = true, exit = false))
        assertEquals(false, sample(p, 2600, landscape = true, ad = true))
    }

    @Test fun staleOrMissingAdEvidenceNeverTriggersRecovery() {
        val p = YoutubeRotationPolicy()
        ready(p)
        assertNull(sample(p, 1900, ad = true))
        assertNull(sample(p, 4501, landscape = true))
        val cold = YoutubeRotationPolicy()
        assertNull(sample(cold, 500, landscape = true, ad = true))
    }

    @Test fun longRunningAdDoesNotAuthorizeAnUnrelatedLateRotation() {
        val p = YoutubeRotationPolicy()
        ready(p)
        for (time in listOf(1900L, 2700L, 3500L, 4300L, 5100L))
            assertNull(sample(p, time, ad = true))
        assertNull(sample(p, 6200, landscape = true, ad = true))
    }

    @Test fun laterAdCanRecoverOnlyAfterRestabilizingThePlayer() {
        val p = YoutubeRotationPolicy()
        ready(p)
        assertEquals(false, sample(p, 1900, landscape = true, ad = true))
        assertNull(sample(p, 4600))
        assertNull(sample(p, 6200))
        assertEquals(false, sample(p, 7000, landscape = true, ad = true))
    }

    private fun observeLongAd(p: YoutubeRotationPolicy) {
        ready(p)
        for (t in 1900L..7100L step 650L) assertNull(sample(p, t, ad = true))
    }

    @Test fun lateAdEndingCanRestoreOnceAfterAnObservedOrientationChange() {
        val p = YoutubeRotationPolicy()
        observeLongAd(p)
        assertNull(sample(p, 7750, landscape = true, ad = true))
        assertEquals(false, sample(p, 8400, landscape = true))
        assertNull(sample(p, 9050, landscape = true))
    }

    @Test fun aFreshAdEndCanWaitBrieflyForTheRightControlAndRotation() {
        val p = YoutubeRotationPolicy()
        observeLongAd(p)
        assertNull(sample(p, 7750))
        assertNull(sample(p, 8400, landscape = true, exit = false))
        assertEquals(false, sample(p, 9050, landscape = true))
    }

    @Test fun priorMismatchOrStaleWindowCannotBeReclassifiedWhenAnAdEnds() {
        val prior = YoutubeRotationPolicy()
        observeLongAd(prior)
        for (t in listOf(7750L, 8400L, 9050L)) assertNull(sample(prior, t, landscape = true, ad = true))
        assertNull(sample(prior, 9700, landscape = true))

        val stale = YoutubeRotationPolicy()
        observeLongAd(stale)
        assertNull(sample(stale, 9000, landscape = true))
    }

    @Test fun weakEvidenceAndLateControlDoNotExtendEndWindow() {
        val isolated = YoutubeRotationPolicy()
        ready(isolated)
        assertNull(sample(isolated, 1900, ad = true))
        assertNull(sample(isolated, 2550))
        // This old start window expires even though the isolated marker briefly existed.
        assertNull(sample(isolated, 6000, landscape = true))

        val labelOnly = YoutubeRotationPolicy()
        ready(labelOnly)
        for (t in 1900L..7100L step 650L) assertNull(sample(labelOnly, t, ad = true, directAd = false))
        assertNull(sample(labelOnly, 7750, landscape = true))

        val late = YoutubeRotationPolicy()
        observeLongAd(late)
        assertNull(sample(late, 7750))
        assertNull(sample(late, 8400, landscape = true, exit = false))
        assertNull(sample(late, 9200, landscape = true))
    }

    @Test fun lateAdEndingDoesNotOverrideUserActionsOrPoseOrWindowChanges() {
        for (case in 0..2) {
            val p = YoutubeRotationPolicy()
            observeLongAd(p)
            if (case == 0) p.userAction(7500)
            assertNull(sample(p, 7750, landscape = true,
                pose = if (case == 1) 1 else 0, window = if (case == 2) 8 else 7))
        }
    }

    @Test fun excessivelyLongAdSessionCannotAuthorizeAnEndRecovery() {
        val p = YoutubeRotationPolicy()
        ready(p)
        for (t in 1900L..125400L step 650L) assertNull(sample(p, t, ad = true))
        assertNull(sample(p, 125900, landscape = true))
    }
}
