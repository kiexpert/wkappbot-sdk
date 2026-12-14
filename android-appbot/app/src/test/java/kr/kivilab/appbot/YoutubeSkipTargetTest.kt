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

    // Window list shaped like the live phone read on 2026-12-14: Claude Duet active and focused on
    // display 0, YouTube inactive and unfocused on the DeX display 192.
    private data class Win(val id: Int, val display: Int, val pkg: String, val app: Boolean = true)

    private fun eventRoot(active: String?, windows: List<Win>, windowId: Int, pkg: String) =
        YoutubeSkipTarget.eventRoot(
            active?.let { windows.first { w -> w.pkg == it } }, windows, windowId,
            idOf = { it.id }, isApplication = { it.app }, rootOf = { it },
            matches = { it.id == windowId && it.pkg == pkg }
        )

    @Test fun inactiveYoutubeWindowOnDexDisplayIsTheEventRoot() {
        val duet = Win(12592, 0, "com.anthropic.aibo")
        val bar = Win(12666, 192, "com.android.systemui")
        val yt = Win(12677, 192, YoutubeSkipAd.YOUTUBE_PACKAGE)
        val launcher = Win(12664, 192, "com.sec.android.app.launcher")
        val windows = listOf(duet, bar, yt, launcher)
        assertSame(yt, eventRoot("com.anthropic.aibo", windows, 12677, YoutubeSkipAd.YOUTUBE_PACKAGE))
        // The same window listed twice (DeX snapshot) is still found; PR 799's singleOrNull lost it.
        assertSame(yt, eventRoot("com.anthropic.aibo", windows + yt, 12677, YoutubeSkipAd.YOUTUBE_PACKAGE))
        // Another app's event never resolves to YouTube's window.
        assertNull(eventRoot("com.anthropic.aibo", windows, 12592, YoutubeSkipAd.YOUTUBE_PACKAGE))
        // A non-application window with that id is not a target.
        assertNull(eventRoot(null, listOf(yt.copy(app = false)), 12677, YoutubeSkipAd.YOUTUBE_PACKAGE))
    }

    @Test fun secondaryPollerRunsForTheDexDisplay() {
        assertTrue(YoutubeSecondarySkipPolicy.shouldRun(true, intArrayOf(0, 192)))
    }

    private class IdNode(val id: String?, val parent: IdNode? = null)

    @Test fun textMatchesCountOnlyInsideThePlayer() {
        // Ids seen live: watch_player > player_overlays; page content sits in watch_list.
        val root = IdNode(null)
        val player = IdNode("com.google.android.youtube:id/watch_player", root)
        val overlays = IdNode("com.google.android.youtube:id/player_overlays", player)
        val skipText = IdNode(null, IdNode(null, overlays))
        val comment = IdNode(null, IdNode("com.google.android.youtube:id/watch_list", root))
        assertTrue(YoutubeSkipTarget.inPlayer(skipText, { it.parent }, { it.id }))
        assertFalse(YoutubeSkipTarget.inPlayer(comment, { it.parent }, { it.id }))
        // The package part is ignored: "youtube" in it is not a player id.
        assertFalse(YoutubeSkipTarget.inPlayer(IdNode("com.example.player:id/row"), { it.parent }, { it.id }))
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
