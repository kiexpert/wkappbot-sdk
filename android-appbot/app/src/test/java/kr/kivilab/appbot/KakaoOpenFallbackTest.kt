package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A refused off-screen launch of KakaoTalk leaves the main screen, and the owner's focus, alone. */
class KakaoOpenFallbackTest {
    private val denial = KakaoFocusRestorePolicy.classify("SecurityException",
        "Permission Denial: starting Intent { cmp=com.kakao.talk/.activity.LauncherActivity } from ProcessRecord{1a2b 77:kr.kivilab.appbot/u0a9} (pid=77, uid=10009) with launchDisplayId=4")

    @Test fun aRefusedLaunchOpensNothingUnlessAsked() {
        var opened = 0
        for (args in listOf(JSONObject(), JSONObject().put("fallback", false))) {
            assertFalse(KakaoTools.fallbackAsked(args))
            val out = JSONObject(KakaoTools.afterRefusal("refused", KakaoTools.fallbackAsked(args)) { opened++ })
            assertEquals("not requested", out.getString("fallback"))
            assertFalse(out.getBoolean("ok"))
        }
        assertEquals(0, opened)
        KakaoTools.afterRefusal("refused", KakaoTools.fallbackAsked(JSONObject().put("fallback", true))) { opened++ }
        assertEquals(1, opened)
    }

    @Test fun theRefusalKeepsItsContractAndNamesTheCause() {
        val out = JSONObject(KakaoTools.afterRefusal("SecurityException: Permission Denial ... with launchDisplayId=4",
            false, denial, previousFocus = "com.pickle.client") {})
        // The checked-in emulator script greps exactly these two values.
        assertEquals("offscreen_refused", out.getString("error"))
        assertTrue(out.getString("refusal").contains("launchDisplayId"))
        assertEquals("not requested", out.getString("fallback"))
        assertEquals("launch_display_denied", out.getString("reason"))
        assertEquals("SecurityException", out.getString("exception"))
        assertTrue(out.getString("explanation").contains("untrusted"))
        assertFalse("a refusal without fallback never names a previous app", out.has("previousFocus"))
    }

    @Test fun aFallbackRemembersThePreviousAppAndHowItComesBack() {
        val out = JSONObject(KakaoTools.afterRefusal("refused", true, denial, previousFocus = "com.pickle.client") {})
        assertEquals("opened on the main screen", out.getString("fallback"))
        assertEquals("com.pickle.client", out.getString("previousFocus"))
        assertTrue(out.getString("restore").contains("kakao_restore_focus"))
        assertTrue("the restore is opt-in on the read", out.getString("restore").contains("restoreFocus"))
        assertTrue(out.getString("restore").contains("180"))
        assertTrue("the awake lease cap is stated", out.getString("restore").contains("300"))
    }

    @Test fun aFallbackWithNoReadablePhoneFocusSaysSoInsteadOfInventingOne() {
        val out = JSONObject(KakaoTools.afterRefusal("refused", true, denial, previousFocus = null) {})
        assertEquals("opened on the main screen", out.getString("fallback"))
        assertTrue(out.isNull("previousFocus"))
        assertTrue(out.getString("restore").startsWith("none"))
    }

    @Test fun aFailedMainScreenLaunchIsReportedWithoutClaimingARestore() {
        val out = JSONObject(KakaoTools.afterRefusal("refused", true, denial, previousFocus = "com.pickle.client") {
            throw IllegalStateException("background activity start blocked")
        })
        assertTrue(out.getString("fallback").startsWith("main-screen launch failed"))
        assertFalse(out.has("restore"))
    }

    @Test fun onlyTheThreeKakaoReadsAreAdvertisedReadOnly() {
        assertEquals(setOf("kakao_rooms", "kakao_read", "kakao_files"), KakaoTools.READ_ONLY)
        assertTrue(KakaoTools.READ_ONLY.all { it in KakaoTools.NAMES })
        assertTrue("kakao_restore_focus moves the focus", "kakao_restore_focus" in KakaoTools.NAMES && "kakao_restore_focus" !in KakaoTools.READ_ONLY)
        assertTrue("kakao_open takes the focus on fallback", "kakao_open" !in KakaoTools.READ_ONLY)
    }
}
