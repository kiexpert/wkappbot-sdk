package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure rules: what a refused off-screen launch means and when a main-screen fallback gives the focus back. */
class KakaoFocusRestorePolicyTest {
    private val own = "kr.kivilab.appbot"
    private val kakao = "com.kakao.talk"
    private val pickle = "com.pickle.client"
    private val bank = "com.kbstar.kbbank"

    private fun w(display: Int, pkg: String?, focused: Boolean, application: Boolean = true) =
        KakaoFocusRestorePolicy.Window(display, pkg, application, focused)

    private fun snapshot(windows: List<KakaoFocusRestorePolicy.Window>, launchable: (String) -> Boolean = { true }): String? =
        KakaoFocusRestorePolicy.snapshot(windows, own, kakao, sensitive = { it == bank }, launchable = launchable)

    private fun verdict(previous: String?, windows: List<KakaoFocusRestorePolicy.Window>, locked: Boolean = false,
                        ageMs: Long = 1_000L, launchable: (String) -> Boolean = { true }) =
        KakaoFocusRestorePolicy.verdict(previous, kakao, windows, locked, ageMs, launchable = launchable)

    // ---- the refusal names its cause ----------------------------------------------------------------------------

    @Test fun aSecurityExceptionNamingLaunchDisplayIdIsTheUntrustedDisplayBoundary() {
        val real = "Permission Denial: starting Intent { act=android.intent.action.MAIN cmp=com.kakao.talk/.activity.LauncherActivity } " +
            "from ProcessRecord{1a2b3c 12345:kr.kivilab.appbot/u0a321} (pid=12345, uid=10321) with launchDisplayId=7"
        val info = KakaoFocusRestorePolicy.classify("SecurityException", real)
        assertEquals(KakaoFocusRestorePolicy.Failure.LAUNCH_DISPLAY_DENIED, info.failure)
        assertEquals("launch_display_denied", info.failure.wire)
        assertEquals("SecurityException", info.exception)
        val why = KakaoFocusRestorePolicy.explanation(info.failure)
        assertNotNull(why)
        assertTrue(why!!.contains("untrusted"))
        assertTrue(why.contains("setLaunchDisplayId"))
        assertTrue(why.contains("wkadb"))
    }

    @Test fun anotherSecurityExceptionIsStillNamedAndOrdinaryErrorsAreNotThisBoundary() {
        val other = KakaoFocusRestorePolicy.classify("SecurityException", "Permission Denial: not exported")
        assertEquals(KakaoFocusRestorePolicy.Failure.LAUNCH_REFUSED, other.failure)
        assertNotNull(KakaoFocusRestorePolicy.explanation(other.failure))
        val plain = KakaoFocusRestorePolicy.classify("IllegalStateException", "virtual display has no id")
        assertEquals(KakaoFocusRestorePolicy.Failure.OTHER, plain.failure)
        assertNull(KakaoFocusRestorePolicy.explanation(plain.failure))
        val outside = KakaoFocusRestorePolicy.classify("SecurityException",
            "Permission Denial: something else with launchDisplayId=4", duringLaunch = false)
        assertEquals("only the display-targeted startActivity is that boundary", KakaoFocusRestorePolicy.Failure.LAUNCH_REFUSED, outside.failure)
    }

    // ---- what is remembered before a fallback -------------------------------------------------------------------

    @Test fun theSingleLaunchableAppFocusedOnThePhoneIsRemembered() {
        val windows = listOf(w(0, pickle, focused = true), w(0, "com.android.systemui", focused = false),
            w(228, "com.google.android.youtube", focused = true))
        assertEquals(pickle, snapshot(windows))
    }

    @Test fun ownAppKakaoTalkFinancialAndUnlaunchableAppsAreNeverRemembered() {
        assertNull(snapshot(listOf(w(0, own, focused = true))))
        assertNull(snapshot(listOf(w(0, kakao, focused = true))))
        assertNull(snapshot(listOf(w(0, bank, focused = true))))
        assertNull(snapshot(listOf(w(0, pickle, focused = true)), launchable = { false }))
    }

    @Test fun ambiguousOrUnreadablePhoneFocusIsNotRemembered() {
        assertNull("no focused application", snapshot(listOf(w(0, pickle, focused = false), w(0, null, focused = false))))
        assertNull("focused window without a package", snapshot(listOf(w(0, null, focused = true))))
        assertNull("two different apps focused", snapshot(listOf(w(0, pickle, focused = true), w(0, "com.android.chrome", focused = true))))
        assertNull("only another display has focus", snapshot(listOf(w(228, pickle, focused = true))))
        assertNull("kakao plus unreadable focus", snapshot(listOf(w(0, kakao, focused = true), w(0, null, focused = true))))
    }

    @Test fun theSameAppFocusedTwiceOnThePhoneIsStillOneAnswer() {
        val windows = listOf(w(0, pickle, focused = true), w(0, pickle, focused = true))
        assertEquals(pickle, snapshot(windows))
    }

    @Test fun theHomeScreenIsRememberedOnlyWhenTheCallerCanBringItBack() {
        val launcher = "com.android.launcher3"
        assertEquals(launcher, snapshot(listOf(w(0, launcher, focused = true)), launchable = { it == launcher }))
        assertNull(snapshot(listOf(w(0, launcher, focused = true)), launchable = { false }))
    }

    @Test fun aReadGivesTheFocusBackOnlyWhenAskedAndSomethingIsRemembered() {
        assertFalse(KakaoFocusRestorePolicy.shouldRestoreAfterRead(restoreFocusRequested = false, hasPrevious = true))
        assertTrue(KakaoFocusRestorePolicy.shouldRestoreAfterRead(restoreFocusRequested = true, hasPrevious = true))
        assertFalse(KakaoFocusRestorePolicy.shouldRestoreAfterRead(restoreFocusRequested = true, hasPrevious = false))
        assertFalse(KakaoFocusRestorePolicy.shouldRestoreAfterRead(restoreFocusRequested = false, hasPrevious = false))
    }

    // ---- when the fallback gives the focus back -----------------------------------------------------------------

    @Test fun restoreOnlyWhileKakaoTalkStillOwnsThePhoneFocus() {
        val v = verdict(pickle, listOf(w(0, kakao, focused = true), w(228, "com.google.android.youtube", focused = true)))
        assertEquals(KakaoFocusRestorePolicy.Verdict.RESTORE, v)
        assertTrue(v.restore)
        assertEquals("restore", v.wire)
    }

    @Test fun theOwnerMovingOnIsNeverUndone() {
        val v = verdict(pickle, listOf(w(0, "com.android.chrome", focused = true)))
        assertEquals(KakaoFocusRestorePolicy.Verdict.OWNER_MOVED_ON, v)
        assertFalse(v.restore)
        val home = verdict(pickle, listOf(w(0, pickle, focused = true)))
        assertEquals(KakaoFocusRestorePolicy.Verdict.OWNER_MOVED_ON, home)
    }

    @Test fun lockScreenStaleFallbackAndMissingTargetAreRefused() {
        val kakaoFocused = listOf(w(0, kakao, focused = true))
        assertEquals(KakaoFocusRestorePolicy.Verdict.SCREEN_LOCKED, verdict(pickle, kakaoFocused, locked = true))
        assertEquals(KakaoFocusRestorePolicy.Verdict.TOO_OLD,
            verdict(pickle, kakaoFocused, ageMs = KakaoFocusRestorePolicy.AUTO_RESTORE_MAX_AGE_MS + 1))
        assertEquals(KakaoFocusRestorePolicy.Verdict.TOO_OLD, verdict(pickle, kakaoFocused, ageMs = -1))
        assertEquals(KakaoFocusRestorePolicy.Verdict.RESTORE,
            verdict(pickle, kakaoFocused, ageMs = KakaoFocusRestorePolicy.AUTO_RESTORE_MAX_AGE_MS))
        assertEquals(KakaoFocusRestorePolicy.Verdict.NO_PREVIOUS_FOCUS, verdict(null, kakaoFocused))
        assertEquals(KakaoFocusRestorePolicy.Verdict.NOTHING_TO_RESTORE, verdict(kakao, kakaoFocused))
        assertEquals(KakaoFocusRestorePolicy.Verdict.NOT_LAUNCHABLE, verdict(pickle, kakaoFocused, launchable = { false }))
    }

    @Test fun unreadablePhoneFocusIsNotGuessedAt() {
        assertEquals(KakaoFocusRestorePolicy.Verdict.FOCUS_UNREADABLE, verdict(pickle, emptyList()))
        assertEquals(KakaoFocusRestorePolicy.Verdict.FOCUS_UNREADABLE,
            verdict(pickle, listOf(w(0, null, focused = true))))
        assertEquals(KakaoFocusRestorePolicy.Verdict.FOCUS_UNREADABLE,
            verdict(pickle, listOf(w(0, kakao, focused = true), w(0, "com.android.chrome", focused = true))))
    }
}
