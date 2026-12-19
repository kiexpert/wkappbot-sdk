package kr.kivilab.appbot

import kr.kivilab.appbot.BrowserHandoffProgress.Stage
import org.junit.Assert.*
import org.junit.Test

class BrowserHandoffProgressTest {
    @Test fun onlyStartingCallerWithTokenCanReadProgress() {
        val p = BrowserHandoffProgress { 0 }
        val token = p.begin("caller-1")
        assertTrue(token.matches(Regex("[a-f0-9]{64}")))
        assertNull(p.status("caller-2", token, 0))
        assertNull(p.status("caller-1", "wrong-token", 0))
        val result = p.status("caller-1", token, 0)!!
        assertTrue(result.getBoolean("ownerInControl"))
        assertEquals("requested", result.getJSONArray("events").getJSONObject(0).getString("stage"))
        assertFalse(result.toString().contains(token))
        assertFalse(result.toString().contains("caller-1"))
    }

    @Test fun progressIsBoundedAndOwnerTouchesAreCoalesced() {
        val p = BrowserHandoffProgress { 0 }
        val token = p.begin("caller")
        p.record(Stage.VISIBLE)
        repeat(300) { p.record(Stage.OWNER_INTERACTING) }
        assertEquals(3, p.status("caller", token, 0)!!.getJSONArray("events").length())
        repeat(40) {
            p.record(Stage.NAVIGATION_STARTED)
            p.record(Stage.PAGE_READY)
        }
        val result = p.status("caller", token, 0)!!
        assertEquals(24, result.getJSONArray("events").length())
        assertTrue(result.getBoolean("eventsTruncated"))
        assertEquals(0, p.status("caller", token, result.getInt("latestSequence"))!!.getJSONArray("events").length())
    }

    @Test fun errorPageCannotBecomeSuccessfulByFinishingLoad() {
        val p = BrowserHandoffProgress { 0 }
        val token = p.begin("caller")
        p.record(Stage.NAVIGATION_STARTED)
        p.record(Stage.NAVIGATION_FAILED)
        p.record(Stage.PAGE_READY)
        assertEquals("navigation_failed", p.status("caller", token, 2)!!
            .getJSONArray("events").getJSONObject(0).getString("stage"))
        assertEquals(3, p.status("caller", token, 0)!!.getInt("latestSequence"))
        p.record(Stage.OWNER_RETURNED)
        val result = p.status("caller", token, 3)!!
        assertFalse(result.getBoolean("ownerInControl"))
        assertFalse(result.getBoolean("authenticationVerified"))
    }

    @Test fun cancelAndNewHandoffDoNotLeakPriorEvents() {
        var clock = 0L
        val p = BrowserHandoffProgress { clock }
        val token = p.begin("caller")
        p.record(Stage.CANCELLED)
        assertEquals("cancelled", p.status("caller", token, 1)!!
            .getJSONArray("events").getJSONObject(0).getString("stage"))
        clock += 11 * 60 * 1000L
        assertNull(p.status("caller", token, 0))
        val second = p.begin("caller")
        assertNotEquals(token, second)
        assertNull(p.status("caller", token, 0))
        assertEquals(1, p.status("caller", second, 0)!!.getInt("latestSequence"))
    }

    @Test fun protectedLoginPermitsStatusButNotScreenOrImePaths() {
        assertTrue(BrowserHandoffProgress.permits("browser_handoff_status"))
        assertTrue(BrowserHandoffProgress.permits("wkappbot_cli", listOf("browser", "status", "token")))
        assertTrue(BrowserHandoffProgress.permits("a11y_windows"))
        for (name in listOf("a11y_snapshot", "ime_type", "ime_action", "global_action", "browser_eval",
            "browser_screenshot", "a11y_window_tree", "unrecognized_core_verb")) {
            assertFalse(BrowserHandoffProgress.permits(name))
        }
        assertFalse(BrowserHandoffProgress.permits("wkappbot_cli", listOf("a11y", "tree")))
        assertFalse(BrowserHandoffProgress.permits("wkappbot_cli", listOf("browser", "eval", "x")))
        assertFalse(BrowserHandoffProgress.permits("wkappbot_cli", listOf("exec", "bash", "-c", "x")))
    }

    @Test fun cliInspectionNeverSendsCapabilityToGenericShellPreflight() {
        val token = "a".repeat(64)
        val original = listOf("browser", "status", token, "0")
        assertEquals(listOf("browser", "status", "redacted-handoff-token", "0"),
            BrowserHandoffProgress.redactStatusArgv(original))
        assertEquals(token, original[2])
        val invalid = listOf("browser", "status", "; not a token")
        assertEquals(invalid, BrowserHandoffProgress.redactStatusArgv(invalid))
    }

    @Test fun protectedOwnershipSurvivesAppSwitchUntilExplicitReturn() {
        val owner = BrowserOwnership()
        assertTrue(owner.takeOver("private sign-in", explicit = true))
        assertFalse(owner.releaseTouchOnAppSwitch())
        assertFalse(owner.accepts(owner.epoch))
        assertTrue(owner.resumeAgent())
        assertTrue(owner.accepts(owner.epoch))
    }
}
