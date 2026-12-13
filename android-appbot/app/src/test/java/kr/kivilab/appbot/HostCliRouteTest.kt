package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostCliRouteTest {
    private fun fb(vararg a: String) = HostCliRoute.isHostFallback(a.toList())
    private fun core(text: String, isError: Boolean) = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text))).put("isError", isError)
    private val unsupported = core("unsupported command: help. Supported: a11y tree|find|click|type|scroll, global <action>, portal <url>, skill ...", true)

    @Test fun helpFileAndAppListHaveATemporaryAppFallback() {
        assertTrue(fb("help"))
        assertTrue(fb("HELP"))
        assertTrue(fb("file", "list"))
        assertTrue(fb("file", "read", "notes.txt", "--label", "downloads"))
        assertTrue(fb("file"))
        assertTrue(fb("app", "list"))
        assertTrue(fb("App", "List"))
    }

    @Test fun coreVerbsShAndOtherShapesHaveNoAppFallback() {
        assertFalse(fb())
        assertFalse(fb("a11y", "tree"))
        assertFalse(fb("global", "back"))
        assertFalse(fb("skill", "search", "a11y"))
        assertFalse(fb("help", "a11y"))
        assertFalse(fb("app"))
        assertFalse(fb("app", "launch", "com.android.settings"))
        assertFalse(fb("sh", "ls"))
    }

    @Test fun theAppAnswersOnlyAfterTheCoreSaysUnsupported() {
        assertTrue(HostCliRoute.useAppFallback(listOf("help"), unsupported))
        assertTrue(HostCliRoute.useAppFallback(listOf("app", "list"), unsupported))
    }

    @Test fun aCoreThatImplementsTheVerbWinsEvenWithAnError() {
        assertFalse(HostCliRoute.useAppFallback(listOf("help"), core("core help: a11y ...", false)))
        assertFalse(HostCliRoute.useAppFallback(listOf("file", "list"), core("{\"ok\":false,\"needsGrant\":true}", true)))
        assertFalse(HostCliRoute.useAppFallback(listOf("sh", "ls"), core("unsupported command: sh ls. Supported: ...", true)))
        assertFalse(HostCliRoute.coreUnsupported(JSONObject()))
    }
}
