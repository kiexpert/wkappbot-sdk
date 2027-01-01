package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [AiBellNudgePolicy] on a fake clock: every boundary of the grace, the cooldown, the dedupe and the forced nudge. */
class AiBellNudgePolicyTest {
    private var now = 1_000L
    private fun policy(grace: Long = 9_000L, cooldown: Long = 60_000L, remembered: Int = 256, forced: Int = 3) =
        AiBellNudgePolicy(idleGraceMs = grace, cooldownMs = cooldown, maxRemembered = remembered, maxForceAttempts = forced, clock = { now })

    private fun ask(pending: Set<String> = setOf("a"), inFront: Boolean = true,
                    polling: Boolean = false, typing: Boolean = false, busy: Boolean = false, draft: Boolean = false,
                    input: Boolean = true, bell: Boolean = false, titleKnown: Boolean = true, titleMatches: Boolean = true,
                    readable: Boolean = true, installed: Boolean = true) =
        BellNudgeRequest(
            unackedIds = pending, targetInFront = inFront, titleKnown = titleKnown,
            titleMatches = titleMatches, targetPolling = polling, userTypingElsewhere = typing,
            targetBusy = busy,
            userDraftPresent = draft, inputPresent = input, bellTyped = bell, accessibilityAvailable = readable,
            targetInstalled = installed,
        )

    @Test fun theBellIsTheBellEmoji() {
        assertEquals("🔔", AiBellNudgePolicy.BELL)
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

    @Test fun aBellTypedBeforeAnAcknowledgementIsTakenBack() {
        val p = policy()
        p.decide(ask())
        now += 2_000
        val acked = p.decide(ask(bell = true, pending = emptySet()))
        assertEquals(BellNudgeAction.CANCEL_ACKED, acked.action)
        assertTrue(acked.eraseBell)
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

    @Test fun anOwnersOwnBellDraftIsNeverSentOrErased() {
        val p = policy()
        val ownership = BellOwnership()
        // The owner typed a lone 🔔 into the input: the text equals the bell, but no AppBot write made it ours.
        assertFalse("the text alone is not ownership", ownership.isOurBell("a", AiBellNudgePolicy.BELL))
        val draft = p.decide(ask(draft = true, bell = ownership.isOurBell("a", AiBellNudgePolicy.BELL)))
        assertEquals(BellNudgeAction.SKIP_USER_DRAFT, draft.action)
        assertFalse("an owner's 🔔 is never erased", draft.eraseBell)
        assertTrue("an owner's 🔔 is never sent", draft.targetIds.isEmpty())
        // Even after the grace the same text is still the owner's: the batch being acknowledged erases nothing either.
        now += 9_000
        assertEquals(BellNudgeAction.SKIP_USER_DRAFT, p.decide(ask(draft = true, bell = false)).action)
        val acked = p.decide(ask(pending = emptySet(), draft = true, bell = false))
        assertEquals(BellNudgeAction.CANCEL_ACKED, acked.action)
        assertFalse(acked.eraseBell)
        // Only the bell AppBot wrote and read back is ours: that one waits the grace, then goes out.
        ownership.markWrote("a")
        assertTrue(ownership.isOurBell("a", AiBellNudgePolicy.BELL))
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask(bell = true)).action)
        now += 9_000
        assertEquals(BellNudgeAction.SEND_NOW, p.decide(ask(bell = true)).action)
        // Once the policy forgets the bell (or another recipient's is in question) the same text is a stranger's again.
        ownership.clear("a")
        assertFalse(ownership.isOurBell("a", AiBellNudgePolicy.BELL))
        assertFalse(ownership.isOurBell("b", AiBellNudgePolicy.BELL))
        assertFalse(ownership.isOurBell("a", null))
        assertFalse(ownership.isOurBell("a", "🔔🔔"))
    }

    @Test fun typingElsewhereStopsTheWaitAndKeepsTheBellForTheAppsReturn() {
        val p = policy()
        p.decide(ask())
        now += 2_000
        val stopped = p.decide(ask(inFront = false, typing = true, bell = true))
        assertEquals(BellNudgeAction.SKIP_USER_ACTIVE, stopped.action)
        // Another app is in front: the bell cannot be erased now, so it is remembered.
        assertFalse(stopped.eraseBell)
        assertTrue(p.hasTypedBell())
        now += 100
        val again = p.decide(ask(inFront = true, bell = true))
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, again.action)
        assertEquals(9_000L, again.waitMs)
    }

    @Test fun notInFrontWaitsTheGraceThenForcesOneDirectNudge() {
        val p = policy()
        val wait = p.decide(ask(inFront = false))
        assertEquals(BellNudgeAction.WAIT_FORCE, wait.action)
        assertEquals(9_000L, wait.waitMs)
        assertTrue(wait.targetIds.isEmpty())
        now += 8_999
        assertEquals(1L, p.decide(ask(inFront = false)).waitMs)
        now += 1
        val forced = p.decide(ask(inFront = false))
        assertEquals(BellNudgeAction.FORCE_WAKE, forced.action)
        assertEquals(setOf("a"), forced.targetIds)
    }

    @Test fun theForcedNudgeIsBoundedByCooldownAndMaxAttempts() {
        val p = policy()
        p.decide(ask(inFront = false))
        now += 9_000
        assertEquals(BellNudgeAction.FORCE_WAKE, p.decide(ask(inFront = false)).action)
        // The launch has not brought the app to the front yet: no second launch inside the cooldown.
        assertEquals(BellNudgeAction.SKIP_COOLDOWN, p.decide(ask(inFront = false)).action)
        now += 60_000
        assertEquals(BellNudgeAction.WAIT_FORCE, p.decide(ask(inFront = false)).action)
        now += 9_000
        assertEquals(BellNudgeAction.FORCE_WAKE, p.decide(ask(inFront = false)).action)
        now += 60_000
        assertEquals(BellNudgeAction.WAIT_FORCE, p.decide(ask(inFront = false)).action)
        now += 9_000
        assertEquals(BellNudgeAction.FORCE_WAKE, p.decide(ask(inFront = false)).action)
        // Three forced attempts for one unacknowledged batch: no more, however long it stays unacknowledged.
        now += 120_000
        assertEquals(BellNudgeAction.SKIP_FORCE_LIMIT, p.decide(ask(inFront = false)).action)
    }

    @Test fun theOwnerTypingElsewhereOrAnUnreadableScreenAreNeverForced() {
        val p = policy()
        assertEquals(BellNudgeAction.SKIP_USER_ACTIVE, p.decide(ask(inFront = false, typing = true)).action)
        assertEquals(BellNudgeAction.SKIP_NO_DEVICE, p.decide(ask(inFront = false, readable = false)).action)
        // Neither skip consumed the grace or an attempt: the next readable sighting still waits the grace and can force.
        val wait = p.decide(ask(inFront = false))
        assertEquals(BellNudgeAction.WAIT_FORCE, wait.action)
        now += 9_000
        assertEquals(BellNudgeAction.FORCE_WAKE, p.decide(ask(inFront = false)).action)
    }

    @Test fun aForcedLaunchThatShowedAnotherConversationNeverTakesTheScreenAgain() {
        val p = policy()
        p.decide(ask(inFront = false))
        now += 9_000
        assertEquals(BellNudgeAction.FORCE_WAKE, p.decide(ask(inFront = false)).action)
        // The launched app came to the front on another conversation: nothing is typed and the attempt is noted.
        assertEquals(BellNudgeAction.SKIP_OTHER_CONVERSATION, p.decide(ask(titleMatches = false)).action)
        now += 60_000
        assertEquals(BellNudgeAction.WAIT_FORCE, p.decide(ask(inFront = false)).action)
        now += 9_000
        // The next forced try only notifies: the screen is not taken a second time for this batch.
        assertEquals(BellNudgeAction.FORCE_NOTIFY, p.decide(ask(inFront = false)).action)
    }

    @Test fun anUninstalledAppFailsSafeAndStops() {
        val p = policy()
        assertEquals(BellNudgeAction.SKIP_UNREACHABLE, p.decide(ask(inFront = false, installed = false)).action)
        now += 60_000
        assertEquals(BellNudgeAction.SKIP_FORCE_LIMIT, p.decide(ask(inFront = false)).action)
    }

    @Test fun withoutAKnownConversationTitleTheBellNeverTypesAndForcesOnlyTheAppsOwnNotification() {
        val p = policy()
        val inFront = p.decide(ask(titleKnown = false))
        assertEquals(BellNudgeAction.SKIP_NO_TITLE, inFront.action)
        assertEquals(BellNudgeAction.WAIT_FORCE, p.decide(ask(inFront = false, titleKnown = false)).action)
        now += 9_000
        assertEquals(BellNudgeAction.FORCE_NOTIFY, p.decide(ask(inFront = false, titleKnown = false)).action)
    }

    @Test fun anotherConversationNeverGetsTheBell() {
        val p = policy()
        p.decide(ask())
        now += 1_000
        val other = p.decide(ask(titleMatches = false))
        assertEquals(BellNudgeAction.SKIP_OTHER_CONVERSATION, other.action)
        assertFalse(other.eraseBell)
        assertTrue(p.hasTypedBell())
        now += 1_000
        // Back in the registered conversation: the remembered bell goes on waiting, not a second one typed.
        val back = p.decide(ask(bell = true))
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, back.action)
        assertEquals(9_000L, back.waitMs)
        now += 9_000
        assertEquals(BellNudgeAction.SEND_NOW, p.decide(ask(bell = true)).action)
    }

    @Test fun acknowledgingInAnotherConversationKeepsTheBellForItsReturn() {
        val p = policy()
        p.decide(ask())
        now += 1_000
        // Same app, another conversation open: nothing can be erased here, so the typed bell must stay remembered.
        val other = p.decide(ask(pending = emptySet(), titleMatches = false))
        assertEquals(BellNudgeAction.CANCEL_ACKED, other.action)
        assertFalse(other.eraseBell)
        assertTrue(p.hasTypedBell())
        val back = p.decide(ask(pending = emptySet(), bell = true))
        assertEquals(BellNudgeAction.CANCEL_ACKED, back.action)
        assertTrue(back.eraseBell)
        assertFalse(p.hasTypedBell())
    }

    @Test fun aFailedWriteAndARefusedPressKeepTheBellMemoryHonest() {
        val p = policy()
        // The bell was decided but the write failed: no ghost memory of a bell that is not there.
        p.decide(ask())
        p.clearTypedBell()
        assertFalse(p.hasTypedBell())
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask()).action)
        now += 9_000
        val sent = p.decide(ask(bell = true))
        assertEquals(BellNudgeAction.SEND_NOW, sent.action)
        // The press was refused with our bell still in the input: the memory comes back so it is taken back.
        p.notSent(sent.targetIds)
        p.markBellLeft()
        assertTrue(p.hasTypedBell())
        assertEquals(BellNudgeAction.SKIP_COOLDOWN, p.decide(ask(bell = true)).action)
    }

    @Test fun anInterruptionRestartsTheOffScreenGrace() {
        val p = policy()
        val first = p.decide(ask(inFront = false))
        assertEquals(BellNudgeAction.WAIT_FORCE, first.action)
        now += 4_000
        // The owner starts typing (or the screen locks): the grace starts over afterwards.
        assertEquals(BellNudgeAction.SKIP_USER_ACTIVE, p.decide(ask(inFront = false, typing = true)).action)
        now += 1_000
        assertEquals(BellNudgeAction.WAIT_FORCE, p.decide(ask(inFront = false)).action)
        assertEquals(9_000L, p.decide(ask(inFront = false)).waitMs)
        // The target conversation came to the front meanwhile: the grace starts over from the next off-screen moment.
        assertEquals(BellNudgeAction.SKIP_USER_DRAFT, p.decide(ask(draft = true)).action)
        now += 1_000
        assertEquals(BellNudgeAction.WAIT_FORCE, p.decide(ask(inFront = false)).action)
        assertEquals(9_000L, p.decide(ask(inFront = false)).waitMs)
    }

    @Test fun aBellLeftInAnAppThatWasSwitchedAwayIsTakenBackWhenItReturns() {
        val p = policy()
        p.decide(ask())
        now += 3_000
        // The owner switches to another app; the notice is acknowledged meanwhile: the bell cannot be erased now.
        val gone = p.decide(ask(inFront = false, pending = emptySet(), bell = true))
        assertEquals(BellNudgeAction.CANCEL_ACKED, gone.action)
        assertFalse(gone.eraseBell)
        assertTrue(p.hasTypedBell())
        // The app comes back to the front: now the bell is taken back.
        val back = p.decide(ask(inFront = true, pending = emptySet(), bell = true))
        assertEquals(BellNudgeAction.CANCEL_ACKED, back.action)
        assertTrue(back.eraseBell)
        assertFalse(p.hasTypedBell())
    }

    @Test fun anAnsweringTargetAPollingTargetAndNoInputAreLeftAlone() {
        val p = policy()
        assertEquals(BellNudgeAction.SKIP_TARGET_BUSY, p.decide(ask(busy = true)).action)
        assertEquals(BellNudgeAction.SKIP_TARGET_POLLING, p.decide(ask(polling = true)).action)
        assertEquals(BellNudgeAction.SKIP_NO_INPUT, p.decide(ask(input = false)).action)
    }

    @Test fun aPollingTargetThatStopsPollingIsNudgedAgain() {
        val p = policy()
        assertEquals(BellNudgeAction.SKIP_TARGET_POLLING, p.decide(ask(polling = true)).action)
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, p.decide(ask()).action)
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

    @Test fun twoRecipientsNeverShareAWaitOrACooldown() {
        val policies = AiBellNudgePolicies(idleGraceMs = 9_000L, cooldownMs = 60_000L, clock = { now })
        val a = policies.forRecipient("a")
        val b = policies.forRecipient("b")
        // a typed its bell and waits; b is free to type and send its own.
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, a.decide(ask()).action)
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, b.decide(ask()).action)
        now += 9_000
        assertEquals(BellNudgeAction.SEND_NOW, a.decide(ask(bell = true)).action)
        // a is in its cooldown and its bell is gone; b still waits with its own bell and sends.
        assertEquals(BellNudgeAction.SKIP_COOLDOWN, a.decide(ask(pending = setOf("new"))).action)
        assertEquals(BellNudgeAction.SEND_NOW, b.decide(ask(bell = true)).action)
        // A stop of b does not clear a's cooldown either.
        b.forget()
        now += 1_000
        assertEquals(BellNudgeAction.SKIP_COOLDOWN, a.decide(ask(pending = setOf("new"))).action)
        // Only a recipient with a typed bell is listed.
        assertEquals(BellNudgeAction.TYPE_AND_WAIT, policies.forRecipient("c").decide(ask()).action)
        assertEquals(listOf("c"), policies.typedRecipients())
    }
}

/**
 * The bell nudge has no switch and no per-app block list: it is always active, and only the app_settings / settings UI
 * entries and the bell-nudge-only financial-app refusal are gone (the WKADB browser's own looksFinancial boundary stays).
 */
class AiBellNudgeNoSwitchNoAppBlockTest {
    private fun src(path: String) = java.io.File("src/main/java/kr/kivilab/appbot/$path").readText()

    @Test fun appSettingsExposeNoBellNudgeSwitch() {
        val appSettings = src("AppSettingsTools.kt")
        for (banned in listOf("ai_bell_nudge", "AiBellNudge", "aiBellNudge", "AiBellNudgeSwitchPolicy"))
            assertFalse("app_settings still names $banned", banned in appSettings)
        // The 24-hour pairing skills-lock receipt switch (owner-only) is a different boundary and stays intact.
        assertTrue("skills_lock_pairing" in appSettings && "SkillsLockPairingPolicy.ownerSwitchJson" in appSettings)
    }

    @Test fun theOwnerSwitchCardAndItsSettingsEntryAreGone() {
        assertFalse("the bell nudge settings card is still there",
            java.io.File("src/main/java/kr/kivilab/appbot/ui/AiBellNudgeCard.kt").exists())
        assertFalse("settings screen still shows the bell nudge card", "AiBellNudgeCard" in src("ui/SettingsScreen.kt"))
        val strings = java.io.File("src/main/res/values/strings.xml").readText()
        assertFalse("bell nudge switch strings are still there", "settings_ai_bell_nudge" in strings)
    }

    @Test fun theBellNudgeHasNoSwitchAndNoPerAppBlockList() {
        for (path in listOf("AiBellNudge.kt", "AiBellNudgePolicy.kt")) {
            val code = src(path)
            for (banned in listOf("AiBellNudgeSwitchPolicy", "owner_only", "ownerSwitch", "ai_bell_nudge", "KEY_ENABLED",
                "isEnabled(", "setEnabled(", "BellNudgeAction.DISABLED", "SKIP_SENSITIVE_APP", "sensitiveAppInFront", "looksFinancial"))
                assertFalse("$path still carries $banned", banned in code)
        }
        // The WKADB browser's own finance-app boundary is not the bell nudge's and is untouched.
        assertTrue("fun looksFinancial(" in src("WkadbPolicy.kt"))
    }

    @Test fun thePhoneWiresTheBellNudgeAsTheOneNoticeWakeWithNoSwitch() {
        val tools = src("AiNotificationTools.kt")
        assertEquals("a notice and a queued ai_send both go straight to the bell nudge", 2,
            Regex("AiBellNudge\\.onNotice\\(app\\(\\), target\\)").findAll(tools).count())
        assertFalse("the bell nudge wake is still gated by a switch", "AiBellNudge.isEnabled" in tools)
        assertFalse("the plain notice wake is still wired next to the bell", "NoticeWaker.offer" in tools)
    }

    @Test fun theBellInTheInputIsOursOnlyAfterAppBotsOwnWriteWasReadBack() {
        val nudge = src("AiBellNudge.kt")
        // Ownership gates sending and erasing: bare text equality is never enough (the owner may type a 🔔 draft).
        assertTrue("the request's bellTyped comes from BellOwnership", "bellOwned.isOurBell(recipientId, input?.text)" in nudge)
        assertFalse("text-only bell detection is back", "input != null && input.text == AiBellNudgePolicy.BELL" in nudge)
        // Ownership is marked only after the write was read back, and never before.
        assertTrue("the bell is marked ours only after dev.write + bellInInput",
            "dev.write(box, \"\", AiBellNudgePolicy.BELL) && bellInInput(dev, app, title)" in nudge)
        assertEquals("marked after the TYPE_AND_WAIT write and after press's own write", 2,
            Regex("bellOwned\\.markWrote\\(recipientId\\)").findAll(nudge).count())
        assertTrue("press reports its own write back", "onTyped()" in nudge)
        assertTrue("a refused press only keeps a bell we own", "bellOwned.holds(recipientId) && bellInInput(dev, app, title)" in nudge)
    }
}

/** The mailbox side of the bell nudge: which notice ids are still unacknowledged for a seat. */
class AiBellNudgeMailboxTest {
    private var now = 0L

    @Test fun onlyUnacknowledgedNoticesOfThatSeatCount() {
        val box = AiMailbox { now }
        box.seen("pair-1", "Duet")
        // A device notice of the followed session: target = pairing, receiverSession = the raw MCP session.
        val notice = box.notice("pair-1", "local-s1", "sector_answer", "answer").id!!
        // A message queued for the subscription seat (journal id) of another session.
        box.register("pair-1", "local-s2", "Duet · other")
        val other = box.send(null, box.peers().first { it.name.contains("other") }.id, "hi", "req-1", null).id!!
        // Pairing level: every undelivered entry of the pairing counts.
        assertEquals(setOf(notice, other), box.unackedIds("pair-1").toSet())
        // Seat level: the followed session (raw session local-s1, journal seat local-s1 here) counts its notice and
        // the pairing-level entry, never the message addressed to the other seat.
        assertEquals(listOf(notice), box.unackedIds("pair-1", "local-s1", "local-s1"))        // The other seat counts only its own message.
        assertEquals(listOf(other), box.unackedIds("pair-1", "local-s2", null))
        // Another pairing sees neither.
        assertTrue(box.unackedIds("pair-2").isEmpty())
        // Acknowledged: nothing left to nudge for that seat.
        box.receive("pair-1", "local-s1", "Duet", 0)
        assertEquals("delivered", box.ack("pair-1", notice, "local-s1", "local-s1").state)
        assertTrue(box.unackedIds("pair-1", "local-s1", "local-s1").isEmpty())
    }

    @Test fun aNoticeOfAnotherPairingIsNotCounted() {
        val box = AiMailbox { now }
        val one = box.notice("pair-1", null, "sector_answer", "for one").id!!
        val other = box.notice("pair-2", null, "sector_answer", "for another").id!!
        assertEquals(listOf(one), box.unackedIds("pair-1"))
        assertEquals(listOf(other), box.unackedIds("pair-2"))
        // A notice with no receiver session is visible to every seat of its pairing.
        assertEquals(listOf(one), box.unackedIds("pair-1", "local-s9", "raw-s9"))
    }
}
