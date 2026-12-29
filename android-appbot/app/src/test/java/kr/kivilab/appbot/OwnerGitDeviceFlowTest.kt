package kr.kivilab.appbot

import kr.kivilab.appbot.OwnerGitDeviceFlow.Page
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class OwnerGitDeviceFlowTest {
    @Test fun onlyHttpsGithubComDevicePagesMatch() {
        assertEquals(Page.DEVICE_CODE, OwnerGitDeviceFlow.page("https://github.com/login/device"))
        assertEquals(Page.DEVICE_CODE, OwnerGitDeviceFlow.page("https://github.com/login/device/"))
        assertEquals(Page.DEVICE_CODE, OwnerGitDeviceFlow.page("https://github.com/login/device?return_to=%2F"))
        assertEquals(Page.APPROVED, OwnerGitDeviceFlow.page("https://github.com/login/device/success"))
        assertEquals(Page.APPROVED, OwnerGitDeviceFlow.page("https://github.com/login/device/success/"))
        assertEquals(Page.APPROVED, OwnerGitDeviceFlow.page("https://github.com/login/device/success?done=1"))
        for (other in listOf(
            "http://github.com/login/device/success",
            "https://github.com.evil.test/login/device/success",
            "https://user@github.com/login/device/success",
            "https://github.com/login/device/success/extra",
            "https://github.com/login/oauth/authorize?client_id=x",
            "https://github.com/login",
            "about:blank", "", null, "not a url",
        )) assertEquals(other.toString(), Page.OTHER, OwnerGitDeviceFlow.page(other))
    }

    @Test fun fillScriptTypesAndFocusesTheCodeFieldAndNeverClicksOrSubmits() {
        val js = OwnerGitDeviceFlow.fillCodeScript(" abc1-234d ")
        assertTrue(js.contains("\"ABC1-234D\""))
        assertTrue(js.contains("getElementById('user-code')"))
        assertTrue(js.contains("input[name=\"user_code\"]"))
        assertTrue(js.contains("focus()"))
        assertTrue(js.contains("Event('input'"))
        assertTrue(js.contains("Event('change'"))
        for (forbidden in listOf(".click(", "submit", "requestSubmit", "MouseEvent", "KeyboardEvent", "form"))
            assertFalse("fill script must never do: $forbidden", js.contains(forbidden))
        val refused = OwnerGitDeviceFlow.fillCodeScript("not a device code")
        assertEquals("(function(){return 'no-code'})()", refused)
        assertFalse(refused.contains("not a device code"))
    }

    @Test fun clipboardCopyIsNormalisedAndNonCodesAreRefused() {
        assertEquals("ABC1-234D", OwnerGitDeviceFlow.clipboardCode(" abc1-234d "))
        for (bad in listOf(null, "", "ABC1-234", "ABC1-23456", "ABC1 234D", "ABC1-234D;", "1234_5678"))
            assertNull(bad, OwnerGitDeviceFlow.clipboardCode(bad))
    }

    @Test fun maskedAndRedactedMessagesNeverCarryTheWholeCode() {
        assertEquals("AB••-••4D", OwnerGitDeviceFlow.masked("abc1-234d"))
        assertEquals("••••-••••", OwnerGitDeviceFlow.masked(null))
        assertEquals("••••-••••", OwnerGitDeviceFlow.masked("not a code"))
        val masked = OwnerGitDeviceFlow.masked("ABC1-234D")
        assertFalse(masked.contains("ABC1-234D"))
        assertEquals("copied AB••-••4D ok", OwnerGitDeviceFlow.redact("copied ABC1-234D ok", "abc1-234d"))
        assertEquals("copied AB••-••4D AB••-••4D", OwnerGitDeviceFlow.redact("copied ABC1-234D ABC1-234D", "ABC1-234D"))
        assertEquals("nothing to redact", OwnerGitDeviceFlow.redact("nothing to redact", null))
    }

    @Test fun inAppBrowserComesBeforeTheExternalFallbackAndTheApprovalWakesThePoll() {
        val activity = File("src/main/java/kr/kivilab/appbot/OwnerGitEnrollmentActivity.kt").readText()
        val inApp = activity.indexOf("BrowserController.openOwnerGitDevice(")
        val fallback = activity.indexOf("if (!opened) openExternal")
        assertTrue("in-app browser first, external browser only as fallback", inApp in 0 until fallback)
        assertTrue(activity.contains("if (!opened) openExternal(GitHubOwnerAuth.VERIFY_URL)"))
        assertTrue(activity.contains("GitHubOwnerPrompt.openOwnerScreen(applicationContext)"))
        assertTrue(activity.contains("pollWake?.countDown()"))
        assertTrue(activity.contains("::waitOrWake"))
        assertTrue(activity.contains("copyCodeToClipboard(challenge.code)"))
        val browser = File("src/main/java/kr/kivilab/appbot/BrowserController.kt").readText()
        assertTrue(browser.contains("OwnerGitDeviceFlow.page(url)"))
        assertTrue(browser.contains("OwnerGitDeviceFlow.fillCodeScript("))
    }

    @Test fun theSignInNotificationOpensTheEnrollmentScreenDirectly() {
        val prompt = File("src/main/java/kr/kivilab/appbot/GitHubOwnerPrompt.kt").readText()
        assertFalse(prompt.contains("MainActivity::class.java"))
        val pending = prompt.indexOf("PendingIntent.getActivity")
        assertTrue(pending >= 0)
        assertTrue(prompt.contains("OwnerGitEnrollmentActivity::class.java"))
        val request = prompt.indexOf("notifyOwner(app, \"앱봇에서 GitHub 연결\"")
        assertTrue(request >= 0)
        assertTrue(prompt.substring(request, request + 260).contains("OwnerGitEnrollmentActivity::class.java"))
    }
}
