package kr.kivilab.appbot

import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.NONE as NO_CREDENTIAL
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.PAT
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.APP_USER
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.UNKNOWN
import kr.kivilab.appbot.OwnerGitLoginStatus.Local.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
