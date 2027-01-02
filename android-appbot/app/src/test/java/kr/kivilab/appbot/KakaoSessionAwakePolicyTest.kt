package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The screen-awake lease is always bounded, owned by its session, renews without passing one hard cap, and has one way to drop. */
class KakaoSessionAwakePolicyTest {
    private val t0 = 1_000_000L
    private val session = 7L

    private fun start(now: Long = t0, id: Long = session, startedAt: Long = now) =
        KakaoSessionAwakePolicy.start(id, startedAt, now)

    @Test fun aFreshLeaseCarriesItsTimeoutAndOwner() {
        val lease = start()
        assertNotNull(lease)
        assertEquals(session, lease!!.id)
        assertEquals(t0, lease.sessionStartedAtMs)
        assertEquals(t0 + KakaoSessionAwakePolicy.LEASE_MS, lease.expiresAtMs)
        assertEquals(KakaoSessionAwakePolicy.LEASE_MS, KakaoSessionAwakePolicy.remainingMs(lease, t0))
        assertTrue(KakaoSessionAwakePolicy.active(lease, t0 + KakaoSessionAwakePolicy.LEASE_MS - 1))
        assertFalse(KakaoSessionAwakePolicy.active(lease, t0 + KakaoSessionAwakePolicy.LEASE_MS))
        assertEquals(0L, KakaoSessionAwakePolicy.remainingMs(lease, t0 + KakaoSessionAwakePolicy.LEASE_MS + 5))
    }

    @Test fun aRenewalExtendsTheSameSessionButNeverPastItsHardCap() {
        val first = start()!!
        val once = KakaoSessionAwakePolicy.renew(first, t0 + 60_000)!!
        assertEquals("the session id never changes", session, once.id)
        assertEquals("the session start never moves", t0, once.sessionStartedAtMs)
        assertEquals(t0 + 180_000, once.expiresAtMs)
        val capped = KakaoSessionAwakePolicy.renew(once, t0 + 250_000)!!
        assertEquals(t0 + KakaoSessionAwakePolicy.MAX_SESSION_MS, capped.expiresAtMs)
        assertNull("no time is left past the cap", KakaoSessionAwakePolicy.renew(capped, t0 + KakaoSessionAwakePolicy.MAX_SESSION_MS))
        assertNull("even a huge request cannot pass the cap",
            KakaoSessionAwakePolicy.renew(first, t0 + KakaoSessionAwakePolicy.MAX_SESSION_MS, 99_000_000))
    }

    @Test fun oneAcquisitionIsClampedToOneMinuteFloorAndTheSessionCapAtMost() {
        assertEquals(KakaoSessionAwakePolicy.MIN_LEASE_MS, KakaoSessionAwakePolicy.clamp(1))
        assertEquals(KakaoSessionAwakePolicy.MAX_SESSION_MS, KakaoSessionAwakePolicy.clamp(99_000_000))
        assertEquals(30_000L, KakaoSessionAwakePolicy.clamp(30_000))
        // A request longer than the cap is cut to the cap from now.
        val lease = KakaoSessionAwakePolicy.start(session, t0, t0, 99_000_000)!!
        assertEquals(t0 + KakaoSessionAwakePolicy.MAX_SESSION_MS, lease.expiresAtMs)
    }

    @Test fun aNewSessionStartsItsOwnCapAndAnOldSessionCannotReleaseIt() {
        val old = KakaoSessionAwakePolicy.Lease(1L, t0, t0 + 300_000)
        val fresh = start(now = t0 + 400_000, id = 2L)!!
        assertEquals(2L, fresh.id)
        assertEquals(t0 + 400_000, fresh.sessionStartedAtMs)
        assertEquals(t0 + 400_000 + KakaoSessionAwakePolicy.LEASE_MS, fresh.expiresAtMs)
        assertTrue("an old lease cannot be renewed past its cap", KakaoSessionAwakePolicy.renew(old, t0 + 300_001) == null)
        assertFalse("session 1 does not own session 2's lease", KakaoSessionAwakePolicy.ownedBy(fresh, 1L))
        assertTrue(KakaoSessionAwakePolicy.ownedBy(fresh, 2L))
        assertFalse(KakaoSessionAwakePolicy.ownedBy(null, 2L))
        assertFalse("session 2 does not own an expired session 1 lease", KakaoSessionAwakePolicy.ownedBy(old, 2L))
    }

    @Test fun aLeaseRetakenAfterAFailedReadSharesTheSameSessionCap() {
        // 90 s into the session the lock was released by a failed read; a later successful read takes it again.
        val retaken = start(now = t0 + 90_000, startedAt = t0)!!
        assertEquals(session, retaken.id)
        assertEquals(t0, retaken.sessionStartedAtMs)
        assertEquals(t0 + 90_000 + KakaoSessionAwakePolicy.LEASE_MS, retaken.expiresAtMs)
        // At 250 s the retake is cut to the original cap, and at 300 s there is nothing to take at all.
        assertEquals(t0 + KakaoSessionAwakePolicy.MAX_SESSION_MS, start(now = t0 + 250_000, startedAt = t0)!!.expiresAtMs)
        assertNull(start(now = t0 + KakaoSessionAwakePolicy.MAX_SESSION_MS, startedAt = t0))
    }

    @Test fun releaseReasonsAndExpiry() {
        val lease = start()!!
        assertNull("nothing asked: keep holding", KakaoSessionAwakePolicy.shouldRelease(lease, t0 + 1, null))
        assertEquals(KakaoSessionAwakePolicy.Release.FINISHED, KakaoSessionAwakePolicy.shouldRelease(lease, t0 + 1, KakaoSessionAwakePolicy.Release.FINISHED))
        assertEquals(KakaoSessionAwakePolicy.Release.FAILED, KakaoSessionAwakePolicy.shouldRelease(lease, t0 + 1, KakaoSessionAwakePolicy.Release.FAILED))
        assertEquals(KakaoSessionAwakePolicy.Release.CANCELLED, KakaoSessionAwakePolicy.shouldRelease(lease, t0 + 1, KakaoSessionAwakePolicy.Release.CANCELLED))
        assertEquals(KakaoSessionAwakePolicy.Release.REPLACED, KakaoSessionAwakePolicy.shouldRelease(lease, t0 + 1, KakaoSessionAwakePolicy.Release.REPLACED))
        assertEquals("an expired lease is always dropped, even when nothing asked",
            KakaoSessionAwakePolicy.Release.EXPIRED, KakaoSessionAwakePolicy.shouldRelease(lease, t0 + KakaoSessionAwakePolicy.LEASE_MS, null))
        assertEquals(KakaoSessionAwakePolicy.Release.EXPIRED,
            KakaoSessionAwakePolicy.shouldRelease(lease, t0 + KakaoSessionAwakePolicy.LEASE_MS, KakaoSessionAwakePolicy.Release.FINISHED))
        assertNull("no lease, nothing to release", KakaoSessionAwakePolicy.shouldRelease(null, t0, KakaoSessionAwakePolicy.Release.FINISHED))
    }

    @Test fun theLeaseIsNeverUntimedAndNeverLongerThanTheHardCap() {
        var now = t0
        var lease: KakaoSessionAwakePolicy.Lease? = start(now)
        var steps = 0
        while (true) {
            val current = lease ?: break
            assertEquals("session id and start are fixed", session to t0, current.id to current.sessionStartedAtMs)
            assertTrue("each acquisition is timed and inside the cap",
                current.expiresAtMs > now && current.expiresAtMs <= t0 + KakaoSessionAwakePolicy.MAX_SESSION_MS)
            assertTrue(KakaoSessionAwakePolicy.remainingMs(current, now) <= KakaoSessionAwakePolicy.LEASE_MS)
            assertTrue(KakaoSessionAwakePolicy.remainingMs(current, now) <= KakaoSessionAwakePolicy.MAX_SESSION_MS)
            now += 30_000
            lease = KakaoSessionAwakePolicy.renew(current, now)
            steps++
            assertTrue("renewing every 30 s must stop at the cap", steps < 20)
        }
        assertEquals("the cap is reached, not passed", t0 + KakaoSessionAwakePolicy.MAX_SESSION_MS, now)
        assertNull("at the cap the remaining time is zero", KakaoSessionAwakePolicy.remainingMs(
            KakaoSessionAwakePolicy.Lease(session, t0, now), now).takeIf { it > 0 })
    }
}
