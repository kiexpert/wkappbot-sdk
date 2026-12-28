package kr.kivilab.appbot

import kr.kivilab.appbot.WkadbPolicy.State
import kr.kivilab.appbot.WkadbPolicy.SwitchActor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WkadbPolicyTest {
    private class Memory : WkadbSwitchStore {
        override var enabled = false
        override var generation = 0L
        override fun write(enabled: Boolean, generation: Long) { this.enabled = enabled; this.generation = generation }
    }

    private val ready = WkadbPolicy.ShizukuFacts(installed = true, running = true, permissionGranted = true)

    @Test fun defaultIsOffAndStatusSaysOwnerOptInOff() {
        val json = JSONObject(WkadbPolicy.statusJson(enabled = false, sdkInt = 34))
        assertTrue(json.getBoolean("ok"))
        assertEquals("wkadb", json.getString("feature"))
        assertFalse(json.getBoolean("enabled"))
        assertEquals("disabled", json.getString("state"))
        assertEquals("owner_opt_in_off", json.getString("reason"))
        assertEquals("AppBot 홈 > 고급 설정 > 개발툴 > wkadb", json.getString("optInPath"))
        assertEquals("AppBot 홈 > 고급 설정 > 개발툴 > wkadb", json.getJSONObject("ownerSwitch").getString("where"))
        assertFalse(json.getJSONObject("ownerSwitch").getBoolean("writableByTools"))
    }

    @Test fun noToolIntentOrOtherBroadcastCanTurnTheSwitchOn() {
        val store = Memory()
        val sw = WkadbOwnerSwitch(store)
        for (actor in listOf(SwitchActor.MCP_TOOL, SwitchActor.INTENT, SwitchActor.NOTIFICATION)) {
            assertEquals("owner_only", sw.enable(actor, State.READY)?.code)
            assertFalse(sw.enabled)
            assertEquals(0L, sw.generation)
        }
        assertNull(sw.enable(SwitchActor.OWNER, State.READY))
        assertTrue(sw.enabled)
        assertEquals(1L, sw.generation)
    }

    @Test fun ownerEnableNeedsTheReadyState() {
        fun code(state: State) = WkadbOwnerSwitch(Memory()).enable(SwitchActor.OWNER, state)?.code
        assertNull(code(State.READY))
        assertEquals("shizuku_not_installed", code(State.SHIZUKU_MISSING))
        assertEquals("shizuku_not_running", code(State.SHIZUKU_STOPPED))
        assertEquals("shizuku_permission_required", code(State.PERMISSION_REQUIRED))
        assertEquals("reboot_expired", code(State.REBOOT_EXPIRED))
        assertEquals("owner_opt_in_off", code(State.DISABLED))

        val store = Memory()
        val sw = WkadbOwnerSwitch(store)
        assertNotNull(sw.enable(SwitchActor.OWNER, State.SHIZUKU_MISSING))
        assertFalse(sw.enabled)
        assertEquals(0L, sw.generation)
    }

    @Test fun generationMovesOnEveryChangeAndInvalidatesInFlightCalls() {
        val store = Memory()
        val sw = WkadbOwnerSwitch(store)
        assertNull(sw.enable(SwitchActor.OWNER, State.READY))
        val first = sw.generation
        assertTrue(sw.stillValid(first))
        assertEquals("owner_only", sw.disable(SwitchActor.MCP_TOOL)?.code)
        assertTrue(sw.stillValid(first))
        assertNull(sw.disable(SwitchActor.NOTIFICATION)) // the ongoing notification's "끄기" action
        assertFalse(sw.enabled)
        assertFalse(sw.stillValid(first))
        assertTrue(store.generation > first)
        val off = sw.generation
        assertNull(sw.enable(SwitchActor.OWNER, State.READY))
        assertTrue(sw.enabled)
        assertFalse(sw.stillValid(off))
        assertTrue(sw.stillValid(sw.generation))
        assertEquals("owner_only", sw.disable(SwitchActor.INTENT)?.code)
        assertTrue(sw.enabled)
    }

    @Test fun createArgumentsUseDefaultsAndRefuseOutOfRangeInsteadOfClamping() {
        val (defaults, noError) = WkadbPolicy.createRequest()
        assertNull(noError)
        assertEquals(WkadbPolicy.CreateRequest(1080, 1920, 420, 300), defaults)

        val (min, minError) = WkadbPolicy.createRequest(mapOf("width" to 480, "height" to 480, "dpi" to 120, "ttlSec" to 30))
        assertNull(minError)
        assertEquals(480, min!!.width); assertEquals(480, min.height); assertEquals(120, min.dpi); assertEquals(30, min.ttlSec)

        val (max, maxError) = WkadbPolicy.createRequest(mapOf("width" to 2560, "height" to 2560, "dpi" to 640, "ttlSec" to 900))
        assertNull(maxError)
        assertEquals(2560, max!!.width); assertEquals(2560, max.height); assertEquals(640, max.dpi); assertEquals(900, max.ttlSec)

        assertEquals("invalid_size", WkadbPolicy.createRequest(mapOf("width" to 479)).second?.code)
        assertEquals("invalid_size", WkadbPolicy.createRequest(mapOf("height" to 2561)).second?.code)
        assertEquals("invalid_dpi", WkadbPolicy.createRequest(mapOf("dpi" to 119)).second?.code)
        assertEquals("invalid_dpi", WkadbPolicy.createRequest(mapOf("dpi" to 641)).second?.code)
        assertEquals("invalid_ttl", WkadbPolicy.createRequest(mapOf("ttlSec" to 29)).second?.code)
        assertEquals("invalid_ttl", WkadbPolicy.createRequest(mapOf("ttlSec" to 901)).second?.code)
        assertEquals("invalid_size", WkadbPolicy.createRequest(mapOf("width" to "1080")).second?.code)
        assertEquals("invalid_ttl", WkadbPolicy.createRequest(mapOf("ttlSec" to 300.5)).second?.code)
        assertEquals("invalid_arguments", WkadbPolicy.createRequest(mapOf("displayId" to 0)).second?.code)
        assertEquals("invalid_arguments", WkadbPolicy.createRequest(mapOf("extra" to true)).second?.code)
    }

    @Test fun displayFlagsAreTrustedAndNeverUnlockOrBypassSecure() {
        assertNull(WkadbPolicy.displayFlags(32))
        assertTrue(WkadbPolicy.flagNames(32).isEmpty())

        val f33 = WkadbPolicy.displayFlags(33)!!
        assertTrue((f33 and WkadbPolicy.FLAG_TRUSTED) != 0)
        assertTrue((f33 and WkadbPolicy.FLAG_OWN_CONTENT_ONLY) != 0)
        assertTrue((f33 and WkadbPolicy.FLAG_DESTROY_CONTENT_ON_REMOVAL) != 0)
        assertEquals(0, f33 and WkadbPolicy.FLAG_OWN_FOCUS)
        assertEquals(0, f33 and WkadbPolicy.FORBIDDEN_FLAGS)

        val f34 = WkadbPolicy.displayFlags(34)!!
        assertTrue((f34 and WkadbPolicy.FLAG_OWN_FOCUS) != 0)
        assertEquals(0, f34 and WkadbPolicy.FORBIDDEN_FLAGS)
        val f35 = WkadbPolicy.displayFlags(35)!!
        assertTrue((f35 and WkadbPolicy.FLAG_OWN_FOCUS) != 0)
        assertEquals(0, f35 and WkadbPolicy.FORBIDDEN_FLAGS)

        assertTrue(WkadbPolicy.flagNames(34).contains("TRUSTED"))
        assertTrue(WkadbPolicy.flagNames(34).contains("OWN_FOCUS"))
        assertFalse(WkadbPolicy.flagNames(33).contains("OWN_FOCUS"))
        for (bad in listOf("ALWAYS_UNLOCKED", "SECURE", "PRESENTATION", "AUTO_MIRROR")) {
            assertFalse(WkadbPolicy.flagNames(33).contains(bad))
            assertFalse(WkadbPolicy.flagNames(34).contains(bad))
            assertFalse(WkadbPolicy.flagNames(35).contains(bad))
        }
    }

    @Test fun createPreflightChecksOptInSdkSafetyLimitsAndShellUid() {
        fun code(
            enabled: Boolean = true,
            sdk: Int = 34,
            facts: WkadbPolicy.ShizukuFacts = ready,
            rebootExpired: Boolean = false,
            uid: Int? = 2000,
            trusted: Boolean = true,
            locked: Boolean = false,
            finance: Boolean = false,
            active: Int = 0,
            play: Boolean = false,
        ) = WkadbPolicy.createRefusal(enabled, sdk, facts, rebootExpired, uid, trusted, locked, finance, active, play)?.code

        assertNull(code())
        assertEquals("owner_opt_in_off", code(enabled = false))
        assertEquals("unsupported", code(play = true))
        assertEquals("unsupported_sdk", code(sdk = 32))
        assertEquals("financial_app_foreground", code(finance = true))
        assertEquals("screen_locked", code(locked = true))
        assertEquals("shizuku_not_installed", code(facts = WkadbPolicy.ShizukuFacts()))
        assertEquals("shizuku_not_running", code(facts = WkadbPolicy.ShizukuFacts(true, false, true)))
        assertEquals("shizuku_permission_required", code(facts = WkadbPolicy.ShizukuFacts(true, true, false)))
        assertEquals("reboot_expired", code(rebootExpired = true))
        assertEquals("display_limit_reached", code(active = 1))
        assertEquals("shell_service_disconnected", code(uid = null))
        assertEquals("shell_uid_required", code(uid = 0))
        assertEquals("trusted_display_permission_denied", code(trusted = false))
    }

    @Test fun financialAppsAreDetectedAndRefusedAsCreateContextOrLaunchTarget() {
        val blocked = listOf("com.kiwoom.hero4", "com.kakaobank.channel", "com.kbstar.kbbank", "com.shinhan.sbanking",
            "com.wooribank.smart.npib", "com.hanabank.ebk.channel.android.hananbank", "com.truefriend.neoswisch", "viva.republica.toss")
        for (p in blocked) assertTrue(p, WkadbPolicy.looksFinancial(p))
        assertTrue(WkadbPolicy.looksFinancial("com.example.app", "국민은행"))
        assertTrue(WkadbPolicy.looksFinancial("com.example.app", "미래에셋증권"))
        assertTrue(WkadbPolicy.looksFinancial("com.example.app", "KB Card"))
        assertTrue(WkadbPolicy.looksFinancial("org.example.finance"))
        for (p in listOf("com.android.settings", "com.pickle.client", "com.kakao.talk", "com.android.chrome")) {
            assertFalse(p, WkadbPolicy.looksFinancial(p))
        }

        assertEquals("sensitive_app_refused", WkadbPolicy.launchRefusal(true, 42, setOf(42), "com.kakaobank.channel")?.code)
        assertNull(WkadbPolicy.launchRefusal(true, 42, setOf(42), "com.android.settings"))
    }

    @Test fun financialForegroundGetsWarningAdviceAndBlocksCreate() {
        val fin = WkadbPolicy.sensitiveStatus("com.kakaobank.channel", virtualPackages = listOf("com.android.settings"))
        assertEquals(WkadbPolicy.FINANCIAL_WARNING, fin.financialWarning)
        assertEquals(WkadbPolicy.FINANCE_ADVICE, fin.advice)
        assertFalse(fin.virtualDisplayHasFinance)
        assertEquals("financial_app_foreground",
            WkadbPolicy.createRefusal(true, 34, ready, financialForeground = true, shellUid = 2000, trustedDisplayGranted = true)?.code)

        val virtual = WkadbPolicy.sensitiveStatus("com.android.settings", virtualPackages = listOf("viva.republica.toss"))
        assertNull(virtual.financialWarning)
        assertTrue(virtual.virtualDisplayHasFinance)

        val clean = WkadbPolicy.sensitiveStatus("com.android.settings")
        assertNull(clean.financialWarning)
        assertNull(clean.advice)
        assertFalse(clean.virtualDisplayHasFinance)
    }

    @Test fun onlyLoopbackHostsAreAllowed() {
        for (ok in listOf("127.0.0.1", "::1", "localhost", "LOCALHOST")) assertTrue(ok, WkadbPolicy.isLoopbackAllowed(ok))
        for (bad in listOf(null, "", "127.0.0.2", "0.0.0.0", "::", "192.168.0.5", "10.0.0.1", "localhost.evil.com",
            "127.0.0.1 ", " 127.0.0.1", "127.0.0.1:5555", "example.com", "::ffff:127.0.0.1")) {
            assertFalse(bad ?: "null", WkadbPolicy.isLoopbackAllowed(bad))
        }
        assertEquals("127.0.0.1:5555", WkadbPolicy.loopbackEndpoint(5555))
        assertNull(WkadbPolicy.loopbackEndpoint(0))
        assertNull(WkadbPolicy.loopbackEndpoint(70000))
    }

    @Test fun launchOnlyGoesToAnActiveWkadbDisplayAndNeverFallsBackToMain() {
        assertEquals("owner_opt_in_off", WkadbPolicy.launchRefusal(false, 42, setOf(42), "com.android.settings")?.code)
        assertEquals("unsupported", WkadbPolicy.launchRefusal(true, 42, setOf(42), "com.android.settings", playBuild = true)?.code)
        assertEquals("unknown_display", WkadbPolicy.launchRefusal(true, 0, setOf(0, 42), "com.android.settings")?.code)
        assertEquals("unknown_display", WkadbPolicy.launchRefusal(true, 7, setOf(42), "com.android.settings")?.code)
        assertEquals("invalid_package", WkadbPolicy.launchRefusal(true, 42, setOf(42), null)?.code)
        assertEquals("invalid_package", WkadbPolicy.launchRefusal(true, 42, setOf(42), "invalid")?.code)
        assertEquals("invalid_package", WkadbPolicy.launchRefusal(true, 42, setOf(42), "com.bad; rm -rf /")?.code)
        assertEquals("screen_locked", WkadbPolicy.launchRefusal(true, 42, setOf(42), "com.android.settings", screenLocked = true)?.code)
        assertEquals("sensitive_app_refused", WkadbPolicy.launchRefusal(true, 42, setOf(42), "com.kakaobank.channel")?.code)
        assertNull(WkadbPolicy.launchRefusal(true, 42, setOf(42), "com.android.settings"))

        assertNull(WkadbPolicy.resolveLaunchDisplay(0, setOf(0, 42)))
        assertNull(WkadbPolicy.resolveLaunchDisplay(7, setOf(42)))
        assertNull(WkadbPolicy.resolveLaunchDisplay(-1, setOf(42)))
        assertEquals(42, WkadbPolicy.resolveLaunchDisplay(42, setOf(42)))
    }

    @Test fun phoneFocusChangeClosesTheVirtualDisplayAndIsReported() {
        assertTrue(WkadbPolicy.phoneFocusStolen("com.pickle.client", "com.android.settings"))
        assertFalse(WkadbPolicy.phoneFocusStolen("com.pickle.client", "com.pickle.client"))
        assertEquals("phone_focus_stolen",
            WkadbPolicy.launchAfterFocus("com.pickle.client", "com.android.settings", enabled = true, sameGrant = true)?.code)
        assertNull(WkadbPolicy.launchAfterFocus("com.pickle.client", "com.pickle.client", enabled = true, sameGrant = true))
        assertEquals("owner_opt_in_off",
            WkadbPolicy.launchAfterFocus("com.pickle.client", "com.pickle.client", enabled = false, sameGrant = true)?.code)
        assertEquals("owner_opt_in_off",
            WkadbPolicy.launchAfterFocus("com.pickle.client", "com.pickle.client", enabled = true, sameGrant = false)?.code)
    }

    @Test fun rebootExpiryIsDetectedAndCarriesRecoveryGuidance() {
        assertTrue(WkadbPolicy.bootChanged(10, 11, null, 0))
        assertFalse(WkadbPolicy.bootChanged(11, 11, null, 0))
        assertTrue(WkadbPolicy.bootChanged(null, null, savedEnabledAtElapsed = 50_000, nowElapsed = 1_000))
        assertFalse(WkadbPolicy.bootChanged(null, null, savedEnabledAtElapsed = 1_000, nowElapsed = 50_000))
        assertFalse(WkadbPolicy.bootChanged(null, null, null, 0))

        assertFalse(WkadbPolicy.rebootStatus(wasEnabledBeforeReboot = false, bootChanged = true, providerRunning = false).expired)
        assertFalse(WkadbPolicy.rebootStatus(wasEnabledBeforeReboot = true, bootChanged = false, providerRunning = true).expired)
        val expired = WkadbPolicy.rebootStatus(wasEnabledBeforeReboot = true, bootChanged = true, providerRunning = false)
        assertTrue(expired.expired)
        assertEquals("shizuku_not_running", expired.reason)
        assertTrue(expired.recovery!!.contains("Shizuku 앱 열기"))
        assertTrue(expired.recovery!!.contains("다시 페어링할 필요 없음"))
        assertEquals(State.REBOOT_EXPIRED, WkadbPolicy.state(true, WkadbPolicy.ShizukuFacts(true, false, true), rebootExpired = true))

        val adb = WkadbPolicy.rebootStatus(true, true, WkadbPolicy.PROVIDER_WIRELESS_ADB, false)
        assertEquals("port_changed", adb.reason)
        assertTrue(adb.recovery!!.contains("무선 디버깅"))

        val json = JSONObject(WkadbPolicy.statusJson(enabled = true, sdkInt = 34,
            shizuku = WkadbPolicy.ShizukuStatus(true, false, permission = "granted"), reboot = expired))
        assertEquals("reboot_expired", json.getString("state"))
        assertTrue(json.getJSONObject("reboot").getBoolean("expired"))
        assertEquals("shizuku_not_running", json.getJSONObject("reboot").getString("reason"))
        assertTrue(json.getJSONObject("reboot").getString("recovery").contains("Shizuku"))
    }

    @Test fun stateModelFollowsTheOptInAndShizukuReadiness() {
        assertEquals(State.DISABLED, WkadbPolicy.state(false, WkadbPolicy.ShizukuFacts()))
        assertEquals(State.DISABLED, WkadbPolicy.state(false, ready))
        assertEquals(State.SHIZUKU_MISSING, WkadbPolicy.state(true, WkadbPolicy.ShizukuFacts()))
        assertEquals(State.SHIZUKU_STOPPED, WkadbPolicy.state(true, WkadbPolicy.ShizukuFacts(true, false, true)))
        assertEquals(State.PERMISSION_REQUIRED, WkadbPolicy.state(true, WkadbPolicy.ShizukuFacts(true, true, false)))
        assertEquals(State.READY, WkadbPolicy.state(true, ready))
        assertEquals(State.REBOOT_EXPIRED, WkadbPolicy.state(true, ready, rebootExpired = true))
    }

    @Test fun enabledStatusSerializesDisplayFocusSensitiveAndLimits() {
        val sensitive = WkadbPolicy.sensitiveStatus("com.android.settings", lastSecureRefusal = "secure_window",
            virtualPackages = listOf("com.android.settings"))
        val json = JSONObject(WkadbPolicy.statusJson(
            enabled = true, sdkInt = 34,
            shizuku = WkadbPolicy.ShizukuStatus(installed = true, running = true, version = 13, backend = "adb", permission = "granted"),
            shell = WkadbPolicy.ShellStatus(uid = 2000, trustedDisplayPermission = "granted"),
            displays = listOf(WkadbPolicy.DisplayStatus(42, 1080, 1920, 420, remainingMs = 241_000, flags = WkadbPolicy.flagNames(34))),
            focus = WkadbPolicy.FocusStatus(phoneFocusedPackage = "com.pickle.client", focusChanged = true,
                lastChange = WkadbPolicy.FocusChange(1234L, "com.pickle.client", "com.android.settings")),
            sensitive = sensitive, lastCloseReason = "owner_off",
        ))
        assertEquals("ready", json.getString("state"))
        assertEquals("shizuku", json.getString("provider"))
        assertEquals(34, json.getInt("sdkInt"))
        assertEquals(2000, json.getJSONObject("shell").getInt("uid"))
        assertEquals("granted", json.getJSONObject("shizuku").getString("permission"))
        assertTrue(json.getJSONObject("wirelessAdb").getBoolean("loopback"))
        assertFalse(json.getJSONObject("reboot").getBoolean("expired"))
        assertTrue(json.getJSONObject("reboot").isNull("reason"))
        val d = json.getJSONArray("displays").getJSONObject(0)
        assertEquals(42, d.getInt("displayId"))
        assertEquals(241_000L, d.getLong("remainingMs"))
        val flags = d.getJSONArray("flags").toString()
        assertTrue(flags.contains("TRUSTED"))
        assertFalse(flags.contains("ALWAYS_UNLOCKED"))
        assertEquals("com.pickle.client", json.getJSONObject("focus").getString("phoneFocusedPackage"))
        assertTrue(json.getJSONObject("focus").getBoolean("focusChanged"))
        assertEquals("com.android.settings", json.getJSONObject("focus").getJSONObject("lastChange").getString("after"))
        assertEquals("secure_window", json.getJSONObject("sensitive").getString("lastSecureRefusal"))
        assertEquals("heuristic_package_list", json.getJSONObject("sensitive").getString("detection"))
        val limits = json.getJSONObject("limits")
        assertEquals(1, limits.getInt("maxDisplays"))
        assertEquals(300, limits.getInt("defaultTtlSec"))
        assertEquals(900, limits.getInt("maxTtlSec"))
        assertEquals("480..2560", limits.getString("width"))
        assertEquals("480..2560", limits.getString("height"))
        assertEquals("120..640", limits.getString("dpi"))
        assertEquals("owner_off", json.getString("lastCloseReason"))
    }
}
