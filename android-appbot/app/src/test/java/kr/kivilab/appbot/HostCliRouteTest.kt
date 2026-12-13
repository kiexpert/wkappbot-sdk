package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class HostCliRouteTest {
    private fun app(vararg a: String) = HostCliRoute.isAppHandled(a.toList())

    @Test fun helpFileAndAppListAreHandledByTheAppUntilTheCoreImplementsThem() {
        assertTrue(app("help"))
        assertTrue(app("HELP"))
        assertTrue(app("file", "list"))
        assertTrue(app("file", "read", "notes.txt", "--label", "downloads"))
        assertTrue(app("file"))
        assertTrue(app("app", "list"))
        assertTrue(app("App", "List"))
    }

    @Test fun coreVerbsShAndOtherShapesRouteToTheCore() {
        assertFalse(app())
        assertFalse(app("a11y", "tree"))
        assertFalse(app("a11y", "find", "Settings"))
        assertFalse(app("global", "back"))
        assertFalse(app("skill", "search", "a11y"))
        assertFalse(app("help", "a11y"))
        assertFalse(app("app"))
        assertFalse(app("app", "launch", "com.android.settings"))
        assertFalse(app("sh", "ls"))
    }
}
