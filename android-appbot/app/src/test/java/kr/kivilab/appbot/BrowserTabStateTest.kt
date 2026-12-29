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
}
