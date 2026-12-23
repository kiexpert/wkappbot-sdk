package kr.kivilab.appbot

import kr.kivilab.appbot.WindowCapturePolicy.Mode
import kr.kivilab.appbot.WindowCapturePolicy.Scan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowCapturePolicyTest {
    private class Node(val secret: Boolean = false, val kids: List<Node?> = emptyList())
    private fun scan(n: Node) = WindowCapturePolicy.scan<Node>(n, { it.secret }, { it.kids.size }, { p, i -> p.kids[i] })
    private val clean = Scan(complete = true, sensitive = false)

    @Test fun onlyARealBooleanAsksForTheWindow() {
        assertEquals(Mode.DISPLAY, WindowCapturePolicy.mode(null))
        assertEquals(Mode.DISPLAY, WindowCapturePolicy.mode(false))
        assertEquals(Mode.WINDOW, WindowCapturePolicy.mode(true))
        for (raw in listOf<Any>("true", "false", 1, 0)) assertEquals(Mode.INVALID, WindowCapturePolicy.mode(raw))
    }

    @Test fun preflightRefusesBadArgumentsOldAndroidAndNoOptIn() {
        fun code(mode: Mode = Mode.WINDOW, id: Boolean = true, sdk: Int = 34, on: Boolean = true) =
            WindowCapturePolicy.preflight(mode, id, sdk, on)?.code
        assertNull(code())
        assertEquals("owner_window_capture_disabled", code(on = false))
        assertEquals("unsupported", code(sdk = 33))
        assertEquals("unsupported", code(sdk = 33, on = false))
        assertEquals("invalid_arguments", code(id = false))
        assertEquals("invalid_arguments", code(mode = Mode.INVALID))
    }

    @Test fun scanFindsASensitiveNodeAnywhere() {
        assertTrue(scan(Node(secret = true)).sensitive)
        assertTrue(scan(Node(kids = listOf(Node(), Node(kids = listOf(Node(secret = true)))))).sensitive)
        val ok = scan(Node(kids = listOf(Node(), Node())))
        assertTrue(ok.complete); assertFalse(ok.sensitive)
    }

    @Test fun scanThatCannotSeeEverythingIsIncomplete() {
        assertFalse(scan(Node(kids = listOf(null))).complete)
        assertFalse(scan(Node(kids = List(WindowCapturePolicy.MAX_NODES) { Node() })).complete)
        var deep = Node()
        repeat(WindowCapturePolicy.MAX_DEPTH + 1) { deep = Node(kids = listOf(deep)) }
        assertFalse(scan(deep).complete)
    }

    @Test fun onlyACheckedApplicationWindowOfAnotherAppPasses() {
        fun code(app: Boolean = true, pkg: String? = "com.example", s: Scan? = clean) =
            WindowCapturePolicy.window(app, pkg, "kr.own", s)?.code
        assertNull(code())
        assertEquals("window_not_capturable", code(app = false))
        assertEquals("window_not_capturable", code(pkg = null, s = null))
        assertEquals("window_not_capturable", code(s = null))
        assertEquals("sensitive_window", code(pkg = "kr.own"))
        assertEquals("sensitive_window", code(s = Scan(complete = true, sensitive = true)))
        assertEquals("sensitive_window", code(s = Scan(complete = false, sensitive = false)))
    }

    @Test fun androidErrorCodesStayRefusals() {
        assertEquals("secure_window", WindowCapturePolicy.failure(6).code)
        assertEquals("window_not_capturable", WindowCapturePolicy.failure(5).code)
        assertEquals("too_frequent", WindowCapturePolicy.failure(3).code)
        assertEquals("screenshot_failed", WindowCapturePolicy.failure(1).code)
    }

    @Test fun aToolCallCannotOverlapOrImmediatelyPrecedeTheOwnerSwitch() {
        var now = 1_000L
        val activity = ToolActivity { now }
        assertTrue(activity.ownerMayEnable())
        activity.during { assertFalse(activity.ownerMayEnable()) }
        assertFalse(activity.ownerMayEnable())
        now += WindowCapturePolicy.OWNER_QUIET_MS - 1
        assertFalse(activity.ownerMayEnable())
        now += 1
        assertTrue(activity.ownerMayEnable())
        runCatching { activity.during<Unit> { error("boom") } }
        assertFalse(activity.ownerMayEnable())
    }
}
