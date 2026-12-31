package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** app_focus names the display AppBot really came to the front on and checks it against the one asked for. */
class AppFocusReportTest {
    private val pkg = "kr.kivilab.appbot"

    private fun ints(obj: JSONObject): List<Int> {
        val arr = obj.getJSONArray("displays")
        return (0 until arr.length()).map { arr.getInt(it) }
    }

    @Test fun withoutADisplayRequestAnyDisplayIsOkAndTheAnswerNamesIt() {
        val d = AppFocusReport.report(pkg, null, 235, listOf(235, 0))
        assertTrue(d.getBoolean("ok"))
        assertTrue(d.getBoolean("foregroundVerified"))
        assertTrue(d.isNull("requestedDisplayId"))
        assertEquals(235, d.getInt("actualDisplayId"))
        assertTrue(d.getBoolean("displayMatches"))
        assertEquals(listOf(0, 235), ints(d))
        assertFalse(d.has("error"))
    }

    @Test fun aRequestedDisplayMustBeTheOneAppBotLandedOn() {
        val same = AppFocusReport.report(pkg, 0, 0, listOf(235, 0))
        assertTrue(same.getBoolean("ok"))
        assertTrue(same.getBoolean("displayMatches"))
        assertEquals(0, same.getInt("requestedDisplayId"))
        // DeX case: Android brought the existing task forward on display 235 instead of the phone screen 0.
        val mismatch = AppFocusReport.report(pkg, 0, 235, listOf(0, 235))
        assertFalse(mismatch.getBoolean("ok"))
        assertTrue(mismatch.getBoolean("foregroundVerified"))
        assertFalse(mismatch.getBoolean("displayMatches"))
        assertEquals("display_mismatch", mismatch.getString("error"))
        assertEquals(0, mismatch.getInt("requestedDisplayId"))
        assertEquals(235, mismatch.getInt("actualDisplayId"))
        assertTrue("235" in mismatch.getString("detail"))
    }

    @Test fun anUnconfirmedForegroundIsNeverReportedAsVerified() {
        val d = AppFocusReport.report(pkg, null, null, listOf(0))
        assertFalse(d.getBoolean("ok"))
        assertFalse(d.getBoolean("foregroundVerified"))
        assertTrue(d.isNull("actualDisplayId"))
        assertFalse(d.getBoolean("displayMatches"))
        assertEquals("foreground_unconfirmed", d.getString("error"))
        assertEquals(listOf(0), ints(d))
    }

    @Test fun theDisplayArgumentIsAnOptionalWholeNonNegativeInteger() {
        assertNull(AppFocusReport.requestedDisplay(JSONObject()))
        assertNull(AppFocusReport.requestedDisplay(JSONObject().put("displayId", JSONObject.NULL)))
        assertEquals(0, AppFocusReport.requestedDisplay(JSONObject().put("displayId", 0)))
        assertEquals(235, AppFocusReport.requestedDisplay(JSONObject().put("displayId", 235)))
        assertEquals(2, AppFocusReport.requestedDisplay(JSONObject().put("displayId", 2.0))) // a JSON number 2
        assertEquals(7, AppFocusReport.requestedDisplay(JSONObject().put("displayId", 7L)))
        assertFalse(AppFocusReport.badDisplayArgument(JSONObject()))
        assertFalse(AppFocusReport.badDisplayArgument(JSONObject().put("displayId", 0)))
        // Fractions, negatives, strings, booleans and out-of-range numbers are refused, not truncated.
        for (bad in listOf(1.5, 2.9, -1, -7L, "0", true, Long.MAX_VALUE, (Int.MAX_VALUE.toLong() + 1))) {
            val a = JSONObject().put("displayId", bad)
            assertNull(bad.toString(), AppFocusReport.requestedDisplay(a))
            assertTrue(bad.toString(), AppFocusReport.badDisplayArgument(a))
        }
    }

    @Test fun anUnknownDisplayIsRefusedWithTheActiveDisplays() {
        assertTrue(AppFocusReport.displayKnown(0, listOf(0, 235)))
        assertFalse(AppFocusReport.displayKnown(7, listOf(0, 235)))
        assertTrue(AppFocusReport.displayKnown(7, emptyList())) // cannot tell here: let Android answer
        val refused = AppFocusReport.unknownDisplay(7, listOf(0, 235))
        assertFalse(refused.getBoolean("ok"))
        assertEquals("unknown_display", refused.getString("error"))
        assertEquals(7, refused.getInt("requestedDisplayId"))
        assertTrue(refused.isNull("actualDisplayId"))
        assertFalse(refused.getBoolean("displayMatches"))
        assertEquals(listOf(0, 235), ints(refused))
    }

    @Test fun aLaunchThatNeverRanStillCarriesTheSameFields() {
        val r = AppFocusReport.rejected("focus_rejected", "Android rejected the request", 0, listOf(235, 0))
        assertFalse(r.getBoolean("ok"))
        assertEquals("focus_rejected", r.getString("error"))
        assertFalse(r.getBoolean("foregroundVerified"))
        assertEquals(0, r.getInt("requestedDisplayId"))
        assertTrue(r.isNull("actualDisplayId"))
        assertFalse(r.getBoolean("displayMatches"))
        assertEquals(listOf(0, 235), ints(r))
    }

    @Test fun aRequestedDisplayWaitsForThatDisplayBeforeMismatch() {
        // Already top-resumed on the DeX display while the ask moves the task to the phone screen:
        // the first two sightings must not settle as a mismatch; the move's sightings do.
        assertEquals(0, AppFocusReport.confirmed(0, listOf(235, 235, 0, 0)))
        assertNull(AppFocusReport.confirmed(0, listOf(235, 235)))
        assertEquals(235, AppFocusReport.finalDisplay(0, listOf(235, 235)))
        assertNull(AppFocusReport.finalDisplay(0, listOf(null, null)))
        // No display asked: any display seen twice settles it, as before.
        assertEquals(235, AppFocusReport.confirmed(null, listOf(235, 235)))
        assertEquals(0, AppFocusReport.confirmed(null, listOf(235, 0, 0)))
        assertNull(AppFocusReport.confirmed(null, listOf(235, 0, null)))
        assertNull(AppFocusReport.finalDisplay(null, listOf(235, 0, null)))
    }
}
