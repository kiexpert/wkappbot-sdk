package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class BrowserTabStateTest {
    private fun landed(url: String, error: String? = null, http: Int = 200, password: Boolean = false) =
        TabStatus.landed(url, error, http, password)

    @Test fun aLandedPageIsDoneFailedOrWaitingForALogin() {
        assertEquals(TabStatus.DONE, landed("https://example.com/docs"))
        assertEquals(TabStatus.FAILED, landed("https://example.com/", error = "-2 net::ERR"))
        assertEquals(TabStatus.FAILED, landed("https://example.com/missing", http = 404))
        assertEquals(TabStatus.LOGIN, landed("https://example.com/private", http = 401))
        assertEquals(TabStatus.LOGIN, landed("https://example.com/", password = true))
    }

    @Test fun loginAddressesAreRecognisedByHostOrPathSegment() {
        listOf("https://accounts.example.com/v3/x", "https://login.example.com/", "https://example.com/login",
            "https://example.com/users/sign_in?next=1", "https://example.com/oauth/authorize", "https://example.com/Sign-In/")
            .forEach { assertTrue(it, TabStatus.looksLikeLogin(it)) }
        listOf("https://example.com/", "https://example.com/blog/login-design-tips", "https://example.com/?q=login",
            "data:text/html,login", "not a url", "")
            .forEach { assertFalse(it, TabStatus.looksLikeLogin(it)) }
    }

    private val old = TabAging.MAX_IDLE_MS + 1
    private fun tab(id: Int = 2, status: TabStatus = TabStatus.DONE, idle: Long = old, held: Boolean = false,
                    visible: Boolean = false, busy: Boolean = false, url: String = "https://example.com/", seen: Boolean = false) =
        TabAging.Tab(id, status, idle, held, visible, busy, url, seen)

    @Test fun onlyOldFinishedUnownedHiddenTabsExpire() {
        assertTrue(TabAging.expired(tab()))
        assertTrue(TabAging.expired(tab(status = TabStatus.FAILED)))
        assertFalse(TabAging.expired(tab(idle = TabAging.MAX_IDLE_MS - 1)))
        assertFalse(TabAging.expired(tab(status = TabStatus.LOADING)))
        assertFalse(TabAging.expired(tab(held = true)))
        assertFalse(TabAging.expired(tab(visible = true)))
        assertFalse(TabAging.expired(tab(busy = true)))
    }

    @Test fun slotOneAndLoginTabsNeverExpire() {
        assertFalse(TabAging.expired(tab(id = 1, idle = Long.MAX_VALUE)))
        assertFalse(TabAging.expired(tab(status = TabStatus.LOGIN, idle = Long.MAX_VALUE)))
        // A page that moved to a sign-in address without a new load is still waiting for the owner.
        assertFalse(TabAging.expired(tab(url = "https://example.com/login")))
    }

    @Test fun aTabTheOwnerHasLookedAtNeverExpires() =
        assertFalse(TabAging.expired(tab(seen = true, idle = Long.MAX_VALUE)))

    @Test fun onlyAClearNothingHereLetsThePageBeClosed() {
        assertEquals(TabProbe.Verdict.CLOSE, TabProbe.verdict("\"none\""))
        assertEquals(TabProbe.Verdict.LOGIN, TabProbe.verdict("\"login\""))
        for (answer in listOf("\"keep\"", "null", "", "true", "false", null))
            assertEquals("$answer", TabProbe.Verdict.KEEP, TabProbe.verdict(answer))
    }

    @Test fun thePageIsAskedAboutTypedFieldsEditedTextAndPlayingMedia() {
        for (part in listOf("password", "defaultValue", "defaultChecked", "defaultSelected", "contenteditable", "audio,video", "paused", "iframe", "shadowRoot"))
            assertTrue(part, part in TabProbe.SCRIPT)
    }

    @Test fun anOwnerHeldTabReadsAsTheOwnersWhateverThePageDid() {
        assertEquals(TabStatus.HELD, ExtraTab(2, "a", TabStatus.DONE, held = true).shown)
        assertEquals(TabStatus.DONE, ExtraTab(2, "a", TabStatus.DONE).shown)
    }

    @Test fun aiTabsSitBehindAHeaderApartFromTheOwnersTabs() {
        val tabs = listOf(ExtraTab(2, "a"), ExtraTab(3, "b", held = true), ExtraTab(4, "c"))
        assertEquals(listOf(TabStrip.Entry.Guide, TabStrip.Entry.Sdk, TabStrip.Entry.Page(tabs[1]),
            TabStrip.Entry.AiHeader, TabStrip.Entry.Page(tabs[0]), TabStrip.Entry.Page(tabs[2])), TabStrip.entries(tabs))
        assertEquals(listOf(TabStrip.Entry.Guide, TabStrip.Entry.Sdk), TabStrip.entries(emptyList()))
        assertFalse(TabStrip.entries(listOf(tabs[1])).contains(TabStrip.Entry.AiHeader))
    }

    @Test fun theSelectedPositionFollowsTheTabAcrossGroups() {
        val entries = TabStrip.entries(listOf(ExtraTab(2, "a"), ExtraTab(3, "b", held = true)))
        assertEquals(0, TabStrip.position(entries, 0))
        assertEquals(1, TabStrip.position(entries, -1))
        assertEquals(2, TabStrip.position(entries, 3))
        assertEquals(4, TabStrip.position(entries, 2))
        assertEquals(1, TabStrip.position(entries, 9)) // a closed tab falls back to the SDK tab
    }

    @Test fun theSelectedEntryIsLookedUpByTabIdNotByRowSlot() {
        val ai = ExtraTab(2, "page")
        // The AI's tab sits behind the AI header: [Guide, Sdk, AiHeader, Page(2)] = 4 slots, selected at slot 3.
        val wide = TabStrip.entries(listOf(ai))
        assertEquals(4, wide.size)
        assertEquals(TabStrip.Entry.Page(ai), TabStrip.selectedEntry(wide, 2))
        assertEquals(3, TabStrip.position(wide, 2))

        // The owner touches it (held = true): the AI header goes away, 3 slots, the same tab is still selected.
        val held = TabStrip.entries(listOf(ai.copy(held = true)))
        assertEquals(3, held.size)
        assertEquals(TabStrip.Entry.Page(ai.copy(held = true)), TabStrip.selectedEntry(held, 2))
        assertEquals(2, TabStrip.position(held, 2))

        // Back to the AI's group on focus loss: 4 slots again, same tab, now at slot 3 - not slot 2 or the SDK tab.
        val back = TabStrip.entries(listOf(ai))
        assertEquals(TabStrip.Entry.Page(ai), TabStrip.selectedEntry(back, 2))
        assertEquals(3, TabStrip.position(back, 2))
    }

    @Test fun aThreeToFourSlotChangeNeverSelectsOutsideTheRow() {
        // The crash frame: 3 slots on screen ([Guide, Sdk, Page(2)]), then focus returns and the AI header brings the
        // row back to 4 slots with the selected tab at index 3. ScrollableTabRow indexed its old 3-slot position
        // list with 3 (Index 3 out of bounds for length 3). Selection is per entry, so every frame names one entry
        // that is in that frame's own list, and the slot is always inside its own row.
        val ai = ExtraTab(2, "page")
        val frames = listOf(false, true, false, true, false).map { held -> TabStrip.entries(listOf(ai.copy(held = held))) }
        assertEquals(listOf(4, 3, 4, 3, 4), frames.map { it.size })
        assertEquals(listOf(3, 2, 3, 2, 3), frames.map { TabStrip.position(it, 2) })
        frames.forEach { entries ->
            val slot = TabStrip.position(entries, 2)
            assertTrue("slot $slot outside a row of ${entries.size}", slot in entries.indices)
            val selected = TabStrip.selectedEntry(entries, 2)
            assertTrue(selected in entries)
            assertEquals(listOf(selected), entries.filter { it == selected })
        }
    }

    @Test fun theHomeTabRowNeverIndexesAPositionList() {
        // No Compose runtime on the JVM: pin the UI wiring to the safe strip so ScrollableTabRow cannot come back.
        val source = java.io.File("src/main/java/kr/kivilab/appbot/ui/HomeSdkTabs.kt").readText()
        assertFalse("ScrollableTabRow crashed on a tab-count change", source.contains("ScrollableTabRow"))
        assertFalse(source.contains("tabPositions"))
        assertTrue("the tab strip must be a plain horizontally scrolling Row", source.contains(".horizontalScroll("))
        assertTrue("selection must come from TabStrip.selectedEntry by entry", source.contains("TabStrip.selectedEntry("))
        assertTrue("every entry must be keyed by its stable tab key, not its slot", source.contains("key(TabStrip.key(entry))"))
        assertTrue("the selected tab must keep a visible underline", source.contains(".tabUnderline("))
    }

    @Test fun everyEntryHasAStableKeyAcrossHeldChanges() {
        val ai = ExtraTab(2, "a")
        val owner = ExtraTab(3, "b", held = true)
        val before = TabStrip.entries(listOf(ai, owner)).map { TabStrip.key(it) }
        val after = TabStrip.entries(listOf(ai.copy(held = true), owner.copy(held = false))).map { TabStrip.key(it) }
        assertEquals(listOf("guide", "sdk", "page-3", "ai", "page-2"), before)
        assertEquals(listOf("guide", "sdk", "page-2", "ai", "page-3"), after)
        assertEquals(before.toSet(), after.toSet())
    }

    @Test fun theSelectedEntryIsAlwaysOneOfTheRowsOwnEntries() {
        val ai = ExtraTab(2, "a")
        val rows = listOf(TabStrip.entries(emptyList()), TabStrip.entries(listOf(ai)),
            TabStrip.entries(listOf(ai.copy(held = true))), TabStrip.entries(listOf(ai, ExtraTab(3, "b"))))
        for (entries in rows) for (selected in listOf(-1, 0, 2, 3, 99)) {
            val entry = TabStrip.selectedEntry(entries, selected)
            assertTrue("$selected -> $entry missing from $entries", entries.contains(entry))
            assertTrue(TabStrip.position(entries, selected) in entries.indices)
            assertEquals(1, entries.count { it == entry })
        }
    }
}
