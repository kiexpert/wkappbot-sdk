package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [AiBellNudgePolicy] on a fake clock: every boundary of the grace, the cooldown and the dedupe. */
class AiBellNudgePolicyTest {
    private var now = 1_000L
    private fun policy(grace: Long = 9_000L, cooldown: Long = 60_000L, remembered: Int = 256) =
        AiBellNudgePolicy(idleGraceMs = grace, cooldownMs = cooldown, maxRemembered = remembered, clock = { now })

    private fun ask(enabled: Boolean = true, pending: Set<String> = setOf("a"), inFront: Boolean = true,
                    polling: Boolean = false, typing: Boolean = false, busy: Boolean = false, draft: Boolean = false,
                    input: Boolean = true, bell: Boolean = false) =
        BellNudgeRequest(enabled, pending, inFront, polling, typing, busy, draft, input, bell)

    @Test fun theBellIsTheBellEmoji() {
        assertEquals("🔔", AiBellNudgePolicy.BELL)
    }

    @Test fun offUntilTheOwnerTurnsItOn() {
        assertEquals(BellNudgeAction.DISABLED, policy().decide(ask(enabled = false)).action)
        assertEquals(BellNudgeAction.DISABLED, policy().decide(BellNudgeRequest()).action)
    }

    @Test fun theBellGoesInFirstAndIsSentAfterNineSeconds() {
        val p = policy()
        val typed = p.decide(ask())
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, typed.action)
        assertEquals(9_000L, typed.waitMs)
        assertEquals(setOf("a"), typed.targetIds)
        // The phone typed it: the wait counts from the moment it went in.
        assertEquals(9_000L, p.decide(ask(bell = true)).waitMs)
        now += 8_999
        val almost = p.decide(ask(bell = true))
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, almost.action)
        assertEquals(1L, almost.waitMs)
        now += 1
        val sent = p.decide(ask(bell = true))
        assertEquals(BellNudgeAction.SEND_NOW, sent.action)
        assertEquals(setOf("a"), sent.targetIds)
        assertFalse(sent.eraseBell)
    }

    @Test fun anAcknowledgementDuringTheWaitTakesTheBellBack() {
        val p = policy()
        p.decide(ask())
        now += 5_000
        val acked = p.decide(ask(pending = emptySet(), bell = true))
        assertEquals(BellNudgeAction.CANCEL_ACKED, acked.action)
        assertTrue(acked.eraseBell)
        assertEquals(0L, acked.waitMs)
    }

    @Test fun turningTheSettingOffTakesTheBellBack() {
        val p = policy()
        p.decide(ask())
        now += 2_000
        val off = p.decide(ask(enabled = false, bell = true))
        assertEquals(BellNudgeAction.DISABLED, off.action)
        assertTrue(off.eraseBell)
    }

    @Test fun theOwnersDraftIsNeverTouched() {
        val p = policy()
        val draft = p.decide(ask(draft = true))
        assertEquals(BellNudgeAction.SKIP_USER_DRAFT, draft.action)
        assertFalse(draft.eraseBell)
        assertTrue(draft.targetIds.isEmpty())
        // The grace only starts once the input is empty again.
        now += 1_000
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask()).action)
    }

    @Test fun typingElsewhereStopsTheWaitAndTheWaitStartsOver() {
        val p = policy()
        p.decide(ask())
        now += 2_000
        val stopped = p.decide(ask(typing = true, bell = true))
        assertEquals(BellNudgeAction.SKIP_USER_ACTIVE, stopped.action)
        assertTrue(stopped.eraseBell)
        now += 100
        val again = p.decide(ask())
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, again.action)
        assertEquals(9_000L, again.waitMs)
    }

    @Test fun aScreenThatIsNotTheTargetsIsNeverSwitchedTo() {
        val p = policy()
        val decision = p.decide(ask(inFront = false))
        assertEquals(BellNudgeAction.SKIP_NOT_IN_FRONT, decision.action)
        assertEquals(0L, decision.waitMs)
        assertTrue(decision.targetIds.isEmpty())
    }

    @Test fun anAnsweringTargetAPollingTargetAndNoInputAreLeftAlone() {
        val p = policy()
        assertEquals(BellNudgeAction.SKIP_TARGET_BUSY, p.decide(ask(busy = true)).action)
        assertEquals(BellNudgeAction.SKIP_TARGET_POLLING, p.decide(ask(polling = true)).action)
        assertEquals(BellNudgeAction.SKIP_NO_INPUT, p.decide(ask(input = false)).action)
    }

    @Test fun zeroGraceTypesAndSendsAtOnce() {
        val sent = policy(grace = 0L).decide(ask())
        assertEquals(BellNudgeAction.SEND_NOW, sent.action)
        assertEquals(setOf("a"), sent.targetIds)
    }

    @Test fun oneNoticeIsNeverNudgedTwice() {
        val p = policy()
        p.decide(ask())
        now += 9_000
        assertEquals(BellNudgeAction.SEND_NOW, p.decide(ask(bell = true)).action)
        now += 60_000
        // Long after the cooldown, and still unacknowledged: the same notice stays nudged once.
        assertEquals(BellNudgeAction.SKIP_ALREADY_NUDGED, p.decide(ask()).action)
    }

    @Test fun theWholeBatchIsMarkedSoNoPartOfItIsNudgedAgain() {
        val p = policy()
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask(pending = setOf("a", "b"))).action)
        now += 9_000
        assertEquals(setOf("a", "b"), p.decide(ask(pending = setOf("a", "b"), bell = true)).targetIds)
        now += 60_000
        assertEquals(BellNudgeAction.SKIP_ALREADY_NUDGED, p.decide(ask(pending = setOf("a", "b"))).action)
        // Only b is left unacknowledged: it was part of the bell that went out, so it is not nudged again either.
        assertEquals(BellNudgeAction.SKIP_ALREADY_NUDGED, p.decide(ask(pending = setOf("b"))).action)
        // A notice that arrived after the bell is a new one and is nudged.
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask(pending = setOf("b", "c"))).action)
    }

    @Test fun theCooldownIsSixtySecondsAndOnlySendingStartsIt() {
        val p = policy()
        p.decide(ask())
        now += 9_000
        assertEquals(BellNudgeAction.SEND_NOW, p.decide(ask(bell = true)).action)
        now += 30_000
        assertEquals(BellNudgeAction.SKIP_COOLDOWN, p.decide(ask(pending = setOf("new"))).action)
        now = 69_999
        assertEquals(BellNudgeAction.SKIP_COOLDOWN, p.decide(ask(pending = setOf("new"))).action)
        now = 70_000
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask(pending = setOf("new"))).action)
    }

    @Test fun aSkipDoesNotConsumeTheCooldown() {
        val p = policy()
        p.decide(ask())
        now += 9_000
        p.decide(ask(bell = true)) // sent at 10_000, so the cooldown ends at 70_000
        now = 70_000
        assertEquals(BellNudgeAction.SKIP_USER_DRAFT, p.decide(ask(pending = setOf("new"), draft = true)).action)
        now = 70_001
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask(pending = setOf("new"))).action)
        assertEquals(0L, p.cooldownRemaining())
    }

    @Test fun aPressRefusedBeforeSendingCanBeTriedAgainAfterTheCooldown() {
        val p = policy()
        p.decide(ask())
        now += 9_000
        val sent = p.decide(ask(bell = true))
        assertEquals(BellNudgeAction.SEND_NOW, sent.action)
        p.notSent(sent.targetIds)
        now += 1
        assertEquals(BellNudgeAction.SKIP_COOLDOWN, p.decide(ask()).action)
        now += 59_999
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask()).action)
    }

    @Test fun aBellThatVanishesIsTypedAgain() {
        val p = policy()
        p.decide(ask())
        now += 1_000
        // Nothing typed it back: the wait starts over instead of sending a bell that is not there.
        val again = p.decide(ask())
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, again.action)
        assertEquals(9_000L, again.waitMs)
    }

    @Test fun rememberedNoticesAreBounded() {
        val p = policy(remembered = 2)
        for (id in listOf("a", "b", "c")) {
            p.decide(ask(pending = setOf(id)))
            now += 9_000
            assertEquals(BellNudgeAction.SEND_NOW, p.decide(ask(pending = setOf(id), bell = true)).action)
            now += 60_000
        }
        // The oldest mark was dropped, so it can be nudged again; the newest one cannot.
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask(pending = setOf("a"))).action)
        assertEquals(BellNudgeAction.SKIP_ALREADY_NUDGED, p.decide(ask(pending = setOf("c"))).action)
    }

    @Test fun forgetClearsEveryMarkAndTheCooldown() {
        val p = policy()
        p.decide(ask())
        now += 9_000
        p.decide(ask(bell = true))
        p.forget()
        assertEquals(0L, p.cooldownRemaining())
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask()).action)
    }
}

/** The mailbox side of the nudge: which recipients of an app a bell may wake, and which notice ids are still open. */
class AiBellNudgeMailboxTest {
    private var now = 0L
    private val wake = WakeTarget.parse("com.anthropic.claude", "input_box", "send_btn", "확인", "kr.kivilab.appbot.debug")!!

    @Test fun onlyAnUnacknowledgedNoticeOfANonPollingSeatWithAWakeTargetQualifies() {
        val box = AiMailbox { now }
        box.seen("pair-1", "Duet")
        val note = box.notice("pair-1", "local-s1", "sector_answer", "answer").id!!
        // Queued but no wake target yet: a bell needs an app to type into.
        assertTrue(box.nudgeTargets("com.anthropic.claude").isEmpty())
        assertEquals(listOf(note), box.unackedIds("pair-1"))
        box.receive("pair-1", "local-s1", "Duet", 0, wake)
        // The seat holds a live receive lease, so it reads the notice by itself.
        assertTrue(box.nudgeTargets("com.anthropic.claude").isEmpty())
        now += AiMailbox.LEASE_MS + 1
        val n = box.nudgeTargets("com.anthropic.claude").single()
        assertEquals("pair-1", n.pairing)
        assertEquals(wake, n.wake)
        // Another app never matches; passing null asks about every app.
        assertTrue(box.nudgeTargets("com.openai.chatgpt").isEmpty())
        assertEquals(1, box.nudgeTargets(null).size)
        // Acknowledged: nothing left to wake.
        assertEquals("delivered", box.ack("pair-1", note, "local-s1").state)
        assertTrue(box.unackedIds("pair-1").isEmpty())
        assertTrue(box.nudgeTargets("com.anthropic.claude").isEmpty())
    }

    @Test fun aNoticeForAnotherPairingIsNotCounted() {
        val box = AiMailbox { now }
        val one = box.notice("pair-1", null, "sector_answer", "for one").id!!
        val other = box.notice("pair-2", null, "sector_answer", "for another").id!!
        assertEquals(listOf(one), box.unackedIds("pair-1"))
        assertEquals(listOf(other), box.unackedIds("pair-2"))
    }
}
