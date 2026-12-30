package kr.kivilab.appbot

import kr.kivilab.appbot.OwnerSignInCode.Kind
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class OwnerSignInCodeTest {
    private val src = "src/main/java/kr/kivilab/appbot/"

    @Test fun pageKindsByPathAndByField() {
        assertEquals(Kind.TEXT_MESSAGE_CODE, OwnerSignInCode.kindOf("/sessions/two-factor/sms", "none"))
        assertEquals(Kind.AUTHENTICATOR_APP_CODE, OwnerSignInCode.kindOf("/sessions/two-factor/app/", "none"))
        assertEquals(Kind.GITHUB_MOBILE_APPROVAL, OwnerSignInCode.kindOf("/sessions/two-factor/mobile", "none"))
        assertEquals(Kind.PASSKEY, OwnerSignInCode.kindOf("/sessions/two-factor/webauthn", "none"))
        assertEquals(Kind.TEXT_MESSAGE_CODE, OwnerSignInCode.kindOf("/sessions/two-factor/code", "otp-sms"))
        assertEquals(Kind.AUTHENTICATOR_APP_CODE, OwnerSignInCode.kindOf("/sessions/two-factor/code", "otp"))
        assertEquals(Kind.UNKNOWN, OwnerSignInCode.kindOf("/sessions/two-factor/recovery", "none"))
        assertEquals(Kind.UNKNOWN, OwnerSignInCode.kindOf("/login/device", "otp-sms"))
        assertEquals(Kind.UNKNOWN, OwnerSignInCode.kindOf(null, "otp-sms"))
    }

    @Test fun theMailedNewDeviceCodePageIsACodePage() {
        assertTrue(OwnerSignInCode.isCodePath("/sessions/verified-device"))
        assertTrue(OwnerSignInCode.isCodePath("/sessions/two-factor/sms"))
        assertFalse(OwnerSignInCode.isCodePath("/login/device"))
        assertEquals(Kind.TEXT_MESSAGE_CODE, OwnerSignInCode.kindOf("/sessions/verified-device", "otp"))
    }

    @Test fun theSignInPagesFlowWinsOverAnOlderWaiter() {
        val flows = PendingCodeFlows({ 1_000L })
        val older = flows.register("some-tool", "github")!!
        val page = flows.register("owner-signin", "github", first = true)!!
        val notice = PendingCodeFlows.Notice("com.google.android.gm", "GitHub", "Your GitHub verification code is 482913")
        assertSame(page, flows.offer(notice))
        assertNull(older.code)
    }

    @Test fun aWaitThatEndedWithoutACodeLetsThePageAskAgain() {
        val bridge = File(src + "OwnerSignInCodeBridge.kt").readText()
        val branch = bridge.substring(bridge.indexOf("WHAT_REFUSED, OwnerSignInCode.WHAT_BUSY"))
        assertTrue(branch.substringBefore("unbind(c)").contains("c.started = false"))
    }

    @Test fun aDroppedSignInFlowTakesNoLaterCode() {
        val flows = PendingCodeFlows({ 1_000L })
        val page = SignInCodeFlows(flows)
        val left = page.open("run-1")!!
        val tool = flows.register("some-tool", "github")!!
        page.drop("run-1")
        assertSame(tool, flows.offer(PendingCodeFlows.Notice("com.google.android.gm", "GitHub", "Your GitHub code is 482913")))
        assertNull(left.code)
    }

    @Test fun aNewSignInFlowReplacesTheOlderOne() {
        val flows = PendingCodeFlows({ 1_000L })
        val page = SignInCodeFlows(flows)
        val older = page.open("run-1")!!
        val newer = page.open("run-2")!!
        assertEquals(1, flows.pending())
        assertSame(newer, flows.offer(PendingCodeFlows.Notice("com.google.android.gm", "GitHub", "Your GitHub code is 482913")))
        assertNull(older.code)
    }

    @Test fun theTraceHidesNamesDigitsAndAddresses() {
        assertEquals("/orgs/[hidden]/sso", OwnerSignInTrace.path("/orgs/someone/sso?x=1"))
        assertEquals("/sessions/two-factor/app", OwnerSignInTrace.path("/sessions/two-factor/app"))
        assertEquals("[off-site]", OwnerSignInTrace.path(null))
        assertEquals("[hidden]", OwnerSignInTrace.label("Send to +82 10 1234"))
        assertEquals("[hidden]", OwnerSignInTrace.label("who@example.com"))
        assertEquals("Continue as [hidden]", OwnerSignInTrace.label("Continue  as somebody"))
        assertEquals("buttons: \"Authorize app\" (disabled), \"[hidden]\"",
            OwnerSignInTrace.buttonsLine("\"[[\\\"Authorize app\\\",true],[\\\"code 123456\\\",false]]\""))
        OwnerSignInTrace.add("r1", "a"); OwnerSignInTrace.add("r1", "a"); OwnerSignInTrace.add("r1", "b")
        assertEquals(listOf("a", "b"), OwnerSignInTrace.last())
        OwnerSignInTrace.add("r2", "c")
        assertEquals(listOf("c"), OwnerSignInTrace.last())
        assertFalse(OwnerSignInTrace.buttonsScript().contains("input[name"))
    }

    @Test fun aPageOffGithubIsNeverClassified() {
        val url = "https://evil.test/sessions/two-factor/sms"
        assertNull(OwnerGitDeviceFlow.pathOn(url, GitHubEndpoints.DEFAULT.web))
        assertEquals(Kind.UNKNOWN, OwnerSignInCode.kindOf(OwnerGitDeviceFlow.pathOn(url, GitHubEndpoints.DEFAULT.web), "otp-sms"))
    }

    @Test fun fillTypesOnlyDigitsAndNeverClicksOrSubmits() {
        val js = OwnerSignInCode.fillCodeScript("482913")
        assertTrue(js.contains("\"482913\""))
        assertTrue(js.contains("input[name=\"otp\"]"))
        assertTrue(js.contains("e.value===\"482913\"?'filled':'already'"))
        for (forbidden in listOf(".click(", "submit", "requestSubmit", "MouseEvent", "KeyboardEvent", "form"))
            assertFalse("fill script must never do: $forbidden", js.contains(forbidden))
        for (bad in listOf("", "12ab34", "123", "1234567890", "1234\");alert(1);(\"")) {
            assertEquals(bad, "(function(){return 'no-code'})()", OwnerSignInCode.fillCodeScript(bad))
        }
    }

    @Test fun onlyTheVerifyAndSendScriptsPressAButton() {
        assertEquals(1, Regex("\\.click\\(\\)").findAll(OwnerSignInCode.verifyScript()).count())
        assertEquals(1, Regex("\\.click\\(\\)").findAll(OwnerSignInCode.sendScript()).count())
        assertFalse(OwnerSignInCode.probeScript().contains(".click("))
        assertFalse(OwnerSignInCode.noticeScript("x").contains(".click("))
    }

    @Test fun theNoticeNamesTheSettingAndCarriesNoCode() {
        val js = OwnerSignInCode.noticeScript(OwnerSignInCode.NOTICE_NO_ACCESS)
        assertTrue(js.contains("알림 접근"))
        assertFalse(js.contains("482913"))
        assertEquals(7, setOf(OwnerSignInCode.WHAT_START, OwnerSignInCode.WHAT_STARTED, OwnerSignInCode.WHAT_NO_ACCESS,
            OwnerSignInCode.WHAT_BUSY, OwnerSignInCode.WHAT_REFUSED, OwnerSignInCode.WHAT_CODE, OwnerSignInCode.WHAT_TIMEOUT).size)
    }

    @Test fun aRunAsksOnceAndReceivesOneCodeEver() {
        var now = 1_000L
        var n = 0
        val runs = SignInCodeRuns(clock = { now }, newToken = { "run-${++n}" })
        val t = runs.issue()
        assertFalse(runs.begin(null)); assertFalse(runs.begin("unknown"))
        assertTrue(runs.begin(t))
        assertFalse("one request in flight", runs.begin(t))
        runs.finish(t, deliveredCode = false)
        assertTrue("a request that got no code may ask again", runs.begin(t))
        runs.finish(t, deliveredCode = true)
        assertFalse("one code per run, ever", runs.begin(t))
    }

    @Test fun aRunExpiresWithTheOpenPage() {
        var now = 1_000L
        val runs = SignInCodeRuns(clock = { now }, newToken = { "r" })
        val t = runs.issue()
        now += OwnerSignInPage.MAX_OPEN_MS
        assertFalse(runs.begin(t))
    }

    @Test fun theBridgeIsNotExportedAndNoToolReachesIt() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val entry = manifest.substring(manifest.indexOf("android:name=\".OwnerSignInCodeService\""))
            .substringBefore("/>")
        assertTrue("android:exported=\"false\"" in entry)
        val server = File(src + "McpServer.kt").readText()
        assertFalse("no MCP tool may read a code through the bridge", server.contains("OwnerSignInCode"))
    }

    @Test fun theBridgeNeverLogsACodeUnredacted() {
        for (name in listOf("OwnerSignInCodeBridge.kt", "OwnerSignInCode.kt")) {
            for (line in File(src + name).readLines()) {
                if (line.contains("Log.")) assertTrue("$name: $line", line.contains("redacted(") || !line.contains("code"))
            }
        }
    }

    @Test fun thePageSeamIsOneBridgeCallAndKeepsItsGuards() {
        val page = File(src + "OwnerSignInPageActivity.kt").readText()
        assertTrue("OwnerSignInCodeBridge.pageArrived(this, view, url, web)" in page)
        assertTrue("OwnerSignInCodeBridge.pageClosed()" in page)
        assertTrue("callingActivity?.className != OwnerGitEnrollmentActivity" in page)
        assertTrue("FLAG_SECURE" in page)
        assertFalse("BrowserController." in page)
    }

    @Test fun thePermissionPageNeverLeavesTheAppOnAndroid9AndLater() {
        val enrollment = File(src + "OwnerGitEnrollmentActivity.kt").readText()
        assertFalse("the permission page is not sent to the outside browser", enrollment.contains("openExternal(\"https://github.com/settings/apps"))
        assertTrue("openExternal(GITHUB_PERMISSIONS)" in enrollment)
        assertTrue("if (Build.VERSION.SDK_INT < 28) { openExternal(GITHUB_PERMISSIONS); return }" in enrollment)
        assertTrue("external.visibility = if (Build.VERSION.SDK_INT < 28) View.VISIBLE else View.GONE" in enrollment)
    }
}
