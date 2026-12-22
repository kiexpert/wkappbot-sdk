package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CodeRouterTest {
    private var now = 1_000_000L
    private val flows = PendingCodeFlows({ now })
    private fun sms(text: String, pkg: String = "com.google.android.apps.messaging", title: String = "GitHub") = PendingCodeFlows.Notice(pkg, title, text)

    @Test fun aPendingGithubFlowConsumesTheCodeFromAnAllowlistedMessagingApp() {
        val f = flows.register("owner-a", "github")!!
        assertSame(f, flows.offer(sms("Your GitHub authentication code is 482913.")))
        assertEquals("482913", f.code); assertEquals("com.google.android.apps.messaging", f.source)
    }
    @Test fun aCodeWithNoPendingFlowIsIgnored() { assertNull(flows.offer(sms("Your GitHub code is 482913"))) }
    @Test fun anUnlistedSourceOrAnotherServiceNeverMatches() {
        val f = flows.register("o", "github")!!
        assertNull(flows.offer(sms("Your GitHub code is 482913", pkg = "com.evil.app")))
        assertNull(flows.offer(sms("Your Cloudflare code is 111222", title = "Cloudflare")))
        assertNull(f.code)
    }
    @Test fun eachCodeIsUsedOnceAndTheFlowExpires() {
        val a = flows.register("o", "github")!!; assertNotNull(flows.offer(sms("GitHub code 482913")))
        assertNull("a re-posted notification cannot fire a second time", flows.offer(sms("GitHub code 482913")))
        val b = flows.register("o", "github", ttlMs = 5_000)!!; now += 5_001
        assertNull(flows.offer(sms("GitHub code 998877"))); assertNull(b.code); assertEquals("482913", a.code)
    }
    @Test fun theCodeGoesToTheFlowThatWaitsForItsService() {
        val gh = flows.register("owner-a", "github")!!; val cf = flows.register("owner-b", "cloudflare")!!
        flows.offer(sms("Cloudflare verification 6543", title = "Cloudflare"))
        assertNull(gh.code); assertEquals("6543", cf.code)
    }
    @Test fun codeFormatsAndRedaction() {
        assertEquals("482913", PendingCodeFlows.extractCode("code 482913 expires"))
        assertEquals("AB12-CD34", PendingCodeFlows.extractCode("Your code: AB12-CD34"))
        assertNull(PendingCodeFlows.extractCode("call 123 or 123456789012"))
        assertEquals("******", PendingCodeFlows.redacted("482913")); assertEquals("none", PendingCodeFlows.redacted(null))
    }
    @Test fun awaitReturnsTheCodeWhenItArrivesAndNullOnTimeout() {
        val f = flows.register("o", "test")!!; val got = CountDownLatch(1); var code: String? = null
        Thread { code = flows.await(f, 5_000); got.countDown() }.start()
        Thread.sleep(150); flows.offer(PendingCodeFlows.Notice("kr.kivilab.appbot", "AppBot", "AppBot test code 135790"))
        assertTrue(got.await(5, TimeUnit.SECONDS)); assertEquals("135790", code)
        val g = flows.register("o", "github")!!; assertNull(flows.await(g, 200))
    }
    @Test fun anUnknownServiceOrTooManyFlowsAreRefused() {
        assertNull(flows.register("o", "paypal"))
        repeat(4) { assertNotNull(flows.register("o", "github")) }; assertNull(flows.register("o", "github"))
    }

    @Test fun theShellPackageIsAcceptedOnlyByDebuggableBuilds() {
        println("allowlist debug   = ${PendingCodeFlows.SOURCES + PendingCodeFlows.extraSourcesFor(true)}")
        println("allowlist release = ${PendingCodeFlows.SOURCES + PendingCodeFlows.extraSourcesFor(false)}")
        assertTrue("com.android.shell" in PendingCodeFlows.extraSourcesFor(true))
        assertTrue(PendingCodeFlows.extraSourcesFor(false).isEmpty()); assertFalse("com.android.shell" in PendingCodeFlows.SOURCES)
        assertTrue("kr.kivilab.appbot.debug" in PendingCodeFlows.extraSourcesFor(true))
        assertFalse("kr.kivilab.appbot.debug" in PendingCodeFlows.SOURCES + PendingCodeFlows.extraSourcesFor(false))
        val release = PendingCodeFlows({ now }, PendingCodeFlows.extraSourcesFor(false)); release.register("o", "github")
        assertNull(release.offer(PendingCodeFlows.Notice("com.android.shell", "GitHub", "Your GitHub code is 482913")))
        assertNull(release.offer(PendingCodeFlows.Notice("kr.kivilab.appbot.debug", "GitHub", "Your GitHub code is 482913")))
    }
}
