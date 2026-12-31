package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `wkadb_status` Shizuku facts: the probe normalization is fail-closed and the status/create decisions built from
 * it keep the default OFF switch, the financial/lock guards and the honest missing/stopped/permission states.
 */
class WkadbShizukuProbeTest {
    private val sdkInt = 34

    private fun facts(installed: Boolean? = null, running: Boolean? = null, granted: Boolean? = null) =
        WkadbShizukuProbe.facts(WkadbShizukuProbe.Signals(installed = installed, running = running, permissionGranted = granted))

    private fun factsOf(installed: Boolean, running: Boolean, granted: Boolean) =
        WkadbPolicy.ShizukuFacts(installed = installed, running = running, permissionGranted = granted)

    private fun status(
        enabled: Boolean,
        shizuku: WkadbPolicy.ShizukuFacts,
        detection: String = WkadbShizukuProbe.DETECTION_NONE,
        sdk: Int = sdkInt,
        play: Boolean = false,
    ): JSONObject = WkadbGuestHost.decideStatus(
        WkadbGuestHost.Facts(enabled = enabled, generation = 1, expectedGeneration = 1, sdkInt = sdk, shizuku = shizuku,
            shizukuDetection = detection, playBuild = play))

    private fun create(
        enabled: Boolean,
        shizuku: WkadbPolicy.ShizukuFacts,
        sdk: Int = sdkInt,
        play: Boolean = false,
        args: JSONObject = JSONObject(),
    ): JSONObject = WkadbGuestHost.decideCreate(
        WkadbGuestHost.Facts(enabled = enabled, generation = 1, expectedGeneration = 1, sdkInt = sdk, shizuku = shizuku,
            playBuild = play), null, null, args)

    @Test fun noProbeMeansNotInstalledAndDefaultOffStaysDisabled() {
        // nothing observed: all three facts stay false, never guessed
        val none = WkadbShizukuProbe.facts(WkadbShizukuProbe.Signals())
        assertFalse(none.installed)
        assertFalse(none.running)
        assertFalse(none.permissionGranted)

        // owner switch off: disabled / owner_opt_in_off, even if every Shizuku fact were true
        val off = status(false, factsOf(true, true, true), detection = WkadbShizukuProbe.DETECTION_PACKAGE_MANAGER)
        assertEquals("disabled", off.getString("state"))
        assertEquals("owner_opt_in_off", off.getString("reason"))
        assertFalse(off.getJSONObject("ownerSwitch").getBoolean("writableByTools"))
        assertFalse(off.has("shizuku"))

        // create stays off too
        assertEquals("owner_opt_in_off", create(false, factsOf(true, true, true)).getString("error"))

        // switch on with nothing observed: missing, not ready
        assertEquals("shizuku_missing", status(true, none).getString("state"))
        assertEquals("shizuku_not_installed", create(true, none).getString("error"))
    }

    @Test fun fourHonestStatesFollowFromTheNormalizedFacts() {
        val missing = facts(installed = false, running = false, granted = false)
        val stopped = facts(installed = true, running = false, granted = false)
        val permission = facts(installed = true, running = true, granted = false)
        val ready = facts(installed = true, running = true, granted = true)

        assertEquals("shizuku_missing", status(true, missing).getString("state"))
        assertEquals("shizuku_stopped", status(true, stopped).getString("state"))
        assertEquals("permission_required", status(true, permission).getString("state"))
        assertEquals("ready", status(true, ready).getString("state"))

        assertEquals("shizuku_not_installed", create(true, missing).getString("error"))
        assertEquals("shizuku_not_running", create(true, stopped).getString("error"))
        assertEquals("shizuku_permission_required", create(true, permission).getString("error"))
    }

    @Test fun contradictoryOrUnobservedSignalsAreDroppedFailClosed() {
        // running or permission without installed is dropped
        val notInstalled = facts(installed = false, running = true, granted = true)
        assertFalse(notInstalled.installed)
        assertFalse(notInstalled.running)
        assertFalse(notInstalled.permissionGranted)
        assertEquals("shizuku_missing", status(true, notInstalled).getString("state"))

        // permission without running is dropped
        val notRunning = facts(installed = true, running = false, granted = true)
        assertTrue(notRunning.installed)
        assertFalse(notRunning.running)
        assertFalse(notRunning.permissionGranted)
        assertEquals("shizuku_stopped", status(true, notRunning).getString("state"))

        // unknown (null) is never true: installed only -> stopped, running only -> missing
        val installedOnly = facts(installed = true, running = null, granted = null)
        assertTrue(installedOnly.installed)
        assertFalse(installedOnly.running)
        assertFalse(installedOnly.permissionGranted)
        assertEquals("shizuku_stopped", status(true, installedOnly).getString("state"))

        val runningOnly = facts(installed = null, running = true, granted = true)
        assertFalse(runningOnly.installed)
        assertFalse(runningOnly.running)
        assertFalse(runningOnly.permissionGranted)
        assertEquals("shizuku_missing", status(true, runningOnly).getString("state"))

        // installed + running, permission unknown -> permission_required, never ready
        val noPermission = facts(installed = true, running = true, granted = null)
        assertEquals("permission_required", status(true, noPermission).getString("state"))
    }

    @Test fun statusReportsOnlyWhatWasActuallyChecked() {
        val installed = facts(installed = true, running = null, granted = null)
        val json = status(true, installed, detection = WkadbShizukuProbe.DETECTION_PACKAGE_MANAGER)
        assertEquals("shizuku_stopped", json.getString("state"))
        assertEquals("shizuku", json.getString("provider"))
        assertEquals("package_manager", json.getJSONObject("shizuku").getString("detection"))
        assertTrue(json.getJSONObject("shizuku").getBoolean("installed"))
        assertFalse(json.getJSONObject("shizuku").getBoolean("running"))
        assertEquals("unknown", json.getJSONObject("shizuku").getString("permission"))
        // no shell service is wired: the uid stays null and the trusted-display permission is unknown
        assertTrue(json.getJSONObject("shell").isNull("uid"))
        assertEquals("unknown", json.getJSONObject("shell").getString("trustedDisplayPermission"))

        // default detection when no probe ran keeps the previous payload shape
        assertEquals(WkadbShizukuProbe.DETECTION_NONE, status(true, installed).getJSONObject("shizuku").getString("detection"))
        assertEquals(WkadbShizukuProbe.DETECTION_NONE, WkadbPolicy.ShizukuStatus().detection)
    }

    @Test fun readyStatusStillRefusesCreateWithoutTheShellService() {
        val ready = facts(installed = true, running = true, granted = true)
        val status = status(true, ready)
        assertEquals("ready", status.getString("state"))
        assertEquals("granted", status.getJSONObject("shizuku").getString("permission"))

        val created = create(true, ready)
        assertFalse(created.getBoolean("ok"))
        assertEquals("deny", created.getString("decision"))
        assertEquals("shell_service_disconnected", created.getString("error"))
    }

    @Test fun playBuildRefusesCreateEvenWithReadyFacts() {
        val ready = facts(installed = true, running = true, granted = true)
        val created = create(true, ready, play = true)
        assertFalse(created.getBoolean("ok"))
        assertEquals("unsupported", created.getString("error"))
    }

    @Test fun existingGuardsStayInFrontOfTheShizukuState() {
        val ready = facts(installed = true, running = true, granted = true)
        // below Android 13: unsupported_sdk
        assertEquals("unsupported_sdk", create(true, ready, sdk = 32).getString("error"))
        // unknown arguments are still refused, never silently ignored
        assertEquals("invalid_arguments", create(true, ready, args = JSONObject().put("displayId", 0)).getString("error"))
        // status still takes no arguments
        assertEquals("invalid_arguments",
            WkadbGuestHost.decideStatus(WkadbGuestHost.Facts(enabled = true, sdkInt = sdkInt, shizuku = ready), null, null,
                JSONObject().put("x", 1)).getString("error"))
        // a guest asset error is refused before any status is reported
        assertEquals(WkadbGuestHost.GUEST_ASSET_MISSING,
            WkadbGuestHost.decideStatus(WkadbGuestHost.Facts(enabled = true, sdkInt = sdkInt, shizuku = ready), null,
                WkadbGuestHost.GUEST_ASSET_MISSING).getString("error"))
    }
}
