package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class IntentOutcomeTest {
    private val delete = "android.intent.action.DELETE"
    private val settings = "android.settings.SETTINGS"
    private val installer = setOf("installer")
    private val home = IntentScreen(setOf("1:a:A"), "1:a:A")

    @Test fun noNewWindowIsNotOk() {
        var looks = 0
        val reply = IntentOutcome.of(delete, installer, home, { looks++; home }, {})
        assertFalse(reply.getBoolean("ok"))
        assertEquals("activity_not_observed", reply.getString("error"))
        assertTrue(reply.getString("detail").contains("a11y_windows"))
        assertTrue(looks > 1)
    }

    @Test fun theResolvedPackageInFrontIsVerified() {
        var looks = 0
        val dialog = IntentScreen(setOf("1:a:A", "7:installer:Uninstall"), "7:installer:Uninstall", ForegroundWindow(0, 7))
        val reply = IntentOutcome.of(delete, installer, home, { if (looks++ < 2) home else dialog }, {})
        assertTrue(reply.getBoolean("ok"))
        assertTrue(reply.getBoolean("verified"))
        assertEquals("7:installer:Uninstall", reply.getString("window"))
        assertEquals("installer", reply.getString("package"))
    }

    @Test fun settingsIntentThatOnlyShowsTheLauncherIsNotVerified() {
        val reply = IntentOutcome.of(settings, setOf("com.android.settings"), IntentScreen(setOf("5:app:Chat"), "5:app:Chat"),
            { IntentScreen(setOf("233::Home"), "233::Home") }, {})
        assertTrue(reply.getBoolean("ok"))
        assertFalse(reply.getBoolean("verified"))
        assertEquals("233::Home", reply.getString("window"))
        assertEquals("com.android.settings", reply.getString("expectedPackages"))
    }

    @Test fun theTargetThatArrivesAfterTheLauncherIsVerified() {
        var looks = 0
        val launcher = IntentScreen(setOf("2:launcher:Home"), "2:launcher:Home")
        val target = IntentScreen(setOf("3:s:Settings"), "3:s:Settings", ForegroundWindow(0, 3))
        val reply = IntentOutcome.of(settings, setOf("s"), home, { if (looks++ < 5) launcher else target }, {})
        assertTrue(reply.getBoolean("verified"))
        assertEquals("3:s:Settings", reply.getString("window"))
    }

    @Test fun theTargetAlreadyInFrontIsNotObservedEvenWhenAnotherWindowAppears() {
        val before = IntentScreen(setOf("3:s:Settings"), "3:s:Settings", ForegroundWindow(0, 3))
        val same = IntentOutcome.of(settings, setOf("s"), before, { before }, {})
        assertEquals("activity_not_observed", same.getString("error"))
        val other = IntentOutcome.of(settings, setOf("s"), before,
            { before.copy(windows = before.windows + "4:x:Popup") }, {})
        assertFalse(other.getBoolean("verified"))
    }

    @Test fun anUnresolvedTargetIsNeverVerified() {
        val reply = IntentOutcome.of(settings, emptySet(), home, { IntentScreen(setOf("9:b:B"), "9:b:B") }, {})
        assertFalse(reply.getBoolean("verified"))
        assertEquals("9:b:B", reply.getString("window"))
    }

    @Test fun aResolverOrChooserMayShowInEitherSystemPackage() {
        assertEquals(setOf("android", "com.android.intentresolver"), IntentOutcome.expectedPackages("android"))
        assertEquals(setOf("s"), IntentOutcome.expectedPackages("s"))
        assertTrue(IntentOutcome.expectedPackages(null).isEmpty())
    }

    @Test fun withoutAWindowListTheAnswerSaysItIsUnverified() {
        val reply = IntentOutcome.of(delete, installer, null, { null }, {})
        assertTrue(reply.getBoolean("ok"))
        assertFalse(reply.getBoolean("verified"))
    }
}
