package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class PageLoadTest {
    @Test fun onlyAnotherPageCountsAsARedirect() {
        assertNull(PageLoad.redirectedTo("https://a.example", "https://a.example/"))
        assertNull(PageLoad.redirectedTo("https://a.example/x?q=1", "https://a.example/x?q=2#t"))
        assertNull(PageLoad.redirectedTo("data:text/html,x", "data:text/html,x"))
        assertNull(PageLoad.redirectedTo("https://a.example/x", null))
    }

    @Test fun aRedirectNeverCarriesTheQueryFragmentOrUser() {
        assertEquals("https://b.example:8443/cb",
            PageLoad.redirectedTo("https://a.example/login", "https://user:pw@b.example:8443/cb?code=secret#token=t"))
    }

    @Test fun aJumpIsOnlyWithinThePageShown() {
        assertTrue(PageLoad.isJump("https://a.example/x", "https://a.example/x#part"))
        assertFalse(PageLoad.isJump("https://a.example/x", "https://a.example/x"))
        assertFalse(PageLoad.isJump("https://a.example/x", "https://a.example/y#part"))
        assertFalse(PageLoad.isJump(null, "https://a.example/x#part"))
    }

    @Test fun diagnosticDoesNotAcceptAnUnstartedFinish() {
        val load = PageLoad(false)
        load.finishCallback()
        assertEquals(1, load.ignoredFinishCallbacks)
        assertEquals(1L, load.done.count)
        load.started = true
        load.finishCallback()
        assertEquals(0L, load.done.count)
        assertEquals(1, load.ignoredFinishCallbacks)
        val jump = PageLoad(true)
        jump.finishCallback()
        assertEquals(0L, jump.done.count)
        assertEquals(0, jump.ignoredFinishCallbacks)
    }

    @Test fun aLoggedAddressIsOnlyAFixedWord() {
        val asked = "data:text/html,<title>x</title>"
        val home = "https://h.example/sdk/"
        assertEquals(listOf("asked", "sdk-home", "other-data", "about", "other-web", "none", "other"),
            listOf(asked, home + "page", "data:text/html,y", "about:blank", "https://a.example/?code=secret", null, "file:///x")
                .map { PageLoad.kindOf(it, asked, home) })
    }

    @Test fun aFinishedLoadIsNotDroppedAfterwards() {
        val load = PageLoad(false)
        load.done.countDown()
        load.drop("later")
        assertFalse(load.dropped)
        assertNull(load.error)
    }
}
