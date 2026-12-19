package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class BrowserPageIdentityTest {
    @Test fun originCannotExposeCredentialsOrNavigationSecrets() {
        assertEquals("https://example.org:8443", BrowserPageIdentity.origin("https://user:secret@example.org:8443/cb?code=secret#state"))
        assertEquals("http://[::1]:8765", BrowserPageIdentity.origin("http://[::1]:8765/path"))
        assertEquals("https://xn--bcher-kva.example", BrowserPageIdentity.origin("https://xn--bcher-kva.example/"))
        assertNull(BrowserPageIdentity.origin("https://example.org:99999/"))
    }
    @Test fun unsupportedSchemesNeverBecomeNavigableChildOrigins() {
        for (url in listOf("intent://example/", "file:///sdcard/a", "content://file/a", "javascript:1",
            "https:opaque", "https://host\\@evil.invalid", "data:text/html,a", "blob:https://example.org/a", "about:blank#x")) {
            assertNull(url, BrowserPageIdentity.origin(url))
            assertFalse(url, BrowserPageIdentity.canLoadChild(url))
        }
        assertNull(BrowserPageIdentity.origin("about:blank"))
        assertTrue(BrowserPageIdentity.canLoadChild("about:blank"))
        assertTrue(BrowserPageIdentity.canLoadChild("https://example.org/"))
    }
    @Test fun pageLabelsCannotInjectNativeDirectionsOrNewlines() {
        assertEquals("Lookalike", BrowserPageIdentity.title(" Look\u202e\nalike "))
        assertNull(BrowserPageIdentity.title("\u200f\u000a "))
        assertEquals(80, BrowserPageIdentity.title("a".repeat(200))?.length)
    }
}
