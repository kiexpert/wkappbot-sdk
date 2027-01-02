package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Auto runtime-permission request for media tools that answer `needsPermission` (plain JVM, no
 * Android types): the existing refusal shape stays, the existing perm_request launcher is called
 * once for the first missing permission, and only one request screen is in progress at a time.
 */
class PermAutoRequestTest {
    @Before fun reset() { PermAutoRequest.finished() }
    @After fun cleanup() { PermAutoRequest.finished() }

    private fun refusal(vararg names: String) = JSONObject().put("ok", false)
        .put("needsPermission", JSONArray(names.toList()))
        .put("error", "call perm_request for: ${names.joinToString(", ")}")

    @Test fun launchesPermRequestAndKeepsNeedsPermission() {
        val asked = ArrayList<String>()
        val out = PermAutoRequest.attach(refusal("media_images"), listOf("media_images")) { n ->
            asked.add(n); PermAutoRequest.begin()
        }
        assertEquals(listOf("media_images"), asked)
        assertTrue(out.optBoolean("launched"))
        assertFalse(out.optBoolean("ok", true))
        assertEquals("media_images", out.getJSONArray("needsPermission").getString(0))
        assertEquals("call perm_request for: media_images", out.getString("error"))
    }

    @Test fun alreadyInProgressDoesNotLaunchAnotherDialog() {
        assertTrue(PermAutoRequest.begin())
        var calls = 0
        val out = PermAutoRequest.attach(refusal("media_images"), listOf("media_images")) {
            calls++; true
        }
        assertEquals(0, calls)
        assertFalse(out.optBoolean("launched", true))
        assertEquals("media_images", out.getJSONArray("needsPermission").getString(0))
        assertEquals("call perm_request for: media_images", out.getString("error"))
    }

    @Test fun nextCallAfterTheDialogClosesLaunchesAgain() {
        assertTrue(PermAutoRequest.begin())
        PermAutoRequest.finished()
        val asked = ArrayList<String>()
        val out = PermAutoRequest.attach(refusal("media_video"), listOf("media_video")) { n ->
            asked.add(n); PermAutoRequest.begin()
        }
        assertTrue(out.optBoolean("launched"))
        assertEquals(listOf("media_video"), asked)
    }

    @Test fun oneDialogAtATimeWhenTwoPermissionsAreMissing() {
        val asked = ArrayList<String>()
        val out = PermAutoRequest.attach(refusal("media_images", "media_video"),
            listOf("media_images", "media_video")) { n -> asked.add(n); PermAutoRequest.begin() }
        assertEquals(listOf("media_images"), asked)
        assertTrue(out.optBoolean("launched"))
        assertEquals(2, out.getJSONArray("needsPermission").length())
        assertEquals("media_video", out.getJSONArray("needsPermission").getString(1))
    }

    @Test fun launcherRefusalOrThrowReportsLaunchedFalseAndKeepsTheRefusal() {
        val refused = PermAutoRequest.attach(refusal("media_audio"), listOf("media_audio")) { false }
        assertFalse(refused.optBoolean("launched", true))
        assertEquals("media_audio", refused.getJSONArray("needsPermission").getString(0))
        val thrown = PermAutoRequest.attach(refusal("media_audio"), listOf("media_audio")) {
            throw IllegalStateException("no activity")
        }
        assertFalse(thrown.optBoolean("launched", true))
        assertFalse(PermAutoRequest.inFlight())
        assertEquals("call perm_request for: media_audio", thrown.getString("error"))
    }

    @Test fun staleRequestScreenExpiresInsteadOfBlockingForever() {
        val t0 = 1_000_000L
        assertTrue(PermAutoRequest.begin(t0))
        assertTrue(PermAutoRequest.inFlight(t0 + PermAutoRequest.IN_FLIGHT_TTL_MS - 1))
        val asked = ArrayList<String>()
        val out = PermAutoRequest.attach(refusal("media_images"), listOf("media_images"),
            now = t0 + PermAutoRequest.IN_FLIGHT_TTL_MS) { n ->
            asked.add(n); PermAutoRequest.begin(t0 + PermAutoRequest.IN_FLIGHT_TTL_MS)
        }
        assertTrue(out.optBoolean("launched"))
        assertEquals(listOf("media_images"), asked)
    }

    @Test fun finishedReleasesTheGuard() {
        assertTrue(PermAutoRequest.begin(1_000_000L))
        assertTrue(PermAutoRequest.inFlight(1_000_001L))
        PermAutoRequest.finished()
        assertFalse(PermAutoRequest.inFlight(1_000_001L))
        assertTrue(PermAutoRequest.begin(1_000_002L))
    }

    @Test fun noNamesNeverLaunches() {
        var calls = 0
        val out = PermAutoRequest.attach(JSONObject().put("ok", false), emptyList()) { calls++; true }
        assertEquals(0, calls)
        assertFalse(out.optBoolean("launched", true))
    }
}
