package kr.kivilab.appbot

import kr.kivilab.appbot.OwnerGitDeviceFlow.Page
import org.junit.Assert.*
import org.junit.Test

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

    @Test fun appToolsDoNotComeOverASignInInProgress() {
        val ledger = OwnerPromptLedger()
        assertFalse(ledger.inProgress())
        val id = ledger.raise()
        assertFalse(ledger.inProgress()) // only asked: bringing AppBot forward shows the request
        ledger.opened(id)
        assertTrue(ledger.inProgress())
        for (name in listOf("app_focus", "app_launch", "intent")) {
            val answer = org.json.JSONObject(AppLaunchTools.signInAnswer(name, true, "github_verification_pending")!!)
            assertEquals("owner_github_sign_in_in_progress", answer.getString("error"))
            assertEquals("github_verification_pending", answer.getString("phase"))
        }
        assertNull(AppLaunchTools.signInAnswer("app_list", true, "x"))
        assertNull(AppLaunchTools.signInAnswer("app_focus", false, "x"))
        ledger.end(id)
        assertFalse(ledger.inProgress())
    }

    @Test fun aLoopbackStandInMatchesOnlyItsOwnOrigin() {
        val web = "http://127.0.0.1:8099"
        assertEquals(Page.DEVICE_CODE, OwnerGitDeviceFlow.page("$web/login/device?step=code", web))
        assertEquals(Page.OTHER, OwnerGitDeviceFlow.page("http://127.0.0.1:8100/login/device", web))
        assertEquals(Page.OTHER, OwnerGitDeviceFlow.page("$web/login/device"))
        assertFalse(OwnerSignInPage.allows("$web/login/device"))
    }

    @Test fun noToolRunsWhileTheOwnerIsOnTheSignInPage() {
        OwnerSignInPage.closed()
        assertNull(OwnerSignInPage.refusal(1_000))
        OwnerSignInPage.opened(1_000)
        assertTrue(OwnerSignInPage.refusal(2_000)!!.startsWith("owner_github_sign_in_in_progress"))
        assertNull(OwnerSignInPage.refusal(1_000 + OwnerSignInPage.MAX_OPEN_MS))
        OwnerSignInPage.closed()
        assertNull(OwnerSignInPage.refusal(2_000))
    }

    @Test fun aFailedStartLeavesNoMarkAndAFlowReadsNothingWhileThePageIsOpen() {
        OwnerSignInPage.closed()
        assertFalse(OwnerSignInPage.open(1_000) { error("no activity") })
        assertNull(OwnerSignInPage.refusal(2_000))
        assertEquals("seen", OwnerSignInPage.unlessOpen(2_000) { "seen" })
        assertTrue(OwnerSignInPage.open(1_000) {})
        var reads = 0
        assertNull(OwnerSignInPage.unlessOpen(2_000) { reads++; "seen" })
        assertEquals(0, reads)
        OwnerSignInPage.closed()
        // the four flow readers are McpServer overrides, which do not run on the JVM
        val server = java.io.File("src/main/java/kr/kivilab/appbot/McpServer.kt").readText()
        for (line in listOf("flowRead { describeAim(", "flowRead { labelAt(", "override fun flowFront(): String? = flowRead {"))
            assertTrue(line, line in server)
        assertTrue("OwnerSignInPage.refusal(" in server.substringAfter("override fun flowAwait(").substringBefore("Thread.sleep("))
    }

    @Test fun theSignInPageStaysOnGithubOverHttps() {
        assertTrue(OwnerSignInPage.allows("https://github.com/login/device"))
        assertTrue(OwnerSignInPage.allows("https://github.com/sessions/two-factor/app"))
        for (other in listOf("http://github.com/login", "https://github.com.evil.test/", "https://evil.test/?u=https://github.com",
            "https://u@github.com/", "intent://github.com/#Intent;end", "file:///x", "javascript:alert(1)", ""))
            assertFalse(other, OwnerSignInPage.allows(other))
    }

    /** The page's isolation is in the manifest and in who may start it; neither runs on the JVM, so both are read. */
    @Test fun theSignInPageIsItsOwnProcessAndNotTheToolDrivenBrowser() {
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        val entry = manifest.substring(manifest.indexOf("android:name=\".OwnerSignInPageActivity\""))
            .substringBefore("/>")
        assertTrue("android:exported=\"false\"" in entry && "android:process=\":owner_signin\"" in entry)
        val page = java.io.File("src/main/java/kr/kivilab/appbot/OwnerSignInPageActivity.kt").readText()
        assertTrue("callingActivity?.className != OwnerGitEnrollmentActivity" in page)
        assertTrue("setDataDirectorySuffix(" in page)
        assertFalse("BrowserController." in page)
        for (name in listOf("BrowserController.kt", "BrowserTools.kt", "CdpAdapter.kt", "AppLaunchTools.kt"))
            assertFalse(name, "OwnerSignInPageActivity" in java.io.File("src/main/java/kr/kivilab/appbot/$name").readText())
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

    @Test fun signInPagesAreClassifiedOnTheSameOriginRule() {
        val id = "Iv1.app"
        assertEquals(OwnerGitDeviceFlow.SignInPage.LOGIN, OwnerGitDeviceFlow.signInPage("https://github.com/login", id))
        assertEquals(OwnerGitDeviceFlow.SignInPage.LOGIN, OwnerGitDeviceFlow.signInPage("https://github.com/login/?return_to=%2F", id))
        assertEquals(OwnerGitDeviceFlow.SignInPage.TWO_FACTOR, OwnerGitDeviceFlow.signInPage("https://github.com/sessions/two-factor/app", id))
        assertEquals(OwnerGitDeviceFlow.SignInPage.TWO_FACTOR, OwnerGitDeviceFlow.signInPage("https://github.com/sessions/verified-device", id))
        assertEquals(OwnerGitDeviceFlow.SignInPage.AUTHORIZE,
            OwnerGitDeviceFlow.signInPage("https://github.com/login/oauth/authorize?client_id=Iv1.app&state=x", id))
        assertEquals(OwnerGitDeviceFlow.SignInPage.AUTHORIZE,
            OwnerGitDeviceFlow.signInPage("https://github.com/login/device/confirmation", id))
        assertEquals(OwnerGitDeviceFlow.SignInPage.OTHER, OwnerGitDeviceFlow.signInPage("https://github.com/login/device/success", id))
        for (other in listOf(
            "http://github.com/login", "https://github.com.evil.test/login", "https://user@github.com/login",
            "https://github.com/login/device", "https://github.com/login/oauth/authorize?client_id=Iv1.other",
            "https://github.com/login/oauth/authorize", "https://github.com/login/oauth/authorize?client_id=",
            "https://github.com/sessions/two-factor-evil", "https://github.com/sessions", "about:blank", null,
        )) assertEquals(other.toString(), OwnerGitDeviceFlow.SignInPage.OTHER, OwnerGitDeviceFlow.signInPage(other, id))
        assertEquals(OwnerGitDeviceFlow.SignInPage.OTHER,
            OwnerGitDeviceFlow.signInPage("https://github.com/login/oauth/authorize?client_id=Iv1.app", ""))
    }

    @Test fun aPressIsMadeOnlyWhereTheRulesAllowIt() {
        val none = emptySet<OwnerGitDeviceFlow.Press>()
        val c = OwnerGitDeviceFlow.Press.CONTINUE
        val si = OwnerGitDeviceFlow.Press.SIGN_IN
        val au = OwnerGitDeviceFlow.Press.AUTHORIZE
        val dev = OwnerGitDeviceFlow.Page.DEVICE_CODE
        val other = OwnerGitDeviceFlow.Page.OTHER
        val login = OwnerGitDeviceFlow.SignInPage.LOGIN
        val authorize = OwnerGitDeviceFlow.SignInPage.AUTHORIZE
        val twoFactor = OwnerGitDeviceFlow.SignInPage.TWO_FACTOR
        val none2 = OwnerGitDeviceFlow.SignInPage.OTHER
        assertEquals(c, OwnerGitDeviceFlow.decide(dev, none2, true, none))
        assertNull(OwnerGitDeviceFlow.decide(dev, none2, false, none))
        assertNull(OwnerGitDeviceFlow.decide(dev, none2, true, setOf(c)))
        assertEquals(si, OwnerGitDeviceFlow.decide(other, login, false, none))
        assertNull(OwnerGitDeviceFlow.decide(other, login, true, setOf(si)))
        assertEquals(au, OwnerGitDeviceFlow.decide(other, authorize, true, none))
        assertNull(OwnerGitDeviceFlow.decide(other, authorize, false, none))
        for (filled in listOf(true, false)) {
            assertNull(OwnerGitDeviceFlow.decide(other, twoFactor, filled, none)) // two-factor: the owner's
            assertNull(OwnerGitDeviceFlow.decide(other, none2, filled, none))
        }
        assertNull(OwnerGitDeviceFlow.decide(OwnerGitDeviceFlow.Page.APPROVED, none2, true, none))
    }

    @Test fun pressScriptsAnswerOnlyAWordAndNeverReturnAValue() {
        val allowed = setOf("pressed", "not-ready", "no-code")
        val scripts = listOf(
            OwnerGitDeviceFlow.pressScript(OwnerGitDeviceFlow.Press.CONTINUE, "abcd-1234"),
            OwnerGitDeviceFlow.pressScript(OwnerGitDeviceFlow.Press.SIGN_IN),
            OwnerGitDeviceFlow.pressScript(OwnerGitDeviceFlow.Press.AUTHORIZE),
        )
        for (js in scripts) {
            for (m in Regex("return '([^']*)'").findAll(js)) assertTrue(m.groupValues[1], m.groupValues[1] in allowed)
            assertFalse(js.contains("value.length")) // a filled field is read for emptiness only
            assertFalse(Regex("return\\s+\\w+\\.value").containsMatchIn(js))
            assertFalse(js.contains("console") || js.contains("Log."))
        }
        assertTrue(scripts[0].contains("\"ABCD-1234\"") && scripts[0].contains("press('Continue')"))
        assertTrue(scripts[1].contains("login_field") && scripts[1].contains("'password'") && scripts[1].contains("press('Sign in')"))
        assertTrue(scripts[2].contains("press('Authorize',true)"))
    }

    @Test fun continueRefusesAnyCodeThisRunDidNotAskFor() {
        val refused = OwnerGitDeviceFlow.pressScript(OwnerGitDeviceFlow.Press.CONTINUE, "not a code")
        assertEquals("(function(){return 'no-code'})()", refused)
        assertFalse(refused.contains("click"))
        assertTrue(OwnerGitDeviceFlow.pressScript(OwnerGitDeviceFlow.Press.CONTINUE, "ABCD-1234").contains("held()"))
    }

    @Test fun aButtonThatIsNotThereOrStillDisabledIsAskedAgain() {
        for (press in OwnerGitDeviceFlow.Press.entries) {
            val js = OwnerGitDeviceFlow.pressScript(press, "ABCD-1234")
            assertTrue(js.contains("&&!els[i].disabled){els[i].click();return 'pressed'}}return 'not-ready'}"))
        }
    }

    // The box lookups and the read-back times come from pull request #1644.
    @Test fun theFillAndTheContinueCheckFindTheBoxesTheSameWay() {
        val fill = OwnerGitDeviceFlow.fillCodeScript("ABCD-1234")
        val press = OwnerGitDeviceFlow.pressScript(OwnerGitDeviceFlow.Press.CONTINUE, "ABCD-1234")
        fun lookup(js: String) = js.substring(js.indexOf("function codeBoxes"), js.indexOf("next.length===8?next:null}"))
        assertEquals(lookup(fill), lookup(press))
        for (way in listOf("[0,1,2,3,5,6,7,8].map(box)", "[0,1,2,3,4,5,6,7].map(box)", "input[name=\"user-code-'+i+'\"]", "input[data-next]"))
            assertTrue(way, way in lookup(fill))
    }

    @Test fun aFillIsReadBackThreeTimesAndAskedForTwentyFourSeconds() {
        val page = java.io.File("src/main/java/kr/kivilab/appbot/OwnerSignInPageActivity.kt").readText()
        assertTrue("longArrayOf(400L, 500L, 600L)" in page)
        assertTrue("FILL_ATTEMPTS = 60" in page && "FILL_WAIT_MS = 400L" in page)
    }

    @Test fun pressAnswersAreReadAsWords() {
        assertEquals("pressed", OwnerGitDeviceFlow.answer("\"pressed\""))
        assertEquals("not-ready", OwnerGitDeviceFlow.answer("\"not-ready\""))
        assertEquals("", OwnerGitDeviceFlow.answer(null))
    }

    @Test fun theAutofillHooksAreOnTheSignInPageAndItsWindowStaysSecure() {
        val page = java.io.File("src/main/java/kr/kivilab/appbot/OwnerSignInPageActivity.kt").readText()
        assertTrue("View.IMPORTANT_FOR_AUTOFILL_YES" in page)
        assertTrue("getSystemService(AutofillManager::class.java)?.commit()" in page)
        assertTrue("FLAG_SECURE" in page)
        assertTrue("callingActivity?.className != OwnerGitEnrollmentActivity" in page)
        assertFalse("EditText" in page) // the app shows no field of its own for the password
    }
}
