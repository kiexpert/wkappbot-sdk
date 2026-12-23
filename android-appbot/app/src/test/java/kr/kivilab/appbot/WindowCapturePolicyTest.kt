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

    @Test fun theSwitchNeedsAScreenLockItsConfirmationAndNoRecentTool() {
        fun code(secure: Boolean = true, confirmed: Boolean = true, quiet: Boolean = true) =
            WindowCapturePolicy.enable(secure, confirmed, quiet)?.code
        assertNull(code())
        assertEquals("no_screen_lock", code(secure = false))
        assertEquals("no_screen_lock", code(secure = false, confirmed = false, quiet = false))
        assertEquals("not_confirmed", code(confirmed = false))
        assertEquals("tool_active", code(quiet = false))
    }

    @Test fun aRevokedGrantOrAChangedTargetDropsTheImage() {
        fun code(on: Boolean = true, same: Boolean = true, pkg: String = "a", display: Int = 0) =
            WindowCapturePolicy.after(on, same, "a", 0, pkg, display)?.code
        assertNull(code())
        assertEquals("owner_window_capture_disabled", code(on = false))
        assertEquals("owner_window_capture_disabled", code(same = false))
        assertEquals("target_changed", code(pkg = "b"))
        assertEquals("target_changed", code(display = 2))
    }

    @Test fun aResultNobodyWaitsForIsReleased() {
        val released = mutableListOf<String>()
        val inTime = LateResult<String> { released += it }
        inTime.offer("image")
        assertEquals("image", inTime.take())
        assertTrue(released.isEmpty())
        inTime.offer("again")
        assertEquals(listOf("again"), released)
        val late = LateResult<String> { released += it }
        assertNull(late.take())
        late.offer("late")
        assertEquals(listOf("again", "late"), released)
    }

    private class Memory : GrantStore {
        override var enabled = false
        override var generation = 0L
        override fun write(enabled: Boolean, generation: Long) { this.enabled = enabled; this.generation = generation }
    }

    private fun OwnerGrant.confirm(askedAt: Long?) = enable(askedAt, deviceSecure = true, confirmedByLock = true, quiet = true)

    @Test fun offAndOnDuringACaptureIsANewGrant() {
        val grant = OwnerGrant(Memory())
        assertNull(grant.confirm(grant.generation))
        val captureStarted = grant.generation
        grant.disable()
        assertNull(grant.confirm(grant.generation))
        assertTrue(grant.enabled)
        assertEquals("owner_window_capture_disabled",
            WindowCapturePolicy.after(grant.enabled, grant.generation == captureStarted, "a", 0, "a", 0)?.code)
    }

    @Test fun aStaleLockAnswerNeverUndoesOff() {
        val memory = Memory()
        val grant = OwnerGrant(memory)
        val first = grant.generation
        val second = grant.generation // two lock screens asked before either answered
        assertNull(grant.confirm(first))
        grant.disable()
        assertEquals("stale_confirmation", grant.confirm(second)?.code)
        assertFalse(grant.enabled)
        val asked = grant.generation
        grant.disable() // off again while the lock screen is up, though already off
        assertEquals("stale_confirmation", OwnerGrant(memory).confirm(asked)?.code)
        assertEquals("stale_confirmation", grant.confirm(null)?.code)
        assertFalse(grant.enabled)
    }

    @Test fun aTimedOutOrInterruptedWaitReleasesWhatArrives() {
        val released = mutableListOf<String>()
        val timedOut = LateResult<String> { released += it }
        timedOut.offer("a")
        assertEquals(false to null, timedOut.receive { false })
        val interrupted = LateResult<String> { released += it }
        interrupted.offer("b")
        assertTrue(runCatching { interrupted.receive { throw InterruptedException() } }.exceptionOrNull() is InterruptedException)
        interrupted.offer("c")
        assertEquals(listOf("a", "b", "c"), released)
        val inTime = LateResult<String> { released += it }
        assertEquals(true to "d", inTime.receive { inTime.offer("d"); true })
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
