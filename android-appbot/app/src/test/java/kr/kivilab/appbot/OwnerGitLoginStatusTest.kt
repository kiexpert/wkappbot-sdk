package kr.kivilab.appbot

import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.NONE as NO_CREDENTIAL
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.PAT
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.APP_USER
import kr.kivilab.appbot.OwnerGitLoginStatus.Credential.UNKNOWN
import kr.kivilab.appbot.OwnerGitLoginStatus.Local.*
import org.junit.Assert.assertEquals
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
    @Test fun anInvalidLeaseOrAnotherAppCannotReportEnrolled() {
        assertEquals(APP_MISMATCH, OwnerGitLoginStatus.evaluate(true, true, APP_USER, false, 1_000, 10_001, 10_000))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, false, PAT, true, 0, 0, 10_000))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, true, UNKNOWN, true, 1_000, 10_001, 10_000))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 11_000, 12_000, 10_000))
        assertEquals(INVALID, OwnerGitLoginStatus.evaluate(true, true, APP_USER, true, 1_000, 86_400_000, 10_000))
    }
}
