package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class InAppIntentRouteTest {
    private val view = "android.intent.action.VIEW"
    @Test fun aWebPageViewOpensInsideAppBot() {
        assertEquals("https://claude.ai/settings/capabilities", InAppIntentRoute.inAppUrl(view, "https://claude.ai/settings/capabilities", null))
        assertEquals("http://example.com/a?b=1", InAppIntentRoute.inAppUrl(view, "http://example.com/a?b=1", JSONObject()))
        assertEquals("https://example.com", InAppIntentRoute.inAppUrl(view, "HTTPS://example.com".replace("HTTPS", "https"), null))
    }
    @Test fun nonWebIntentsKeepTheOutsideAppRoad() {
        assertNull(InAppIntentRoute.inAppUrl("android.intent.action.DIAL", "tel:+821012345678", null))
        assertNull(InAppIntentRoute.inAppUrl(view, "tel:+821012345678", null))
        assertNull(InAppIntentRoute.inAppUrl(view, "geo:37.5,127.0", null))
        assertNull(InAppIntentRoute.inAppUrl("android.intent.action.SEND", "https://example.com", null))
        assertNull(InAppIntentRoute.inAppUrl(view, "", null))
    }
    @Test fun unsafeOrMalformedWebTargetsAreNotOpenedInApp() {
        for (u in listOf("file:///sdcard/x", "javascript:alert(1)", "intent://x#Intent;end", "https://u:p@example.com/", "https://", "https://a.test/x y", "content://x/y"))
            assertNull(u, InAppIntentRoute.inAppUrl(view, u, null))
    }
    @Test fun externalExtraForcesTheOutsideRoadForAWebUrl() {
        assertNull(InAppIntentRoute.inAppUrl(view, "https://example.com", JSONObject().put("external", "true")))
        assertEquals("https://example.com", InAppIntentRoute.inAppUrl(view, "https://example.com", JSONObject().put("external", "false")))
    }
    @Test fun fireIntentTakesTheInAppRoadBeforeStartingAnOutsideActivity() {
        val src = File("src/main/java/kr/kivilab/appbot/AppLaunchTools.kt").readText()
        val fire = src.indexOf("private fun fireIntent")
        val route = src.indexOf("InAppIntentRoute.inAppUrl(action", fire)
        val outside = src.indexOf("ctx.startActivity(intent)", fire)
        assertTrue("route=$route outside=$outside", route in fire until outside)
        assertTrue(src.contains("BrowserController.needHuman(ctx"))
    }
}
