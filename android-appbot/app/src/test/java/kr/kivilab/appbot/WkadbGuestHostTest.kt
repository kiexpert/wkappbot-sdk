package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WkadbGuestHostTest {
    private fun syntheticGuest(): ByteArray = ByteArray(WkadbGuestHost.PINNED_BYTES) { (it % 251).toByte() }

    private fun loadedHost(
        clock: () -> Long = { 1_000L },
        audit: CapabilityAudit = CapabilityAudit(clock = clock),
        session: String = "s1",
    ): WkadbGuestHost {
        val bytes = syntheticGuest()
        val loaded = WkadbGuestHost.load(bytes, pin = WkadbGuestHost.sha256Hex(bytes), clock = clock, session = session, audit = audit)
        assertTrue("load failed: ${loaded.error}", loaded.ok)
        return loaded.host!!
    }

    private val hostOk = WkadbGuestHost.Host(
        enabled = true, generation = 3, expectedGeneration = 3, uid = 2000, sdkInt = 34, activeDisplays = emptySet())

    private val createPlan = WkadbGuestHost.CreatePlan(1080, 1920, 420, 28105, 300)

    @Test fun pinMatchLoadsOnceAndPinMismatchIsRefused() {
        val audit = CapabilityAudit(clock = { 500L })
        val wrongBytes = ByteArray(WkadbGuestHost.PINNED_BYTES) { 7 }
        val wrong = WkadbGuestHost.load(wrongBytes, audit = audit)
        assertFalse(wrong.ok)
        assertNull(wrong.host)
        assertEquals("pin_mismatch", wrong.error)
        assertEquals(WkadbGuestHost.sha256Hex(wrongBytes), wrong.sha256)
        assertEquals(1, audit.lines.size)
        val deniedLine = JSONObject(audit.lines[0])
        assertEquals("deny", deniedLine.getString("decision"))
        assertEquals("pin_mismatch", deniedLine.getString("err"))
        assertEquals("load", deniedLine.getString("op"))
        assertEquals("wkadb", deniedLine.getString("module"))

        // pin match on synthetic bytes: the read happens exactly once and the verified array itself is kept
        var reads = 0
        val bytes = syntheticGuest()
        val pin = WkadbGuestHost.sha256Hex(bytes)
        val audit2 = CapabilityAudit(clock = { 700L })
        val ok = WkadbGuestHost.loadFrom({ reads += 1; bytes }, pin = pin, audit = audit2)
        assertTrue(ok.ok)
        assertEquals(1, reads)
        val host = ok.host!!
        assertEquals(pin, host.sha256)
        assertEquals(WkadbGuestHost.PINNED_BYTES, host.size)
        assertTrue(host.verifiedBytes() === bytes)
        assertEquals("wkadb:$pin", host.consentKey)
        assertEquals("allow", JSONObject(audit2.lines.first()).getString("decision"))

        // the real pin refuses a different byte array
        val mismatch = WkadbGuestHost.load(bytes)
        assertFalse(mismatch.ok)
        assertEquals("pin_mismatch", mismatch.error)

        // the pinned digest and manifest agree with the PR-A guest
        val manifest = JSONObject(File("../../experiments/wkadb-wasm/manifest.json").readText(Charsets.UTF_8))
        assertEquals(WkadbGuestHost.PIN_SHA256, manifest.getJSONObject("wasm").getString("sha256"))
        assertEquals(4, manifest.getJSONObject("wasm").getInt("max_memory_mb"))
        assertEquals(2000, manifest.getJSONObject("capabilities").getJSONObject("adb.shell").getInt("uid"))
        assertFalse(manifest.getJSONObject("capabilities").has("adb.loopback"))
        assertEquals(25_905, WkadbGuestHost.PINNED_BYTES)
        assertEquals(64, WkadbGuestHost.PIN_SHA256.length)
    }

    @Test fun hostGateCreateRefusesForbiddenBitsMissingTrustedAndStaleHost() {
        assertEquals(28105, WkadbGuestHost.hostCanonicalFlags(34))
        assertEquals(11721, WkadbGuestHost.hostCanonicalFlags(33))
        assertNull(WkadbGuestHost.hostCanonicalFlags(32))
        assertEquals(28105, WkadbGuestHost.SAFE_MASK)
        assertEquals(0, WkadbGuestHost.SAFE_MASK and WkadbPolicy.FORBIDDEN_FLAGS)

        val ok = WkadbGuestHost.hostGateCreate(createPlan, hostOk)
        assertTrue(ok.ok)
        assertEquals(28105, ok.flags)
        assertEquals("createDisplay", ok.op)
        assertEquals(1080, ok.width)
        assertEquals(300, ok.ttlSec)

        // any FORBIDDEN bit in the plan is refused before the canonical compare
        for (bit in listOf(WkadbPolicy.FLAG_SECURE, WkadbPolicy.FLAG_ALWAYS_UNLOCKED, WkadbPolicy.FLAG_PRESENTATION,
            WkadbPolicy.FLAG_AUTO_MIRROR, WkadbPolicy.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS)) {
            assertEquals("host_flag_mask_violation",
                WkadbGuestHost.hostGateCreate(createPlan.copy(flags = 28105 or bit), hostOk).error)
        }
        // an unknown bit above SAFE_MASK is refused too
        assertEquals("host_flag_mask_violation",
            WkadbGuestHost.hostGateCreate(createPlan.copy(flags = 28105 or (1 shl 15)), hostOk).error)
        // TRUSTED is required
        assertEquals("host_trusted_required",
            WkadbGuestHost.hostGateCreate(createPlan.copy(flags = 28105 and WkadbPolicy.FLAG_TRUSTED.inv()), hostOk).error)
        // the flags must equal the host canonical mask for this API level
        assertEquals("host_flag_mismatch", WkadbGuestHost.hostGateCreate(createPlan.copy(flags = 11721), hostOk).error)
        assertEquals("host_unsupported_sdk", WkadbGuestHost.hostGateCreate(createPlan, hostOk.copy(sdkInt = 32)).error)
        assertEquals("host_display_limit",
            WkadbGuestHost.hostGateCreate(createPlan, hostOk.copy(activeDisplays = setOf(42))).error)
        assertEquals("host_range_violation", WkadbGuestHost.hostGateCreate(createPlan.copy(width = 9999), hostOk).error)
        assertEquals("host_range_violation", WkadbGuestHost.hostGateCreate(createPlan.copy(ttlSec = 29), hostOk).error)
    }

    @Test fun hostGatesRequireOwnerUid2000AndCurrentGeneration() {
        val h = loadedHost()
        val launch = WkadbGuestHost.LaunchPlan(42, "com.android.settings", "com.android.settings/.Settings", true)
        val input = WkadbGuestHost.InputPlan(42, "tap", listOf(1, 2))
        val gates: List<(WkadbGuestHost.Host) -> WkadbGuestHost.Gate> = listOf(
            { host -> WkadbGuestHost.hostGateCreate(createPlan, host) },
            { host -> WkadbGuestHost.hostGateLaunch(launch, host.copy(activeDisplays = setOf(42))) },
            { host -> WkadbGuestHost.hostGateInput(input, host.copy(activeDisplays = setOf(42))) },
        )
        for (gate in gates) {
            assertEquals("host_owner_off", gate(hostOk.copy(enabled = false)).error)
            assertEquals("host_shell_uid_required", gate(hostOk.copy(uid = 0)).error)
            assertEquals("host_shell_uid_required", gate(hostOk.copy(uid = null)).error)
            assertEquals("host_generation_stale", gate(hostOk.copy(generation = 4)).error)
        }
        // dispatch records the deny line and never allows a stale grant (seq 1 was the load line)
        val g = h.gateCreate(createPlan, hostOk.copy(generation = 4))
        assertFalse(g.ok)
        assertEquals("host_generation_stale", g.error)
        assertEquals(3, h.audit.lines.size)
        val load = JSONObject(h.audit.lines[0])
        val pre = JSONObject(h.audit.lines[1])
        val post = JSONObject(h.audit.lines[2])
        assertEquals(1L, load.getLong("seq"))
        assertEquals("load", load.getString("op"))
        assertEquals(2L, pre.getLong("seq"))
        assertEquals(3L, post.getLong("seq"))
        assertEquals("pre", pre.getString("phase"))
        assertEquals("post", post.getString("phase"))
        assertEquals("deny", post.getString("decision"))
        assertEquals("host_generation_stale", post.getString("err"))
        assertEquals("adb.shell", post.getString("cap"))
        assertEquals("createDisplay", post.getString("op"))
    }

    @Test fun hostGateLaunchRefusesDisplayZeroImplicitIntentAndBuildsItsOwnArgv() {
        val host = hostOk.copy(activeDisplays = setOf(42))
        val plan = WkadbGuestHost.LaunchPlan(42, "com.android.settings", "com.android.settings/.Settings", true)
        val ok = WkadbGuestHost.hostGateLaunch(plan, host)
        assertTrue(ok.ok)
        assertEquals(listOf("am", "start", "--display", "42", "--user", "current",
            "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
            "-n", "com.android.settings/.Settings"), ok.argv)

        // display 0 is refused even if an active set pretends to contain it (no main-display fallback)
        assertEquals("host_display_refused",
            WkadbGuestHost.hostGateLaunch(plan.copy(displayId = 0), host.copy(activeDisplays = setOf(0, 42))).error)
        assertEquals("host_display_refused", WkadbGuestHost.hostGateLaunch(plan.copy(displayId = 7), host).error)
        assertEquals("host_implicit_intent_refused",
            WkadbGuestHost.hostGateLaunch(plan.copy(explicitComponentOnly = false), host).error)
        assertEquals("host_component_mismatch",
            WkadbGuestHost.hostGateLaunch(plan.copy(component = "com.other/.X"), host).error)
        assertEquals("host_bad_component",
            WkadbGuestHost.hostGateLaunch(plan.copy(component = "com.android.settings/.Settings; rm -rf /"), host).error)
        assertEquals("host_bad_package",
            WkadbGuestHost.hostGateLaunch(plan.copy(packageName = "com.bad; rm -rf /", component = "com.bad; rm -rf /x"), host).error)
        assertEquals("sensitive_app_refused",
            WkadbGuestHost.hostGateLaunch(plan.copy(packageName = "viva.republica.toss", component = "viva.republica.toss/.Main"), host).error)
    }

    @Test fun hostGateInputBuildsCanonicalArgvAndRefusesBadGestures() {
        val host = hostOk.copy(activeDisplays = setOf(42))
        assertEquals(listOf("input", "-d", "42", "tap", "100", "200"),
            WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(42, "tap", listOf(100, 200)), host).argv)
        assertEquals(listOf("input", "-d", "42", "swipe", "10", "20", "30", "40", "250"),
            WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(42, "swipe", listOf(10, 20, 30, 40, 250)), host).argv)
        assertEquals(listOf("input", "-d", "42", "keyevent", "4"),
            WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(42, "keyevent", listOf(4)), host).argv)
        assertEquals("host_display_refused",
            WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(0, "tap", listOf(1, 2)), host.copy(activeDisplays = setOf(0, 42))).error)
        assertEquals("host_bad_gesture", WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(42, "tap", listOf(1)), host).error)
        assertEquals("host_bad_gesture", WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(42, "tap", listOf(-1, 2)), host).error)
        assertEquals("host_bad_gesture", WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(42, "swipe", listOf(10, 20, 30, 40, 0)), host).error)
        assertEquals("host_bad_gesture", WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(42, "keyevent", listOf(401)), host).error)
        assertEquals("host_bad_gesture", WkadbGuestHost.hostGateInput(WkadbGuestHost.InputPlan(42, "shell", listOf(1)), host).error)
    }

    @Test fun loopbackAcceptsOnlyTheLiteral127001AndTheHostDiscoveredPort() {
        val ok = WkadbGuestHost.hostGateLoopback("127.0.0.1", 37123, 37123)
        assertTrue(ok.ok)
        assertEquals("127.0.0.1:37123", ok.endpoint)
        for (bad in listOf(null, "", "localhost", "LOCALHOST", "127.0.0.2", "0.0.0.0", "::1", "::ffff:127.0.0.1",
            " 127.0.0.1", "127.0.0.1 ", "127.0.0.1:37123", "example.com")) {
            assertEquals("bad: $bad", "host_loopback_literal_required", WkadbGuestHost.hostGateLoopback(bad, 37123, 37123).error)
        }
        assertEquals("host_bad_port", WkadbGuestHost.hostGateLoopback("127.0.0.1", 0, 0).error)
        assertEquals("host_bad_port", WkadbGuestHost.hostGateLoopback("127.0.0.1", 70000, 70000).error)
        assertEquals("host_port_not_own_service", WkadbGuestHost.hostGateLoopback("127.0.0.1", 5555, 37123).error)

        // the phase 1 manifest declares adb.shell only: dispatch refuses adb.loopback as undeclared
        val h = loadedHost()
        val g = h.gateLoopback("127.0.0.1", 37123, 37123)
        assertFalse(g.ok)
        assertEquals("host_capability_not_declared", g.error)
        val line = JSONObject(h.audit.lines.last())
        assertEquals("adb.loopback", line.getString("cap"))
        assertEquals("deny", line.getString("decision"))
        assertEquals("host_capability_not_declared", line.getString("err"))
    }

    @Test fun auditSeqIsMonotonicAndGuestStringsStayEscapedOnOneLine() {
        var now = 1_000L
        val clock = { now.also { now += 5 } }
        val sunk = ArrayList<String>()
        val audit = CapabilityAudit(clock = clock, onLine = { sunk.add(it) })
        val h = loadedHost(clock = clock, audit = audit)

        val g1 = h.gateCreate(createPlan, hostOk)
        assertTrue(g1.ok)
        val hostilePkg = "com.android.settings\n{\"forged\":true}"
        val g2 = h.gateLaunch(
            WkadbGuestHost.LaunchPlan(42, hostilePkg, "$hostilePkg/.Settings", true),
            hostOk.copy(activeDisplays = setOf(42)))
        assertFalse(g2.ok)
        assertEquals("host_bad_package", g2.error)
        val g3 = h.gateInput(
            WkadbGuestHost.InputPlan(42, "tap\n\"", listOf(1, 2)), hostOk.copy(activeDisplays = setOf(42)))
        assertFalse(g3.ok)
        assertEquals("host_bad_gesture", g3.error)

        // seq 1 is the load line; every gate call adds a pre and a post line
        assertEquals(7, audit.lines.size)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L), audit.lines.map { JSONObject(it).getLong("seq") })
        assertEquals(7L, audit.seq)
        assertEquals(audit.lines, sunk)
        assertEquals("load", JSONObject(audit.lines[0]).getString("op"))
        val keys = setOf("seq", "ts", "module", "sha256", "session", "cap", "op", "target", "phase", "decision", "err", "bytes", "ms")
        for (line in audit.lines) {
            assertFalse(line.contains('\n'))
            assertFalse(line.contains('\r'))
            val obj = JSONObject(line)
            assertEquals(keys, obj.keySet())
            assertEquals("wkadb", obj.getString("module"))
            assertEquals(h.sha256, obj.getString("sha256"))
            assertEquals("s1", obj.getString("session"))
            assertFalse(line.contains("\"args\""))
            assertFalse(line.contains("\"content\""))
        }
        val pre = JSONObject(audit.lines[1])
        val post = JSONObject(audit.lines[2])
        assertEquals("pre", pre.getString("phase"))
        assertEquals("post", post.getString("phase"))
        assertEquals("allow", post.getString("decision"))
        assertTrue(post.isNull("err"))
        assertEquals(0L, pre.getLong("ms"))
        assertEquals(5L, post.getLong("ts") - pre.getLong("ts"))
        assertEquals(5L, post.getLong("ms"))
        // the hostile target stays one escaped JSON string and round-trips to the original text
        val hostile = JSONObject(audit.lines[4])
        assertEquals("deny", hostile.getString("decision"))
        assertEquals("host_bad_package", hostile.getString("err"))
        assertEquals("displayId=42 pkg=$hostilePkg", hostile.getString("target"))
        assertEquals("displayId=42 tap\n\"", JSONObject(audit.lines[6]).getString("target"))
        // seq never decreases across calls and a later call continues the same audit
        val g4 = h.gateCreate(createPlan.copy(flags = 28105 or WkadbPolicy.FLAG_SECURE), hostOk)
        assertFalse(g4.ok)
        assertEquals(9, audit.lines.size)
        assertEquals(9L, JSONObject(audit.lines.last()).getLong("seq"))
        assertEquals("host_flag_mask_violation", JSONObject(audit.lines.last()).getString("err"))
    }

    @Test fun statusAndCreateDecisionsStayDefaultOffAndUseTheGuestOnlyWhenOptedIn() {
        val offStatus = WkadbGuestHost.decideStatus(WkadbGuestHost.Facts())
        assertTrue(offStatus.getBoolean("ok"))
        assertEquals("disabled", offStatus.getString("state"))
        assertEquals("owner_opt_in_off", offStatus.getString("reason"))
        assertFalse(offStatus.has("guestHost"))

        val offCreate = WkadbGuestHost.decideCreate(WkadbGuestHost.Facts(), null, null, JSONObject())
        assertFalse(offCreate.getBoolean("ok"))
        assertEquals("owner_opt_in_off", offCreate.getString("error"))
        assertEquals("deny", offCreate.getString("decision"))

        assertEquals("invalid_arguments",
            WkadbGuestHost.decideCreate(WkadbGuestHost.Facts(), null, null, JSONObject().put("displayId", 0)).getString("error"))
        assertEquals("invalid_arguments",
            WkadbGuestHost.decideStatus(WkadbGuestHost.Facts(), null, null, JSONObject().put("x", 1)).getString("error"))

        val ready = WkadbGuestHost.Facts(
            enabled = true, generation = 3, expectedGeneration = 3, sdkInt = 34,
            shizuku = WkadbPolicy.ShizukuFacts(installed = true, running = true, permissionGranted = true),
            shellUid = 2000, trustedDisplayGranted = true)

        // no guest host opt-in: the existing Kotlin policy decides, with no guest stamp
        val plain = WkadbGuestHost.decideCreate(ready, null, null, JSONObject())
        assertTrue(plain.toString(), plain.getBoolean("ok"))
        assertEquals("allow", plain.getString("decision"))
        assertEquals(28105, plain.getInt("flags"))
        assertEquals(1080, plain.getInt("width"))
        assertEquals(1920, plain.getInt("height"))
        assertEquals(420, plain.getInt("dpi"))
        assertEquals(300, plain.getInt("ttlSec"))
        assertFalse(plain.getBoolean("executed"))
        assertFalse(plain.has("guestHost"))

        // guest host opt-in: the same decision, stamped with the verified guest and audited pre+post
        val audit = CapabilityAudit(clock = { 2_000L })
        val host = loadedHost(clock = { 2_000L }, audit = audit)
        val routed = WkadbGuestHost.decideCreate(ready, host, null, JSONObject())
        assertTrue(routed.toString(), routed.getBoolean("ok"))
        assertEquals(host.sha256, routed.getJSONObject("guestHost").getString("sha256"))
        assertTrue(routed.getJSONObject("guestHost").getBoolean("pinVerified"))
        assertEquals(WkadbGuestHost.PINNED_BYTES, routed.getJSONObject("guestHost").getInt("size"))
        assertEquals(3, audit.lines.size)
        assertEquals("load", JSONObject(audit.lines[0]).getString("op"))
        assertEquals("pre", JSONObject(audit.lines[1]).getString("phase"))
        assertEquals("allow", JSONObject(audit.lines[2]).getString("decision"))

        // a stale generation is refused by the host gate even when the Kotlin preflight passes
        val stale = WkadbGuestHost.decideCreate(ready.copy(expectedGeneration = 2), host, null, JSONObject())
        assertFalse(stale.getBoolean("ok"))
        assertEquals("host_generation_stale", stale.getString("error"))
        assertEquals("host_generation_stale", JSONObject(audit.lines.last()).getString("err"))

        // a policy refusal on the opt-in path is audited too, and still changes nothing
        val offWithGuest = WkadbGuestHost.decideCreate(WkadbGuestHost.Facts(enabled = false), host, null, JSONObject())
        assertEquals("owner_opt_in_off", offWithGuest.getString("error"))
        assertEquals("deny", JSONObject(audit.lines.last()).getString("decision"))
        assertEquals("owner_opt_in_off", JSONObject(audit.lines.last()).getString("err"))

        // a pin/asset error refuses status and create before anything else
        assertEquals("pin_mismatch",
            WkadbGuestHost.decideStatus(ready, null, WkadbGuestHost.PIN_MISMATCH).getString("error"))
        assertEquals("guest_asset_missing",
            WkadbGuestHost.decideCreate(ready, null, WkadbGuestHost.GUEST_ASSET_MISSING, JSONObject()).getString("error"))

        // status with the guest host stamps the verified module and keeps the Kotlin status shape
        val status = WkadbGuestHost.decideStatus(ready, host, null)
        assertEquals("ready", status.getString("state"))
        assertEquals("wkadb", status.getJSONObject("guestHost").getString("module"))
        assertEquals(host.sha256, status.getJSONObject("guestHost").getString("sha256"))
        assertTrue(status.getJSONObject("guestHost").getBoolean("pinVerified"))
    }
}
