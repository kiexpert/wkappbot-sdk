package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Pure JVM tests for the home activity feed: order, ties, (client, session) grouping, safe labels, the reorder debounce and the recorder. */
class ActivityCardCoreTest {
    @Before fun clearRecorder() = ActivityRecorder.reset()

    private fun card(key: String, at: Long, state: String = "완료") =
        ActivityCardCore.Card(key, ActivityCardCore.Kind.FEATURE, "t", state, at)

    private fun session(client: String, id: String, lastUsedAt: Long = 100, toolCount: Int = 1,
                        label: String = client, state: String = "idle", lastTool: String = "", scope: String = "") =
        ActivityCardCore.Session(scope, client, id, label, state, toolCount, lastUsedAt, lastTool)

    @Test fun cardsSortByLastUseNewestFirstWithKeyTieBreak() {
        val cards = ActivityCardCore.build(
            slots = listOf(
                ActivityCardCore.Slot(2, "naver.com", TabStatus.DONE, 300),
                ActivityCardCore.Slot(1, "SDK", TabStatus.LOADING, 100),
            ),
            features = listOf(ActivityCardCore.Feature("dictation", "속삭속기", "완료", 200)),
            sessions = listOf(
                session("claude", "app-a", 300, 3, label = "claude-code", state = "running"),
                session("codex", "chat-b", 300, 1, label = "codex", state = "idle"),
            ),
        )
        // 300 ties resolve by the stable key: session:claude:app-a < session:codex:chat-b < tab:2.
        assertEquals(listOf("session:claude:app-a", "session:codex:chat-b", "tab:2", "feature:dictation", "tab:1"),
            cards.map { it.key })
        assertEquals(listOf(300L, 300L, 300L, 200L, 100L), cards.map { it.lastUsedAt })
    }

    @Test fun equalTimesAreDeterministicWhateverTheInputOrder() {
        val slots = listOf(ActivityCardCore.Slot(3, "c.com", TabStatus.DONE, 50), ActivityCardCore.Slot(2, "b.com", TabStatus.DONE, 50))
        val features = listOf(ActivityCardCore.Feature("wkadb", "wkadb", "완료", 50), ActivityCardCore.Feature("browser", "브라우저", "완료", 50))
        val one = ActivityCardCore.build(slots, features, emptyList()).map { it.key }
        val two = ActivityCardCore.build(slots.reversed(), features.reversed(), emptyList()).map { it.key }
        assertEquals(listOf("feature:browser", "feature:wkadb", "tab:2", "tab:3"), one)
        assertEquals(one, two)
    }

    @Test fun oneSeatPerClientAndSessionCollapsesGhostDuplicates() {
        val cards = ActivityCardCore.build(emptyList(), emptyList(), listOf(
            session("claude", "s1", 100, 2, label = "claude-code", state = "idle"),
            session("claude", "s1", 500, 9, label = "claude-code", state = "running"),
            session("claude", "s1", 500, 9, label = "claude-code", state = "running"),
        ))
        assertEquals(1, cards.size)
        assertEquals("session:claude:s1", cards[0].key)
        assertEquals("실행 중", cards[0].state)
        assertEquals("도구 9회", cards[0].detail)
        assertEquals(500L, cards[0].lastUsedAt)
        // The same session id under another client is another session, never merged.
        val two = ActivityCardCore.build(emptyList(), emptyList(), listOf(
            session("claude", "s1", 100), session("codex", "s1", 100),
        ))
        assertEquals(listOf("session:claude:s1", "session:codex:s1"), two.map { it.key })
    }

    @Test fun anEmptyOrphanSessionIsNeverACard() {
        val cards = ActivityCardCore.build(emptyList(), emptyList(), listOf(
            session("claude", "fresh", 900, 0, label = "claude-code", state = "queued"),   // initialize only, no call
            session("claude", "running", 800, 0, label = "claude-code", state = "running"), // first call in flight
            session("claude", "used", 700, 2, label = "claude-code", state = "idle"),
        ))
        assertEquals(listOf("session:claude:running", "session:claude:used"), cards.map { it.key })
        // A blank session id can never be a card either.
        assertEquals(emptyList<ActivityCardCore.Card>(), ActivityCardCore.build(emptyList(), emptyList(),
            listOf(session("claude", "  ", 900, 3))))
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

    @Test fun slotCardsCarryTheirSlotStatusAndTabKey() {
        val cards = ActivityCardCore.build(listOf(
            ActivityCardCore.Slot(1, "SDK", TabStatus.LOADING, 30),
            ActivityCardCore.Slot(4, "mail.naver.com", TabStatus.LOGIN, 20),
            ActivityCardCore.Slot(5, "data page", TabStatus.HELD, 10),
        ), emptyList(), emptyList())
        assertEquals(listOf("tab:1", "tab:4", "tab:5"), cards.map { it.key })
        assertEquals(listOf(1, 4, 5), cards.map { it.slot })
        assertEquals(listOf("로딩 중", "로그인 필요", "사용자 조작 중"), cards.map { it.state })
        assertEquals("브라우저 4 · mail.naver.com", cards[1].title)
        // A feature or session card has no slot to open.
        val others = ActivityCardCore.build(emptyList(), listOf(ActivityCardCore.Feature("wkadb", "wkadb", "완료", 1)), emptyList())
        assertNull(others[0].slot)
    }

    @Test fun fullscreenTargetIsTheSlotOrTheSessionNeverAFeature() {
        val cards = ActivityCardCore.build(
            slots = listOf(ActivityCardCore.Slot(3, "naver.com", TabStatus.DONE, 30)),
            features = listOf(ActivityCardCore.Feature("dictation", "속삭속기", "완료", 20)),
            sessions = listOf(session("claude", "s1", 10)),
        )
        val byKind = cards.associateBy { it.kind }
        assertEquals(ActivityCardCore.FullscreenTarget.Slot(3),
            ActivityCardCore.fullscreenTarget(byKind.getValue(ActivityCardCore.Kind.SLOT)))
        assertEquals(ActivityCardCore.FullscreenTarget.Session("session:claude:s1"),
            ActivityCardCore.fullscreenTarget(byKind.getValue(ActivityCardCore.Kind.AI_SESSION)))
        assertNull(ActivityCardCore.fullscreenTarget(byKind.getValue(ActivityCardCore.Kind.FEATURE)))
        // An impossible slot stays untappable whatever its field says.
        assertNull(ActivityCardCore.fullscreenTarget(ActivityCardCore.Card("tab:12", ActivityCardCore.Kind.SLOT, "t", "완료", 1, slot = 12)))
        assertNull(ActivityCardCore.fullscreenTarget(ActivityCardCore.Card("tab:0", ActivityCardCore.Kind.SLOT, "t", "완료", 1, slot = 0)))
    }

    @Test fun invalidSlotsAndBlankIdsAreDropped() {
        val cards = ActivityCardCore.build(
            slots = listOf(ActivityCardCore.Slot(0, "x", TabStatus.DONE, 9), ActivityCardCore.Slot(10, "y", TabStatus.DONE, 9),
                ActivityCardCore.Slot(2, "", TabStatus.DONE, 1)),
            features = listOf(ActivityCardCore.Feature("  ", "x", "완료", 9)),
            sessions = listOf(session("claude", " ", 9, 1, label = "x")),
        )
        assertEquals(listOf("tab:2"), cards.map { it.key })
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
            sessions = listOf(ActivityCardCore.Session("", "claude", "j-secret-token-123", dirty, "running", 1, 3)),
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

    @Test fun toolFamiliesMapToFeatureCardsAndToolLabels() {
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
        // The recent-call summary is a short family label, never arguments.
        assertEquals("브라우저", ActivityCardCore.toolLabel("browser_snapshot"))
        assertEquals("core_status", ActivityCardCore.toolLabel("core_status"))
        assertFalse(ActivityCardCore.toolLabel("browser_open", listOf("https://x?token=SECRET")).contains("SECRET"))
    }

    @Test fun sessionTitleShowsLabelAndShortSessionTailAndDetailShowsCountAndRecentCall() {
        val cards = ActivityCardCore.build(emptyList(), emptyList(), listOf(
            session("claude", "abcd1234-ef56", 1000, 3, label = "claude-code", state = "recent", lastTool = "브라우저"),
        ))
        assertEquals("claude-code · ef56", cards[0].title)
        assertEquals("방금 사용", cards[0].state)
        assertEquals("도구 3회 · 최근 브라우저", cards[0].detail)
        assertEquals(ActivityCardCore.sessionKey("claude", "abcd1234-ef56"), cards[0].key)
        // The key encodes opaque parts losslessly (percent-encoding), so different punctuation never collides.
        assertEquals("session:a%3Ab:c%3Ad", ActivityCardCore.sessionKey("a:b", "c:d"))
        assertTrue(ActivityCardCore.sessionKey("p", "claude", "a:b") != ActivityCardCore.sessionKey("p", "claude", "a/b"))
        assertTrue(ActivityCardCore.sessionKey("p", "claude", "a%b") != ActivityCardCore.sessionKey("p", "claude", "a%25b"))
        assertEquals("", ActivityCardCore.clockText(0))
        assertTrue(ActivityCardCore.clockText(1_700_000_000_000).matches(Regex("\\d\\d:\\d\\d")))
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
        ActivityRecorder.noteSession("", "claude", "j1", "Claude", at = 1_000)
        // An initialize-only connection is remembered but is not a card yet (no orphan/empty cards).
        assertTrue(ActivityRecorder.sessions(1_500).isEmpty())

        // A call that is still running reads running the whole time it runs -- not only after it ends.
        val dictation = ActivityRecorder.beginToolCall("", "claude", "j1", "Claude", "dictation_status", at = 2_000)
        var s = ActivityRecorder.sessions(2_000 + 3 * 60_000) // three minutes later, still in flight
        assertEquals(1, s.size)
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
        assertEquals("속삭속기", s[0].lastTool)
        assertEquals("dictation", ActivityRecorder.features(end).single().feature)
        assertEquals("완료", ActivityRecorder.features(end).single().state)
        assertEquals("idle", ActivityRecorder.sessions(end + ActivityRecorder.RECENT_MS + 1)[0].state)

        // A call that ends with an error lowers the count too and marks the feature 오류.
        val click = ActivityRecorder.beginToolCall("", "claude", "j1", "Claude", "a11y_click", at = 400_000)
        assertEquals("running", ActivityRecorder.sessions(400_000)[0].state)
        assertEquals("실행 중", ActivityRecorder.features(400_000).first { it.feature == "a11y" }.state)
        click.end(ok = false, at = 401_000)
        s = ActivityRecorder.sessions(401_000)
        assertEquals("recent", s[0].state)
        assertEquals(2, s[0].toolCount)
        assertEquals("화면 조작", s[0].lastTool)
        assertEquals("오류", ActivityRecorder.features(401_000).first { it.feature == "a11y" }.state)

        // One seat per (client, session id): another call of the same session never makes a second seat.
        ActivityRecorder.beginToolCall("", "claude", "j1", "Claude", "browser_open", at = 402_000).end(at = 403_000)
        assertEquals(1, ActivityRecorder.sessions(403_000).size)
        // A call without a verified session still records its feature, but creates no session seat.
        ActivityRecorder.beginToolCall(null, null, null, null, "wkadb_create", at = 404_000).end(at = 405_000)
        assertEquals(1, ActivityRecorder.sessions(405_000).size)
        assertTrue(ActivityRecorder.features(405_000).any { it.feature == "wkadb" })
        // A seat unused for more than a day drops off the cards.
        assertTrue(ActivityRecorder.sessions(405_000 + ActivityRecorder.STALE_MS + 1).isEmpty())
        assertTrue(ActivityRecorder.features(405_000 + ActivityRecorder.STALE_MS + 1).isEmpty())
    }

    @Test fun sameConversationStaysOneCardAcrossReconnectsAndClientsStayApart() {
        // MCP session A of claude: first call.
        ActivityRecorder.noteSession("", "claude", "sid-1", "claude-code", notifyId = "addr-A", notifyOwner = "pay-1", notifySession = "journal-A", generation = 1, at = 100)
        ActivityRecorder.beginToolCall("", "claude", "sid-1", "claude-code", "browser_open", notifyId = "addr-A", notifyOwner = "pay-1", notifySession = "journal-A", generation = 1, at = 200).end(at = 300)
        // Reconnect: a new MCP session number but the same app session id -> same card, count goes on.
        ActivityRecorder.noteSession("", "claude", "sid-1", "claude-code", notifyId = "addr-B", notifyOwner = "pay-1", notifySession = "journal-B", generation = 2, at = 400)
        val second = ActivityRecorder.beginToolCall("", "claude", "sid-1", "claude-code", "a11y_click", notifyId = "addr-B", notifyOwner = "pay-1", notifySession = "journal-B", generation = 2, at = 500)
        // Another independent session of the same AI and an identically named session of another AI stay separate cards.
        ActivityRecorder.beginToolCall("", "claude", "sid-2", "claude-code", "core_status", at = 550).end(at = 560)
        ActivityRecorder.beginToolCall("", "codex", "sid-1", "codex", "core_status", at = 570).end(at = 580)
        second.end(ok = true, at = 600)

        val seats = ActivityRecorder.sessions(700).associateBy { ActivityCardCore.sessionKey(it) }
        assertEquals(setOf("session:claude:sid-1", "session:claude:sid-2", "session:codex:sid-1"), seats.keys)
        val grouped = seats.getValue("session:claude:sid-1")
        assertEquals(2, grouped.toolCount)
        assertEquals("화면 조작", grouped.lastTool)
        assertEquals(listOf("브라우저", "화면 조작"), grouped.recent.map { it.tool })
        assertEquals("addr-B", grouped.notifyId)
        assertEquals(600L, grouped.lastUsedAt)

        // The card built from the recorder output keeps that grouping and shows the stable key.
        val cards = ActivityCardCore.build(emptyList(), emptyList(), ActivityRecorder.sessions(700))
        assertEquals("session:claude:sid-1", cards.first().key)
        assertTrue(cards.first().detail.contains("도구 2회"))
    }

    @Test fun recentCallNotesAreBoundedAndAnInitializeOnlySeatIsForgotten() {
        ActivityRecorder.noteSession("", "claude", "orphan", "claude-code", at = 1_000)
        assertTrue(ActivityRecorder.sessions(2_000).isEmpty())
        // After the orphan window it is dropped from the map, never a card.
        assertTrue(ActivityRecorder.sessions(1_000 + ActivityRecorder.ORPHAN_MS + 1).isEmpty())
        // An initialize for an existing session never resets its tool count or moves its activity time.
        ActivityRecorder.noteSession("", "claude", "sid", "claude-code", at = 10_000)
        ActivityRecorder.beginToolCall("", "claude", "sid", "claude-code", "core_status", at = 11_000).end(at = 12_000)
        ActivityRecorder.noteSession("", "claude", "sid", "claude-code", at = 99_000)
        var seat = ActivityRecorder.sessions(99_000).single()
        assertEquals(1, seat.toolCount)
        assertEquals(12_000L, seat.lastUsedAt)
        // Only the newest five call notes are kept.
        for (i in 1..7) ActivityRecorder.beginToolCall("", "claude", "sid", "claude-code", "core_status", at = 100_000L + i).end(at = 100_000L + i)
        seat = ActivityRecorder.sessions(200_000).single()
        assertEquals(8, seat.toolCount)
        assertEquals(ActivityRecorder.MAX_RECENT_CALLS, seat.recent.size)
        assertEquals(listOf(100_003L, 100_004L, 100_005L, 100_006L, 100_007L), seat.recent.map { it.atMs })
    }

    @Test fun twoCallsInFlightKeepTheCardRunningUntilBothEnd() {
        ActivityRecorder.noteSession("", "agy", "j9", "agy", at = 1)
        val first = ActivityRecorder.beginToolCall("", "agy", "j9", "agy", "browser_open", at = 10)
        val second = ActivityRecorder.beginToolCall("", "agy", "j9", "agy", "browser_open", at = 20)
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
        ActivityRecorder.Call("", "agy", "jx", "agy", "wkadb", "wkadb").end(at = 100)
        ActivityRecorder.Call("", "agy", "jx", "agy", "wkadb", "wkadb").end(at = 200)
        val s = ActivityRecorder.sessions(200).single()
        assertEquals("recent", s.state)
        assertEquals(2, s.toolCount)
        assertEquals("완료", ActivityRecorder.features(200).single().state)
        // Unmatched ends never leave a "running" state behind.
        assertEquals("idle", ActivityRecorder.sessions(200 + ActivityRecorder.RECENT_MS + 1).single().state)
    }

    @Test fun differentPairingScopesWithTheSameClientAndSessionStayTwoCards() {
        val cards = ActivityCardCore.build(emptyList(), emptyList(), listOf(
            session("claude", "sid-1", 100, 1, scope = "pAAAA"),
            session("claude", "sid-1", 100, 2, scope = "pBBBB"),
        ))
        assertEquals(setOf("session:pAAAA:claude:sid-1", "session:pBBBB:claude:sid-1"), cards.map { it.key }.toSet())
        assertEquals(2, cards.size)
        // Within one pairing scope the same client/session still collapses to one card.
        val one = ActivityCardCore.build(emptyList(), emptyList(), listOf(
            session("claude", "sid-1", 100, 1, scope = "pAAAA"),
            session("claude", "sid-1", 200, 3, scope = "pAAAA"),
        ))
        assertEquals(listOf("session:pAAAA:claude:sid-1"), one.map { it.key })
    }

    @Test fun olderConnectionNeverOverwritesTheNewerReconnectAddress() {
        val key = ActivityCardCore.sessionKey("p-scope", "claude", "sid-9")
        ActivityRecorder.noteSession("p-scope", "claude", "sid-9", "claude-code",
            notifyId = "addr-old", notifyOwner = "pair-1", notifySession = "journal-old", generation = 1, at = 100)
        val slow = ActivityRecorder.beginToolCall("p-scope", "claude", "sid-9", "claude-code", "browser_open",
            notifyId = "addr-old", notifyOwner = "pair-1", notifySession = "journal-old", generation = 1, at = 110)
        // Reconnect: generation 2 gets a new verified address.
        ActivityRecorder.noteSession("p-scope", "claude", "sid-9", "claude-code",
            notifyId = "addr-new", notifyOwner = "pair-1", notifySession = "journal-new", generation = 2, at = 200)
        val newer = ActivityNotice.Target("addr-new", "pair-1", "journal-new")
        assertEquals(newer, ActivityRecorder.noticeTarget(key))
        // The slow call of the older connection finishes late: it must not put its old address back.
        slow.end(at = 300)
        assertEquals(newer, ActivityRecorder.noticeTarget(key))
        // Even a call of the old connection that starts after the reconnect cannot write its old address back.
        ActivityRecorder.beginToolCall("p-scope", "claude", "sid-9", "claude-code", "core_status",
            notifyId = "addr-old", notifyOwner = "pair-1", notifySession = "journal-old", generation = 1, at = 400).end(at = 410)
        assertEquals(newer, ActivityRecorder.noticeTarget(key))
        // A newer connection with no verified mailbox seat clears the address (fail-closed, no old address kept).
        ActivityRecorder.noteSession("p-scope", "claude", "sid-9", "claude-code", notifyId = null, generation = 3, at = 500)
        assertNull(ActivityRecorder.noticeTarget(key))
        // A non-positive generation (unknown/evicted/expired session number) never writes an address.
        ActivityRecorder.noteSession("p-scope", "claude", "sid-9", "claude-code",
            notifyId = "addr-unknown", notifyOwner = "pair-1", notifySession = "journal-x", generation = 0, at = 600)
        assertNull(ActivityRecorder.noticeTarget(key))
        ActivityRecorder.beginToolCall("p-scope", "claude", "sid-9", "claude-code", "core_status",
            notifyId = "addr-unknown", notifyOwner = "pair-1", notifySession = "journal-x", generation = 0, at = 610).end(at = 620)
        assertNull(ActivityRecorder.noticeTarget(key))
        // On a brand-new seat a generation-0 call also leaves no notice target behind.
        ActivityRecorder.beginToolCall("p-scope", "claude", "sid-unknown", "claude-code", "core_status",
            notifyId = "addr-unknown", notifyOwner = "pair-1", notifySession = "journal-x", generation = 0, at = 630).end(at = 640)
        assertNull(ActivityRecorder.noticeTarget(ActivityCardCore.sessionKey("p-scope", "claude", "sid-unknown")))
    }

    @Test fun aFullHashScopeAndOpaqueSessionIdAreKeptWholeForNamingAndMatching() {
        // A 65-character scope ("p" + full SHA-256 hex) must never be cut by the 40-character display sanitizer:
        // otherwise the card key would drift from the recorder key and noticeTarget(key) would lose the address.
        val fullScope = "p" + "ab12".repeat(16)
        val opaqueId = "sess:id/with%odd.chars"
        ActivityRecorder.noteSession(fullScope, "claude", opaqueId, "claude-code",
            notifyId = "addr-full", notifyOwner = "pair-full", notifySession = "journal-full", generation = 5, at = 100)
        ActivityRecorder.beginToolCall(fullScope, "claude", opaqueId, "claude-code", "core_status", at = 200).end(at = 300)
        val seat = ActivityRecorder.sessions(400).single()
        assertEquals(fullScope, seat.scope)
        assertEquals(opaqueId, seat.sessionId)
        // The display label stays the sanitized 40-char line while the title tail comes from the display-sanitized id.
        assertEquals("claude-code", seat.label)
        val key = ActivityCardCore.sessionKey(seat)
        assertTrue(key.contains(fullScope))
        assertTrue(key.contains("sess%3Aid%2Fwith%25odd.chars"))
        assertEquals(ActivityNotice.Target("addr-full", "pair-full", "journal-full"), ActivityRecorder.noticeTarget(key))
        // Two opaque ids that differ only in punctuation are different seats/cards, not one collapsed key.
        ActivityRecorder.beginToolCall(fullScope, "claude", "sess/id:with%odd.chars", "claude-code", "core_status", at = 500).end(at = 510)
        val all = ActivityRecorder.sessions(600)
        assertEquals(2, all.size)
        assertTrue(ActivityCardCore.sessionKey(all[0]) != ActivityCardCore.sessionKey(all[1]))
    }

    @Test fun concurrentFirstCallsKeepOneSeatAndTheNewestGenerationAddress() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            // 16 threads race the very first call of one brand-new session: one seat, 16 counted calls, bounded notes.
            val start = CountDownLatch(1)
            val firsts = (1..16).map { i ->
                pool.submit {
                    start.await()
                    ActivityRecorder.beginToolCall("p-race", "claude", "sid-race", "claude-code", "core_status",
                        notifyId = "addr-$i", notifyOwner = "pair-race", notifySession = "journal-$i", generation = 7, at = 1_000L + i).end(at = 2_000L + i)
                }
            }
            start.countDown()
            firsts.forEach { it.get(5, TimeUnit.SECONDS) }
            val seat = ActivityRecorder.sessions(5_000).single { it.sessionId == "sid-race" }
            assertEquals(16, seat.toolCount)
            assertTrue(seat.recent.size <= ActivityRecorder.MAX_RECENT_CALLS)
            val firstTarget = ActivityRecorder.noticeTarget(ActivityCardCore.sessionKey(seat))
            assertTrue(firstTarget != null && firstTarget.owner == "pair-race")

            // An older generation racing a reconnect's newer generation: once both are done the newer address always wins.
            repeat(30) { round ->
                val sid = "sid-race-gen-$round"
                val go = CountDownLatch(1)
                val oldGen = 10L * round + 1
                val newGen = oldGen + 1
                val oldCall = pool.submit {
                    go.await()
                    ActivityRecorder.beginToolCall("p-race", "claude", sid, "claude-code", "core_status",
                        notifyId = "old-$round", notifyOwner = "pair-race", notifySession = "j-old-$round", generation = oldGen, at = 100).end(at = 110)
                }
                val newCall = pool.submit {
                    go.await()
                    ActivityRecorder.noteSession("p-race", "claude", sid, "claude-code",
                        notifyId = "new-$round", notifyOwner = "pair-race", notifySession = "j-new-$round", generation = newGen, at = 200)
                    ActivityRecorder.beginToolCall("p-race", "claude", sid, "claude-code", "core_status",
                        notifyId = "new-$round", notifyOwner = "pair-race", notifySession = "j-new-$round", generation = newGen, at = 210).end(at = 220)
                }
                go.countDown()
                oldCall.get(5, TimeUnit.SECONDS)
                newCall.get(5, TimeUnit.SECONDS)
                val target = ActivityRecorder.noticeTarget(ActivityCardCore.sessionKey("p-race", "claude", sid))
                assertEquals("new-$round", target?.recipientId)
                assertEquals("j-new-$round", target?.session)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun recorderLabelsAreSanitized() {
        ActivityRecorder.noteSession("", "claude", "j2", "client password=topsecret", at = 10)
        ActivityRecorder.beginToolCall("", "claude", "j2", "client password=topsecret", "core_status", at = 20).end(at = 30)
        val label = ActivityRecorder.sessions(30).single().label
        assertFalse(label, label.contains("topsecret"))
    }
}
