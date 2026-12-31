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

    @Test fun theDisplayArgumentIsAnOptionalNonNegativeInteger() {
        assertNull(AppFocusReport.requestedDisplay(JSONObject()))
        assertNull(AppFocusReport.requestedDisplay(JSONObject().put("displayId", JSONObject.NULL)))
        assertEquals(0, AppFocusReport.requestedDisplay(JSONObject().put("displayId", 0)))
        assertEquals(235, AppFocusReport.requestedDisplay(JSONObject().put("displayId", 235)))
        assertEquals(2, AppFocusReport.requestedDisplay(JSONObject().put("displayId", 2.0)))
        assertFalse(AppFocusReport.badDisplayArgument(JSONObject()))
        assertFalse(AppFocusReport.badDisplayArgument(JSONObject().put("displayId", 0)))
        assertTrue(AppFocusReport.badDisplayArgument(JSONObject().put("displayId", -1)))
        assertTrue(AppFocusReport.badDisplayArgument(JSONObject().put("displayId", "0")))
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
        assertEquals(listOf(0, 235), ints(refused))
    }
}
