package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class BrowserDesktopModeTest {
    private val webViewUa = "Mozilla/5.0 (Linux; Android 14; Pixel 7 Build/AP2A.240805.005; wv) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.200 Mobile Safari/537.36"

    @Test fun desktopIsTheDefaultModeAndOnlyTheTwoNamesParse() {
        assertEquals(BrowserMode.DESKTOP, BrowserMode.DEFAULT)
        assertEquals(BrowserMode.DESKTOP, BrowserMode.parse("desktop"))
        assertEquals(BrowserMode.MOBILE, BrowserMode.parse("mobile"))
        assertEquals(BrowserMode.DESKTOP, BrowserMode.parse(" Desktop "))
        assertEquals(BrowserMode.MOBILE, BrowserMode.parse("MOBILE"))
        assertEquals("desktop", BrowserMode.DESKTOP.id)
        assertEquals("mobile", BrowserMode.MOBILE.id)
        assertNull(BrowserMode.parse("tablet"))
        assertNull(BrowserMode.parse(""))
        assertNull(BrowserMode.parse(null))
    }

    @Test fun desktopUserAgentCarriesTheWebViewChromeVersionAndNoMobileTokens() {
        val ua = BrowserUserAgent.desktop(webViewUa)
        assertEquals("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.6778.200 Safari/537.36", ua)
        assertTrue(ua.contains("Chrome/131.0.6778.200"))
        for (token in listOf("Mobile", "wv", "Android")) assertFalse("$token in $ua", ua.contains(token))
        assertTrue(ua.startsWith("Mozilla/5.0 ("))
        assertTrue(ua.endsWith("Safari/537.36"))
    }

    @Test fun desktopUserAgentFallsBackOnlyWhenTheEngineVersionIsUnknown() {
        assertEquals("120.0.0.0", BrowserUserAgent.FALLBACK_CHROME_VERSION)
        assertTrue(BrowserUserAgent.desktop(null).contains("Chrome/120.0.0.0"))
        assertTrue(BrowserUserAgent.desktop("Mozilla/5.0 (Linux; Android 10; wv)").contains("Chrome/120.0.0.0"))
        assertEquals("131.0.6778.200", BrowserUserAgent.chromeVersion(webViewUa))
        assertNull(BrowserUserAgent.chromeVersion("no version here"))
    }

    @Test fun theModeDecidesUserAgentAndWideViewport() {
        assertEquals(BrowserUserAgent.desktop(webViewUa), BrowserUserAgent.forMode(BrowserMode.DESKTOP, webViewUa))
        // null restores the WebView's own Android User-Agent
        assertNull(BrowserUserAgent.forMode(BrowserMode.MOBILE, webViewUa))
        assertTrue(BrowserUserAgent.useWideViewport(BrowserMode.DESKTOP))
        assertTrue(BrowserUserAgent.loadWithOverviewMode(BrowserMode.DESKTOP))
        assertFalse(BrowserUserAgent.useWideViewport(BrowserMode.MOBILE))
        assertFalse(BrowserUserAgent.loadWithOverviewMode(BrowserMode.MOBILE))
    }
}
