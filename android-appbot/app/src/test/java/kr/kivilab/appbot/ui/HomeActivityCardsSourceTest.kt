package kr.kivilab.appbot.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level contract of the home activity feed (there is no Compose runtime on the JVM).
 * The pure rules (ordering, grouping, pin/double-tap state machine, notice validation) are in
 * ActivityCardCore / ActivityNotice and tested there; these assertions pin the UI wiring to them:
 *  - the feed is a vertical list of the home LazyColumn (no nested LazyRow strip), each card keyed
 *    by its stable key with animateItem so a re-sort moves it smoothly;
 *  - a single tap routes to CardInteraction.onSingleTap (pin) and a double tap to onDoubleTap with
 *    fullscreenTarget (slot browser / session intervention);
 *  - the snapshot loop runs only inside repeatOnLifecycle(STARTED), first snapshot remembered;
 *  - the session intervention screen has the notice input box and sends through ActivityNotice,
 *    with the send button disabled for blank text.
 */
class HomeActivityCardsSourceTest {
    private val source = File("src/main/java/kr/kivilab/appbot/ui/HomeActivityCards.kt").readText()
    private val fullscreen = File("src/main/java/kr/kivilab/appbot/ui/HomeActivityFullscreen.kt").readText()

    @Test fun theFeedIsAVerticalLazyColumnListNotAHorizontalStrip() {
        assertFalse("no horizontal strip may remain", source.contains("LazyRow"))
        assertTrue("cards are direct items of the home LazyColumn", source.contains("internal fun LazyListScope.homeActivityCards"))
        assertTrue("each card is keyed by its stable key", source.contains("items(state.cards, key = { it.key })"))
        assertTrue("a re-sorted card moves with animateItem", source.contains(".animateItem()"))
        assertTrue("the home screen consumes the feed inside its LazyColumn", File("src/main/java/kr/kivilab/appbot/ui/HomeScreen.kt").readText()
            .contains("homeActivityCards(activity)"))
    }

    @Test fun oneTapPinsThroughThePureStateMachineAndDoubleTapOpensFullscreen() {
        assertTrue("the tap gesture uses combinedClickable", source.contains(".combinedClickable("))
        assertTrue("single tap comes from CardInteraction.onSingleTap", source.contains("interaction.onSingleTap(card.key"))
        assertTrue("double tap comes from CardInteraction.onDoubleTap", source.contains("interaction.onDoubleTap(card"))
        assertTrue("the full-screen target is resolved by ActivityCardCore.fullscreenTarget",
            source.contains("ActivityCardCore.fullscreenTarget(card)"))
        assertTrue("a slot target opens the full-screen slot", source.contains("onOpenSlotFullscreen(target.slot)"))
        assertTrue("a session target opens the intervention screen", source.contains("onOpenSessionFullscreen(target.key)"))
        assertTrue("a pinned card is marked on its row", source.contains("if (pinned) \"고정\""))
        assertFalse("no second pin implementation in the UI", source.contains("System.currentTimeMillis() + 5_000"))
    }

    @Test fun theSnapshotLoopRunsOnlyWhileStarted() {
        val produce = source.indexOf("produceState(")
        val started = source.indexOf("repeatOnLifecycle(Lifecycle.State.STARTED)")
        val loop = source.indexOf("while (true)")
        assertTrue("produceState, repeatOnLifecycle(STARTED) and a polling loop must all be present",
            produce in 0 until started && started < loop)
        assertFalse("no polling loop may exist outside repeatOnLifecycle(STARTED)",
            source.substring(0, started).contains("while (true)"))
        assertTrue("the first snapshot must be remembered, not recomputed on recomposition",
            source.contains("val initial = remember { activityCardsNow() }"))
        assertTrue("the remembered first snapshot feeds produceState",
            source.contains("produceState(initialValue = initial"))
    }

    @Test fun theSessionInterventionScreenHasTheOwnerNoticeBox() {
        assertTrue("full-screen slot screen mounts the slot's WebView (SdkPage)", fullscreen.contains("SdkPage(activity, extraId)"))
        assertTrue("session screen has the notice input box", fullscreen.contains("testTag(\"activity_session_notice_input\")"))
        assertTrue("session screen has the send button", fullscreen.contains("testTag(\"activity_session_notice_send\")"))
        assertTrue("the notice target is read fresh at click time from ActivityRecorder.noticeTarget", fullscreen.contains("ActivityRecorder.noticeTarget(sessionKey)"))
        assertTrue("send goes through ActivityNotice.send", fullscreen.contains("ActivityNotice.send(AiNotificationTools.mailbox"))
        assertTrue("blank text disables the send button", fullscreen.contains("enabled = text.isNotBlank()"))
        assertTrue("the outcome is shown as a status line", fullscreen.contains("ActivityNotice.statusText(it)"))
        assertTrue("recent call summaries are shown, no arguments/results", fullscreen.contains("s.recent.reversed()"))
    }
}
