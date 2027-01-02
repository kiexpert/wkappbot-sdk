package kr.kivilab.appbot

import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.NONE as NO_CREDENTIAL
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.PAT
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.APP_USER
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.UNKNOWN
import kr.kivilab.appbot.OwnerGitLoginStatus.Local.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerGitLoginStatusTest {
    @Test fun storeFailureIsNotAnEmptyAccount() {
        assertEquals(STORE_UNAVAILABLE, OwnerGitLoginStatus.evaluate(false, false, NO_CREDENTIAL, false, 0, 0, 10_000))
        assertEquals(NONE, OwnerGitLoginStatus.evaluate(true, false, NO_CREDENTIAL, false, 0, 0, 10_000))
    }
    @Test fun legacyAndCurrentApplicationEnrollmentKeepWorking() {
        assertEquals(ENROLLED, OwnerGitLoginStatus.evaluate(true, true, PAT, false, 0, 0, 10_000))
        assertEquals(ENROLLED, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, 10_001, 10_000))
    }
    @Test fun expiryIsReportedAtTheExactDeadline() {
        assertEquals(EXPIRED, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, 10_000, 10_000))
    }
    @Test fun aSignInWithNoEndStaysEnrolledAndSaysSo() {
        val never = GitHubOwnerAuth.NEVER
        assertEquals(ENROLLED, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, never, 400L * 86_400_000L))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, never, 999))
        assertEquals("never_expires", OwnerGitLoginStatus.lasting(never, renewable = false))
        assertEquals("renews_itself", OwnerGitLoginStatus.lasting(10_000, renewable = true))
        assertEquals("ends_within_8_hours", OwnerGitLoginStatus.lasting(10_000, renewable = false))
    }
    @Test fun aRenewalIsDueWithinTenMinutesOfExpiryAndAfterIt() {
        val tenMinutes = 10 * 60 * 1_000L
        assertTrue(OwnerGitLoginStatus.renewDue(expires = 1_000 + tenMinutes - 1, now = 1_000))
        assertFalse(OwnerGitLoginStatus.renewDue(expires = 1_000 + tenMinutes, now = 1_000))
        assertTrue(OwnerGitLoginStatus.renewDue(expires = 500, now = 1_000))
    }
    @Test fun aLapsedSignInWaitsOnlyWhileItsRenewalIsPending() {
        assertEquals(RENEW_PENDING, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, 10_000, 10_000, renewPending = true))
        assertEquals(EXPIRED, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, 10_000, 10_000))
        assertEquals(ENROLLED, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, 10_001, 10_000, renewPending = true))
    }
    @Test fun anInvalidLeaseOrAnotherAppCannotReportEnrolled() {
        assertEquals(APP_MISMATCH, OwnerGitLoginStatus.evaluate(true, true, APP_USER, false, 1_000, 10_001, 10_000))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, false, PAT, true, 0, 0, 10_000))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, true, UNKNOWN, true, 1_000, 10_001, 10_000))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 11_000, 12_000, 10_000))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, 86_400_000, 10_000))
    }

    @Test fun signInReasonTellsARefreshableSignInFromOneWithoutARefreshToken() {
        val ready = OwnerGitLoginStatus.Refresh.READY
        assertEquals("not_signed_in", OwnerGitLoginStatus.signInReason(NONE, false, OwnerGitLoginStatus.Refresh.MISSING))
        assertNull(OwnerGitLoginStatus.signInReason(ENROLLED, true, ready))
        assertEquals("refresh_missing", OwnerGitLoginStatus.signInReason(EXPIRED, false, OwnerGitLoginStatus.Refresh.MISSING))
        assertEquals("refresh_refused", OwnerGitLoginStatus.signInReason(EXPIRED, true, OwnerGitLoginStatus.Refresh.REFUSED))
        assertEquals("renew_pending", OwnerGitLoginStatus.signInReason(RENEW_PENDING, true, OwnerGitLoginStatus.Refresh.PENDING))
        assertEquals("renew_pending", OwnerGitLoginStatus.signInReason(EXPIRED, true, OwnerGitLoginStatus.Refresh.PENDING))
        assertEquals("expired", OwnerGitLoginStatus.signInReason(EXPIRED, true, ready))
        assertEquals(INVALID.wire, OwnerGitLoginStatus.signInReason(INVALID, false, OwnerGitLoginStatus.Refresh.MISSING))
        assertEquals(APP_MISMATCH.wire, OwnerGitLoginStatus.signInReason(APP_MISMATCH, true, ready))
        assertEquals(OwnerGitLoginStatus.Refresh.entries.size, OwnerGitLoginStatus.Refresh.entries.map { it.wire }.toSet().size)
    }

    @Test fun statusFactsNameTheRefreshStateAndTimesWithoutASecret() {
        val facts = OwnerGitLoginStatus.facts(APP_USER, hasRefresh = true, expires = 28_800_000L,
            refreshExpires = 90_000_000L, renewedAt = 7_000L, refresh = OwnerGitLoginStatus.Refresh.RENEWED)
        assertEquals("renews_itself", facts.getString("signInLasts"))
        assertTrue(facts.getBoolean("hasRefreshToken"))
        assertEquals("renewed", facts.getString("refreshState"))
        assertEquals(28_800_000L, facts.getLong("expiresAt"))
        assertEquals(90_000_000L, facts.getLong("refreshExpiresAt"))
        assertEquals(7_000L, facts.getLong("lastRenewedAt"))
        val without = OwnerGitLoginStatus.facts(APP_USER, hasRefresh = false, expires = 28_800_000L,
            refreshExpires = 0L, renewedAt = 0L, refresh = OwnerGitLoginStatus.Refresh.MISSING)
        assertEquals("ends_within_8_hours", without.getString("signInLasts"))
        assertFalse(without.getBoolean("hasRefreshToken"))
        assertEquals("missing", without.getString("refreshState"))
        assertFalse(without.has("refreshExpiresAt") || without.has("lastRenewedAt"))
        val endless = OwnerGitLoginStatus.facts(APP_USER, hasRefresh = false, expires = GitHubOwnerAuth.NEVER,
            refreshExpires = 0L, renewedAt = 0L, refresh = OwnerGitLoginStatus.Refresh.MISSING)
        assertEquals("never_expires", endless.getString("signInLasts"))
        assertEquals("not_needed", endless.getString("refreshState"))
        assertFalse(endless.getBoolean("hasRefreshToken"))
        assertTrue(endless.getString("refreshNote").contains("never expires"))
        assertFalse(endless.has("expiresAt"))
        // A legacy PAT enrollment has no app sign-in facts to add; a damaged grant adds no zero timestamps.
        assertEquals(0, OwnerGitLoginStatus.facts(PAT, false, 0L, 0L, 0L, OwnerGitLoginStatus.Refresh.MISSING).length())
        assertFalse(OwnerGitLoginStatus.facts(APP_USER, false, 0L, 0L, 0L, OwnerGitLoginStatus.Refresh.MISSING)
            .has("expiresAt"))
    }
}
