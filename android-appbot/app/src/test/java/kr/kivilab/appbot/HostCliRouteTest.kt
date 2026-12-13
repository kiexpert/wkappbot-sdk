package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class HostCliRouteTest {
    private fun host(vararg a: String) = HostCliRoute.isHostOnly(a.toList())

    @Test fun helpFileAndAppListAreAnsweredByTheHostNotTheCore() {
        assertTrue(host("help"))
        assertTrue(host("HELP"))
        assertTrue(host("file", "list"))
        assertTrue(host("file", "read", "notes.txt", "--label", "downloads"))
        assertTrue(host("file"))
        assertTrue(host("app", "list"))
        assertTrue(host("App", "List"))
    }

    @Test fun coreVerbsAndOtherShapesStayWithTheCore() {
        assertFalse(host())
        assertFalse(host("a11y", "tree"))
        assertFalse(host("global", "back"))
        assertFalse(host("skill", "search", "a11y"))
        assertFalse(host("help", "a11y"))
        assertFalse(host("app"))
        assertFalse(host("app", "launch", "com.android.settings"))
    }
}
