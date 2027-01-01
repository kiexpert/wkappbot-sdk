package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Pure JVM tests for the home activity cards: order, ties, the journalId single seat, safe labels and the reorder debounce. */
class ActivityCardCoreTest {
    @Before fun clearRecorder() = ActivityRecorder.reset()

    private fun card(key: String, at: Long, state: String = "완료") =
        ActivityCardCore.Card(key, ActivityCardCore.Kind.FEATURE, "t", state, at)

    @Test fun cardsSortByLastUseNewestFirstWithKeyTieBreak() {
        val cards = ActivityCardCore.build(
            slots = listOf(
                ActivityCardCore.Slot(2, "naver.com", TabStatus.DONE, 300),
                ActivityCardCore.Slot(1, "SDK", TabStatus.LOADING, 100),
            ),
            features = listOf(ActivityCardCore.Feature("dictation", "속삭속기", "완료", 200)),
            sessions = listOf(
                ActivityCardCore.Session("journal-a", "agy", "running", 3, 300),
                ActivityCardCore.Session("journal-b", "codex", "idle", 1, 300),
            ),
        )
        // 300 ties resolve by the stable key: session:journal-a < session:journal-b < slot:2.
        assertEquals(listOf("session:journal-a", "session:journal-b", "slot:2", "feature:dictation", "slot:1"),
            cards.map { it.key })
        assertEquals(listOf(300L, 300L, 300L, 200L, 100L), cards.map { it.lastUsedAt })
    }

    @Test fun equalTimesAreDeterministicWhateverTheInputOrder() {
        val slots = listOf(ActivityCardCore.Slot(3, "c.com", TabStatus.DONE, 50), ActivityCardCore.Slot(2, "b.com", TabStatus.DONE, 50))
        val features = listOf(ActivityCardCore.Feature("wkadb", "wkadb", "완료", 50), ActivityCardCore.Feature("browser", "브라우저", "완료", 50))
        val one = ActivityCardCore.build(slots, features, emptyList()).map { it.key }
        val two = ActivityCardCore.build(slots.reversed(), features.reversed(), emptyList()).map { it.key }
        assertEquals(listOf("feature:browser", "feature:wkadb", "slot:2", "slot:3"), one)
        assertEquals(one, two)
    }

    @Test fun oneSeatPerJournalIdCollapsesGhostDuplicates() {
        val cards = ActivityCardCore.build(emptyList(), emptyList(), listOf(
            ActivityCardCore.Session("j1", "agy", "idle", 2, 100),
            ActivityCardCore.Session("j1", "agy", "running", 9, 500),
            ActivityCardCore.Session("j1", "agy", "running", 9, 500),
        ))
        assertEquals(1, cards.size)
        assertEquals("session:j1", cards[0].key)
        assertEquals("실행 중", cards[0].state)
        assertEquals("도구 9회", cards[0].detail)
        assertEquals(500L, cards[0].lastUsedAt)
    }

    @Test fun oneSeatPerFeatureKeepsTheNewestCall() {
        val cards = ActivityCardCore.build(emptyList(), listOf(
            ActivityCardCore.Feature("browser", "브라우저(옛)", "오류", 100),
            ActivityCardCore.Feature("browser", "브라우저", "완료", 400),
        ), emptyList())
        assertEquals(1, cards.size)
        assertEquals("feature:browser", cards[0].key)
        assertEquals("브라우저", cards[0].title)
        assertEquals("완료", cards[0].state)
        assertEquals(400L, cards[0].lastUsedAt)
    }

    @Test fun slotCardsCarryTheirSlotStatusAndTapTarget() {
        val cards = ActivityCardCore.build(listOf(
            ActivityCardCore.Slot(1, "SDK", TabStatus.LOADING, 30),
            ActivityCardCore.Slot(4, "mail.naver.com", TabStatus.LOGIN, 20),
            ActivityCardCore.Slot(5, "data page", TabStatus.HELD, 10),
        ), emptyList(), emptyList())
        assertEquals(listOf(1, 4, 5), cards.map { it.slot })
        assertEquals(listOf("로딩 중", "로그인 필요", "사용자 조작 중"), cards.map { it.state })
        assertEquals("브라우저 4 · mail.naver.com", cards[1].title)
        // A feature or session card has no slot to open.
        val others = ActivityCardCore.build(emptyList(), listOf(ActivityCardCore.Feature("wkadb", "wkadb", "완료", 1)), emptyList())
        assertNull(others[0].slot)
    }

    @Test fun onlyBrowserSlotCardsAreButtons() {
        val cards = ActivityCardCore.build(
            slots = listOf(ActivityCardCore.Slot(3, "naver.com", TabStatus.DONE, 30)),
            features = listOf(ActivityCardCore.Feature("dictation", "속삭속기", "완료", 20)),
            sessions = listOf(ActivityCardCore.Session("j1", "agy", "recent", 1, 10)),
        )
        val byKind = cards.associateBy { it.kind }
        // Only a browser tab card has a tap target; a feature card and an AI session card are not buttons.
        assertEquals(3, ActivityCardCore.tapSlot(byKind.getValue(ActivityCardCore.Kind.SLOT)))
        assertNull(ActivityCardCore.tapSlot(byKind.getValue(ActivityCardCore.Kind.FEATURE)))
        assertNull(ActivityCardCore.tapSlot(byKind.getValue(ActivityCardCore.Kind.AI_SESSION)))
        // A card that is not a slot card (or carries an impossible slot) stays untappable whatever its field says.
        assertNull(ActivityCardCore.tapSlot(ActivityCardCore.Card("feature:x", ActivityCardCore.Kind.FEATURE, "t", "완료", 1, slot = 3)))
        assertNull(ActivityCardCore.tapSlot(ActivityCardCore.Card("session:x", ActivityCardCore.Kind.AI_SESSION, "t", "유휴", 1, slot = 2)))
        assertNull(ActivityCardCore.tapSlot(ActivityCardCore.Card("slot:12", ActivityCardCore.Kind.SLOT, "t", "완료", 1, slot = 12)))
        assertNull(ActivityCardCore.tapSlot(ActivityCardCore.Card("slot:0", ActivityCardCore.Kind.SLOT, "t", "완료", 1, slot = 0)))
    }

    @Test fun invalidSlotsAndBlankIdsAreDropped() {
        val cards = ActivityCardCore.build(
            slots = listOf(ActivityCardCore.Slot(0, "x", TabStatus.DONE, 9), ActivityCardCore.Slot(10, "y", TabStatus.DONE, 9),
                ActivityCardCore.Slot(2, "", TabStatus.DONE, 1)),
            features = listOf(ActivityCardCore.Feature("  ", "x", "완료", 9)),
            sessions = listOf(ActivityCardCore.Session(" ", "x", "idle", 1, 9)),
        )
        assertEquals(listOf("slot:2"), cards.map { it.key })
        assertEquals("브라우저 2 · 페이지", cards[0].title)
    }

    @Test fun theListIsCappedAtTheLimit() {
        val slots = (1..9).map { ActivityCardCore.Slot(it, "h$it.com", TabStatus.DONE, it.toLong()) }
        val features = (1..5).map { ActivityCardCore.Feature("f$it", "f$it", "완료", it.toLong()) }
        assertEquals(ActivityCardCore.MAX_CARDS, ActivityCardCore.build(slots, features, emptyList()).size)
        assertEquals(3, ActivityCardCore.build(slots, features, emptyList(), limit = 3).size)
    }

    @Test fun noPasswordQueryOrTokenEverReachesACard() {
        val sanitized = ActivityCardCore.sanitize("https://user:secretpass@example.com/path?token=abc123&q=mail")
        assertFalse(sanitized, sanitized.contains("secretpass"))
        assertFalse(sanitized, sanitized.contains("abc123"))
        assertFalse(sanitized, sanitized.contains("token="))
        assertFalse(sanitized, sanitized.contains("?"))

        val dirty = "password=hunter2 token=tok_999 https://a:b@site.com/x?sig=zzz\n본문"
        val cards = ActivityCardCore.build(
            slots = listOf(ActivityCardCore.Slot(2, dirty, TabStatus.DONE, 1)),
            features = listOf(ActivityCardCore.Feature("browser", dirty, dirty, 2)),
            sessions = listOf(ActivityCardCore.Session("j-secret-token-123", dirty, "running", 1, 3)),
        )
        val text = cards.joinToString("|") { listOf(it.key, it.title, it.state, it.detail).joinToString(" ") }
        for (secret in listOf("hunter2", "tok_999", "sig=zzz", "a:b@", "?sig")) {
            assertFalse("$secret leaked in $text", text.contains(secret))
        }
        // One line only: a newline never survives into a card.
        assertFalse(text.contains("\n"))
    }

    @Test fun fragmentsBareTokensAndZeroWidthSecretsAreErased() {
        val frag = ActivityCardCore.sanitize("https://cb.example/#access_token=SECRET123&x=1")
        assertFalse(frag, frag.contains("SECRET123"))
        assertFalse(frag, frag.contains("#"))
        val bare = ActivityCardCore.sanitize("ghp_ABCDEF123456 sk-proj123456 AIzaSyABC123456 eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig")
        for (secret in listOf("ghp_ABCDEF123456", "sk-proj123456", "AIzaSyABC123456", "eyJhbGciOiJIUzI1NiJ9")) {
            assertFalse(secret, bare.contains(secret))
        }
        // A zero-width character cannot split a keyword past the masking pattern.
        val zw = ActivityCardCore.sanitize("pass\u200Bword=hunter2")
        assertFalse(zw, zw.contains("hunter2"))
    }

    @Test fun sanitizeIsOneLineAndCapped() {
        val s = ActivityCardCore.sanitize("  hello\t\nworld  ", max = 8)
        assertEquals("hello wo", s)
        assertEquals(ActivityCardCore.MAX_LABEL_CHARS, ActivityCardCore.sanitize("x".repeat(200)).length)
        assertEquals("", ActivityCardCore.sanitize(null))
    }

    @Test fun toolFamiliesMapToFeatureCards() {
        assertEquals("dictation", ActivityCardCore.featureOf("dictation_status"))
        assertEquals("dictation", ActivityCardCore.featureOf("wkappbot_cli", listOf("dictation", "status")))
        assertEquals("browser_lens", ActivityCardCore.featureOf("browser_lens"))
        assertEquals("wkhippo", ActivityCardCore.featureOf("wkhippo_read"))
        assertEquals("wkadb", ActivityCardCore.featureOf("wkadb_create"))
        assertEquals("browser", ActivityCardCore.featureOf("browser_open"))
        assertEquals("browser", ActivityCardCore.featureOf("wkappbot_cli", listOf("cdp", "open")))
        assertEquals("github", ActivityCardCore.featureOf("github_pr_list"))
        assertEquals("github", ActivityCardCore.featureOf("wkappbot_cli", listOf("exec", "gh", "pr", "list")))
        assertEquals("a11y", ActivityCardCore.featureOf("a11y_click"))
        assertNull(ActivityCardCore.featureOf("core_status"))
        assertNull(ActivityCardCore.featureOf("wkappbot_cli", listOf("skill", "search", "x")))
    }

    @Test fun onlyAKeyOrderChangeCountsAsAReorder() {
        val a = card("a", 10)
        val b = card("b", 20)
        assertFalse(ActivityCardCore.reorderNeeded(listOf(b, a), listOf(card("b", 20, "오류"), a)))
        assertTrue(ActivityCardCore.reorderNeeded(listOf(b, a), listOf(a, b)))
    }

    @Test fun orderGateWaitsForAnOrderToStayStable() {
        val gate = ActivityCardCore.OrderGate(300L)
        val a = card("a", 10)
        val b = card("b", 20)
        assertEquals(emptyList<ActivityCardCore.Card>(), gate.submit(0, listOf(b, a)))
        assertEquals(300L, gate.pendingMs(0))
        assertEquals(emptyList<ActivityCardCore.Card>(), gate.submit(150, listOf(b, a)))
        assertEquals(listOf(b, a), gate.submit(300, listOf(b, a)))
        assertEquals(0L, gate.pendingMs(300))
    }

    @Test fun aBurstOfChangingOrdersNeverShowsUntilOneStays() {
        val gate = ActivityCardCore.OrderGate(300L)
        val a = card("a", 10)
        val b = card("b", 20)
        val c = card("c", 30)
        gate.submit(0, listOf(b, a))
        gate.submit(100, listOf(c, b, a))
        assertEquals(emptyList<ActivityCardCore.Card>(), gate.submit(250, listOf(b, a)))
        assertEquals(listOf(b, a), gate.submit(550, listOf(b, a)))
    }

    @Test fun aBadgeOrTextRefreshAppliesWithoutReordering() {
        val gate = ActivityCardCore.OrderGate(300L)
        val a = card("a", 10)
        val b = card("b", 20)
        gate.submit(0, listOf(b, a))
        assertEquals(listOf(b, a), gate.submit(300, listOf(b, a)))
        val updated = card("b", 20, state = "오류")
        assertEquals(listOf(updated, a), gate.submit(310, listOf(updated, a)))
        assertEquals(0L, gate.pendingMs(310))
    }

    @Test fun recorderTracksSessionStatesAndFeatures() {
        ActivityRecorder.noteSession("j1", "Claude", at = 1_000)
        var s = ActivityRecorder.sessions(1_500)
        assertEquals(1, s.size)
        assertEquals("queued", s[0].state)
        assertEquals(0, s[0].toolCount)

        // A call that is still running reads running the whole time it runs -- not only after it ends.
        val dictation = ActivityRecorder.beginToolCall("j1", "Claude", "dictation_status", at = 2_000)
        s = ActivityRecorder.sessions(2_000 + 3 * 60_000) // three minutes later, still in flight
        assertEquals("running", s[0].state)
        assertEquals(0, s[0].toolCount)
        assertEquals("실행 중", ActivityRecorder.features(2_000 + 3 * 60_000).single().state)

        // Ending the call lowers the count: the card is "방금 사용" for 60 s and then idle, never "실행 중".
        val end = 2_000L + 180_000L
        dictation.end(at = end)
        s = ActivityRecorder.sessions(end + ActivityRecorder.RECENT_MS)
        assertEquals("recent", s[0].state)
        assertEquals("방금 사용", ActivityCardCore.sessionStateText(s[0].state))
        assertEquals(1, s[0].toolCount)
        assertEquals("dictation", ActivityRecorder.features(end).single().feature)
        assertEquals("완료", ActivityRecorder.features(end).single().state)
        assertEquals("idle", ActivityRecorder.sessions(end + ActivityRecorder.RECENT_MS + 1)[0].state)

        // A call that ends with an error lowers the count too and marks the feature 오류.
        val click = ActivityRecorder.beginToolCall("j1", "Claude", "a11y_click", at = 400_000)
        assertEquals("running", ActivityRecorder.sessions(400_000)[0].state)
        assertEquals("실행 중", ActivityRecorder.features(400_000).first { it.feature == "a11y" }.state)
        click.end(ok = false, at = 401_000)
        s = ActivityRecorder.sessions(401_000)
        assertEquals("recent", s[0].state)
        assertEquals(2, s[0].toolCount)
        assertEquals("오류", ActivityRecorder.features(401_000).first { it.feature == "a11y" }.state)

        // One seat per journal id: another call of the same session never makes a second seat.
        ActivityRecorder.beginToolCall("j1", "Claude", "browser_open", at = 402_000).end(at = 403_000)
        assertEquals(1, ActivityRecorder.sessions(403_000).size)
        // A call without a verified session still records its feature, but creates no session seat.
        ActivityRecorder.beginToolCall(null, null, "wkadb_create", at = 404_000).end(at = 405_000)
        assertEquals(1, ActivityRecorder.sessions(405_000).size)
        assertTrue(ActivityRecorder.features(405_000).any { it.feature == "wkadb" })
        // A seat unused for more than a day drops off the cards.
        assertTrue(ActivityRecorder.sessions(405_000 + ActivityRecorder.STALE_MS + 1).isEmpty())
        assertTrue(ActivityRecorder.features(405_000 + ActivityRecorder.STALE_MS + 1).isEmpty())
    }

    @Test fun twoCallsInFlightKeepTheCardRunningUntilBothEnd() {
        ActivityRecorder.noteSession("j9", "agy", at = 1)
        val first = ActivityRecorder.beginToolCall("j9", "agy", "browser_open", at = 10)
        val second = ActivityRecorder.beginToolCall("j9", "agy", "browser_open", at = 20)
        assertEquals("running", ActivityRecorder.sessions(20).single().state)
        first.end(at = 30)
        // One call is still in flight, so the card stays 실행 중.
        assertEquals("running", ActivityRecorder.sessions(30).single().state)
        assertEquals("실행 중", ActivityRecorder.features(30).single().state)
        // Call.end is one-shot: a second end of the same call cannot lower the other call's count.
        first.end(at = 35)
        assertEquals("running", ActivityRecorder.sessions(35).single().state)
        second.end(at = 40)
        assertEquals("recent", ActivityRecorder.sessions(40).single().state)
        assertEquals("완료", ActivityRecorder.features(40).single().state)
        assertEquals(2, ActivityRecorder.sessions(40).single().toolCount)
    }

    @Test fun anEndWithoutABeginNeverDrivesTheCountBelowZero() {
        ActivityRecorder.Call("jx", "agy", "wkadb_create", emptyList()).end(at = 100)
        ActivityRecorder.Call("jx", "agy", "wkadb_create", emptyList()).end(at = 200)
        val s = ActivityRecorder.sessions(200).single()
        assertEquals("recent", s.state)
        assertEquals(2, s.toolCount)
        assertEquals("완료", ActivityRecorder.features(200).single().state)
        // Unmatched ends never leave a "running" state behind.
        assertEquals("idle", ActivityRecorder.sessions(200 + ActivityRecorder.RECENT_MS + 1).single().state)
    }

    @Test fun recorderLabelsAreSanitized() {
        ActivityRecorder.noteSession("j2", "client password=topsecret", at = 10)
        val label = ActivityRecorder.sessions(10).single().label
        assertFalse(label, label.contains("topsecret"))
    }
}
