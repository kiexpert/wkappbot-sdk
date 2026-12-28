package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class YoutubeSecondarySkipPolicyTest {
    @Test fun noPollingOnPrimaryDisplayOrWhenDisabled() {
        assertFalse(YoutubeSecondarySkipPolicy.shouldRun(true, intArrayOf(0)))
        assertFalse(YoutubeSecondarySkipPolicy.shouldRun(true, intArrayOf()))
        assertFalse(YoutubeSecondarySkipPolicy.shouldRun(false, intArrayOf(0, 3)))
    }

    @Test fun secondaryDisplayIsIndependentOfPrimaryAndDefaultIsNeverATarget() {
        assertTrue(YoutubeSecondarySkipPolicy.shouldRun(true, intArrayOf(0, 3)))
        assertTrue(YoutubeSecondarySkipPolicy.shouldRun(true, intArrayOf(3)))
        assertFalse(YoutubeSecondarySkipPolicy.isSecondary(0))
        assertFalse(YoutubeSecondarySkipPolicy.isSecondary(-1))
        assertTrue(YoutubeSecondarySkipPolicy.isSecondary(3))
    }
}
