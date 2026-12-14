package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class YoutubeSkipTargetTest {
    // Identity equality, like distinct accessibility nodes.
    private class Node(val name: String, val clickable: Boolean = false, val parent: Node? = null) {
        override fun toString() = name
    }

    private fun pick(vararg hits: Node) =
        YoutubeSkipTarget.pick(hits.toList(), parentOf = { it.parent }, actionable = { it.clickable })

    private fun pressed(p: YoutubeSkipTarget.Pick<Node>): Node? = (p as? YoutubeSkipTarget.Pick.Press<Node>)?.control
    private fun stage(p: YoutubeSkipTarget.Pick<Node>): String? = (p as? YoutubeSkipTarget.Pick.Stop)?.stage

    @Test fun youtubeContainerAndItsLabelAreOneButton() {
        // skip_ad_button (clickable, desc "Skip ad") > LinearLayout > TextView "Skip": both labelled.
        // PR 799 stopped here with ambiguous_target.
        val player = Node("player", clickable = true)
        val button = Node("skip_ad_button", clickable = true, parent = player)
        val row = Node("row", parent = button)
        val text = Node("skip_ad_button_text", parent = row)
        assertSame(button, pressed(pick(button, text)))
    }

    @Test fun labelTwoLevelsUnderTheClickableControlIsPressed() {
        // PR 799 only looked at the direct parent: target_not_clickable.
        val button = Node("button", clickable = true)
        val text = Node("text", parent = Node("row", parent = button))
        assertSame(button, pressed(pick(text)))
    }

    @Test fun nestedClickablesPressTheInnermostNotThePlayerSurface() {
        val player = Node("player", clickable = true)
        val button = Node("button", clickable = true, parent = Node("overlay", parent = player))
        val label = Node("label", parent = button)
        val stray = Node("stray", parent = player)
        assertSame(button, pressed(pick(label, stray)))
    }

    @Test fun twoSeparateButtonsStillFailClosed() {
        val a = Node("a", clickable = true)
        val b = Node("b", clickable = true)
        assertEquals("ambiguous_target", stage(pick(a, b)))
    }

    @Test fun noClickableAncestorWithinReachStops() {
        var n = Node("top", clickable = true)
        repeat(YoutubeSkipTarget.MAX_ANCESTOR_STEPS + 1) { n = Node("level$it", parent = n) }
        assertEquals("target_not_clickable", stage(pick(n)))
        assertEquals("target_not_clickable", stage(pick(Node("orphan"))))
    }

    @Test fun nothingLabelled() {
        assertEquals("no_visible_target", stage(pick()))
    }

    @Test fun skipLabelsMatchTheButtonNotTheCountdown() {
        assertTrue(YoutubeSkipAd.isSkipLabel("Skip", null, null))
        assertTrue(YoutubeSkipAd.isSkipLabel(null, "Skip ad", null))
        assertTrue(YoutubeSkipAd.isSkipLabel("Skip ads", null, null))
        assertTrue(YoutubeSkipAd.isSkipLabel("건너뛰기", null, null))
        assertTrue(YoutubeSkipAd.isSkipLabel(null, "광고 건너뛰기", null))
        assertTrue(YoutubeSkipAd.isSkipLabel(null, null, "com.google.android.youtube:id/skip_ad_button"))
        assertTrue(YoutubeSkipAd.isSkipLabel("", null, "com.google.android.youtube:id/modern_skip_ad_text"))
        assertTrue(YoutubeSkipAd.isSkipLabel(null, null, "com.google.android.youtube:id/skip_ad_button_text"))

        assertFalse(YoutubeSkipAd.isSkipLabel("Skip in 5", null, null))
        assertFalse(YoutubeSkipAd.isSkipLabel(null, "5초 후 건너뛰기", null))
        assertFalse(YoutubeSkipAd.isSkipLabel("5", null, "com.google.android.youtube:id/skip_ad_button_text"))
        assertFalse(YoutubeSkipAd.isSkipLabel("Skip navigation", null, null))
        assertFalse(YoutubeSkipAd.isSkipLabel(null, null, "kr.kivilab.appbot:id/settings_skip_ad_switch"))
    }

    @Test fun frameworkLookupIdsAreFullyQualifiedYoutubeIds() {
        assertTrue(YoutubeSkipAd.youtubeSkipViewIds.all { it.startsWith("com.google.android.youtube:id/") })
        assertTrue("com.google.android.youtube:id/skip_ad_button" in YoutubeSkipAd.youtubeSkipViewIds)
    }
}
