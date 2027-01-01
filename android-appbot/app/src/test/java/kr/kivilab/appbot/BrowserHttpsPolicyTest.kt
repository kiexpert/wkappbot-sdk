package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class BrowserHttpsPolicyTest {
    @Test fun aPublicHttpMainFrameUrlIsUpgradedWithPathQueryAndFragmentKept() {
        assertEquals("https://m.jobkorea.co.kr/?1=1", BrowserHttpsPolicy.upgrade("http://m.jobkorea.co.kr/?1=1"))
        assertEquals("https://www.jobkorea.co.kr/User/ResumeMng?x=1#top",
            BrowserHttpsPolicy.upgrade("http://www.jobkorea.co.kr/User/ResumeMng?x=1#top"))
        assertEquals("https://example.com/", BrowserHttpsPolicy.upgrade("HTTP://example.com/"))
        assertEquals("https://example.com/a", BrowserHttpsPolicy.upgrade("http://example.com/a", mainFrame = true))
        assertEquals("https://example.com", BrowserHttpsPolicy.upgrade("http://example.com"))
    }

    @Test fun anythingThatIsNotAPublicHttpMainFrameIsLeftAlone() {
        assertNull(BrowserHttpsPolicy.upgrade("https://example.com/"))
        assertNull(BrowserHttpsPolicy.upgrade("data:text/html,<h1>x</h1>"))
        assertNull(BrowserHttpsPolicy.upgrade("about:blank"))
        assertNull(BrowserHttpsPolicy.upgrade("javascript:alert(1)"))
        assertNull(BrowserHttpsPolicy.upgrade("http://example.com/frame", mainFrame = false))
        assertNull(BrowserHttpsPolicy.upgrade("http://example.com/login", mainFrame = true, method = "POST"))
        assertNull(BrowserHttpsPolicy.upgrade("http://example.com/x", mainFrame = true, method = "PUT"))
        assertEquals("https://example.com/x", BrowserHttpsPolicy.upgrade("http://example.com/x", mainFrame = true, method = "get"))
        assertNull(BrowserHttpsPolicy.upgrade(null))
        assertNull(BrowserHttpsPolicy.upgrade("http://exa mple.com/"))
        assertNull(BrowserHttpsPolicy.upgrade("http:///path"))
    }

    @Test fun localAndPrivateAddressesAreNeverForcedToHttps() {
        for (url in listOf(
            "http://localhost:8765/mcp", "http://app.localhost/x", "http://127.0.0.1:8080/a", "http://127.1.2.3/",
            "http://10.0.0.5/", "http://192.168.0.10/admin", "http://172.16.0.1/", "http://172.31.255.254/",
            "http://169.254.1.2/", "http://0.0.0.0:9000/", "http://[::1]:8765/", "http://printer.local/", "http://intranet/wiki",
        )) assertNull("$url", BrowserHttpsPolicy.upgrade(url))
        // neighbours of the private ranges stay public
        assertEquals("https://172.15.0.1/", BrowserHttpsPolicy.upgrade("http://172.15.0.1/"))
        assertEquals("https://172.32.0.1/", BrowserHttpsPolicy.upgrade("http://172.32.0.1/"))
        assertEquals("https://192.169.0.1/", BrowserHttpsPolicy.upgrade("http://192.169.0.1/"))
        assertEquals("https://8.8.8.8/", BrowserHttpsPolicy.upgrade("http://8.8.8.8/"))
    }

    @Test fun port80IsDroppedAndOtherPortsAreKept() {
        assertEquals("https://example.com/a", BrowserHttpsPolicy.upgrade("http://example.com:80/a"))
        assertEquals("https://example.com:8080/a", BrowserHttpsPolicy.upgrade("http://example.com:8080/a"))
        assertEquals("https://user:pw@example.com/a", BrowserHttpsPolicy.upgrade("http://user:pw@example.com/a"))
    }

    @Test fun hostChecksCoverTheListedRanges() {
        for (h in listOf("localhost", "LOCALHOST", "a.localhost", "127.0.0.1", "127.8.9.1", "10.1.2.3", "192.168.5.5",
            "172.16.0.1", "172.31.9.9", "::1", "[::1]", "printer.local", "intranet", "0.0.0.0", "169.254.0.1",
            "100.64.0.1", "100.127.255.254", "::", "fc00::1", "fd12:3456::1", "fe80::1", "::ffff:192.168.1.5", "::ffff:10.0.0.1"))
            assertTrue(h, BrowserHttpsPolicy.isLocalOrPrivateHost(h))
        for (h in listOf("example.com", "172.15.0.1", "172.32.0.1", "192.169.0.1", "11.0.0.1", "8.8.8.8",
            "100.63.0.1", "100.128.0.1", "2001:4860:4860::8888", "::ffff:8.8.8.8", "", null))
            assertFalse(h ?: "null", BrowserHttpsPolicy.isLocalOrPrivateHost(h))
    }

    @Test fun theGuardStopsTheSameUrlFromBouncingForever() {
        val g = HttpsUpgradeGuard(windowMs = 10_000, maxPerChain = 4)
        assertEquals("https://a.test/x", g.decide("http://a.test/x", true, 0))
        assertNull(g.decide("http://a.test/x", true, 50)) // the server sent us back: no second upgrade
        assertNull(g.decide("http://a.test/x", true, 9_999))
    }

    @Test fun aCleanLandingEndsTheChainButRemembersTheAddress() {
        val g = HttpsUpgradeGuard(windowMs = 10_000, maxPerChain = 4)
        assertEquals("https://a.test/1", g.decide("http://a.test/1", true, 0))
        g.onPageLanded()
        assertNull("the same address is not upgraded again inside the window", g.decide("http://a.test/1", true, 100))
        assertEquals("a different address starts a fresh chain", "https://a.test/2", g.decide("http://a.test/2", true, 100))
    }

    @Test fun anExplicitOpenResetsTheGuard() {
        val g = HttpsUpgradeGuard(windowMs = 10_000, maxPerChain = 4)
        assertEquals("https://a.test/x", g.decide("http://a.test/x", true, 0))
        assertNull(g.decide("http://a.test/x", true, 50))
        g.reset()
        assertEquals("https://a.test/x", g.decide("http://a.test/x", true, 60))
        assertNull(g.decide("http://a.test/x", true, 70))
    }

    @Test fun theRememberedAddressExpiresWithTheWindow() {
        val g = HttpsUpgradeGuard(windowMs = 10_000, maxPerChain = 4)
        assertEquals("https://a.test/x", g.decide("http://a.test/x", true, 0))
        assertNull(g.decide("http://a.test/x", true, 9_999))
        assertEquals("https://a.test/x", g.decide("http://a.test/x", true, 10_000))
    }

    @Test fun aRedirectChainIsCappedUntilAPageLandsOrTheWindowPasses() {
        val g = HttpsUpgradeGuard(windowMs = 10_000, maxPerChain = 4)
        assertEquals("https://a.test/1", g.decide("http://a.test/1", true, 0))
        assertEquals("https://a.test/2", g.decide("http://a.test/2", true, 1))
        assertEquals("https://a.test/3", g.decide("http://a.test/3", true, 2))
        assertEquals("https://a.test/4", g.decide("http://a.test/4", true, 3))
        assertNull(g.decide("http://a.test/5", true, 4)) // 5th in one chain: stop
        g.onPageLanded()
        assertEquals("https://a.test/5", g.decide("http://a.test/5", true, 5))
        assertNull(g.decide("http://a.test/5", true, 6))
        // after the window the chain resets by itself
        assertEquals("https://a.test/6", g.decide("http://a.test/6", true, 20_000))
    }

    @Test fun urlsThatAreNotUpgradedDoNotUseUpTheChain() {
        val g = HttpsUpgradeGuard(windowMs = 10_000, maxPerChain = 2)
        assertNull(g.decide("https://a.test/", true, 0))
        assertNull(g.decide("http://localhost:8765/", true, 0))
        assertNull(g.decide("http://a.test/1", false, 0))
        assertNull(g.decide("http://a.test/1", true, 0, method = "POST"))
        assertEquals("https://a.test/1", g.decide("http://a.test/1", true, 0))
        assertEquals("https://a.test/2", g.decide("http://a.test/2", true, 1))
        assertNull(g.decide("http://a.test/3", true, 2))
    }
}
