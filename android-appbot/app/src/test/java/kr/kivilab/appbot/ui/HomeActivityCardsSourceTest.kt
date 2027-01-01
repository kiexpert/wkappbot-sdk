package kr.kivilab.appbot.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level contract of the home activity cards (there is no Compose runtime on the JVM).
 * The pure rule is ActivityCardCore.tapSlot (tested in ActivityCardCoreTest); these assertions
 * pin the UI wiring to it:
 *  - only a browser slot card gets a click handler; a feature or AI session card is not a button;
 *  - the 500 ms snapshot loop runs inside repeatOnLifecycle(STARTED), so it stops when the screen
 *    is off or the app is behind;
 *  - the first snapshot is remembered instead of recomputed on every recomposition.
 */
class HomeActivityCardsSourceTest {
    private val source = File("src/main/java/kr/kivilab/appbot/ui/HomeActivityCards.kt").readText()

    @Test fun onlyASlotCardGetsAClickHandler() {
        assertTrue("the tap target must come from ActivityCardCore.tapSlot(card)",
            source.contains("val tap = ActivityCardCore.tapSlot(card)"))
        assertTrue("onClick must be null when tapSlot is null",
            source.contains("onClick = tap?.let { slot -> { onOpenSlot(slot) } }"))
        assertFalse("every card must not be given a click lambda",
            source.contains("{ card.slot?.let(onOpenSlot) }"))
        assertTrue("clickable is attached only when onClick is not null",
            source.contains("if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier"))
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
}
