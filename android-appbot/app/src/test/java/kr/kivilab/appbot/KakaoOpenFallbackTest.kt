package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A refused off-screen launch of KakaoTalk leaves the main screen, and the owner's focus, alone. */
class KakaoOpenFallbackTest {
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
}
