package kr.kivilab.appbot

import kr.kivilab.appbot.ui.DictationForegroundGate.Phase
import org.junit.Assert.*
import org.junit.Test

class AutomaticUpdatePolicyTest {
    @Test fun deferAutomaticOnCaptureAndPreparationOnly() {
        for (phase in Phase.entries) {
            assertEquals(phase != Phase.OFF, AutomaticUpdatePolicy.defer(true, phase, false))
            assertFalse(AutomaticUpdatePolicy.defer(false, phase, true))
        }
        assertTrue(AutomaticUpdatePolicy.defer(true, null, true))
        assertFalse(AutomaticUpdatePolicy.defer(true, null, false))
    }
    @Test fun exactOfficialCandidateAndCacheIdentity() {
        val url = "https://github.com/kiexpert/wkappbot-sdk/releases/download/example/appbot-release.apk"
        val digest = "a".repeat(64)
        fun valid(version: Long, sha: String = digest, path: String = url, force: Boolean = false,
                  debug: Boolean = false) =
            AutomaticUpdatePolicy.exactCandidate(10, version, sha, path, url, debug, force)
        assertTrue(valid(11))
        assertFalse(valid(10)); assertTrue(valid(10, force = true)); assertFalse(valid(9, force = true))
        assertFalse(valid(11, sha = "X".repeat(64))); assertFalse(valid(11, path = url + ".other"))
        assertTrue(valid(11, path = "http://127.0.0.1/test.apk", debug = true))
        assertTrue(AutomaticUpdatePolicy.matchesCached(11, digest, 11, digest))
        assertFalse(AutomaticUpdatePolicy.matchesCached(10, digest, 11, digest))
        assertFalse(AutomaticUpdatePolicy.matchesCached(11, "b".repeat(64), 11, digest))
    }
    @Test fun downloadedVersionEqualsExactMetadata() {
        assertTrue(AutomaticUpdatePolicy.archiveMatches(10, 11, 11, false))
        assertFalse(AutomaticUpdatePolicy.archiveMatches(10, 11, 10, false))
        assertFalse(AutomaticUpdatePolicy.archiveMatches(10, 11, 12, false))
        assertFalse(AutomaticUpdatePolicy.archiveMatches(10, 9, 9, true))
        assertTrue(AutomaticUpdatePolicy.archiveMatches(10, 10, 10, true))
    }
    @Test fun oneSharedClaimStaleOwnerCannotRelease() {
        val gate = UpdateAttemptGate()
        val first = requireNotNull(gate.claim())
        assertNull(gate.claim()); assertFalse(gate.release(first + 1)); assertNull(gate.claim())
        assertTrue(gate.release(first))
        val second = requireNotNull(gate.claim())
        assertNotEquals(first, second); assertFalse(gate.release(first)); assertNull(gate.claim())
        assertTrue(gate.release(second))
    }
    @Test fun realOverlappingClaimCannotEnter() {
        val gate = UpdateAttemptGate()
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val success = java.util.concurrent.atomic.AtomicBoolean(false)
        val thread = Thread {
            val claim = gate.claim()
            success.set(claim != null); held.countDown()
            try { release.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            finally { if (claim != null) gate.release(claim) }
        }
        thread.start()
        try {
            assertTrue(held.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(success.get()); assertNull(gate.claim())
        } finally { release.countDown(); thread.join(5000) }
        assertFalse(thread.isAlive); assertNotNull(gate.claim())
    }
    @Test fun pendingVerificationConfirmationOrPermissionBlocksBothEntryPoints() {
        assertTrue(AutomaticUpdatePolicy.canEnter(false, false, false))
        assertFalse(AutomaticUpdatePolicy.canEnter(true, false, false))
        assertFalse(AutomaticUpdatePolicy.canEnter(false, true, false))
        assertFalse(AutomaticUpdatePolicy.canEnter(false, false, true))
        assertFalse(AutomaticUpdatePolicy.canEnter(true, true, true))
    }

    @Test fun aNewerPublishedBuildReplacesAnUnansweredConfirmation() {
        assertTrue(AutomaticUpdatePolicy.supersedes(offered = 1618, requested = 1621, published = 1621))
        assertFalse(AutomaticUpdatePolicy.supersedes(offered = 1618, requested = 1618, published = 1618))
        assertFalse(AutomaticUpdatePolicy.supersedes(offered = 1618, requested = 1621, published = 1618))
        assertFalse(AutomaticUpdatePolicy.supersedes(offered = -1, requested = 1621, published = 1621))
    }

    @Test fun metadataIsReadBesideAnOpenConfirmation() {
        assertFalse(AutomaticUpdatePolicy.canEnter(false, true, false))
        assertTrue(AutomaticUpdatePolicy.canCheckMetadata(verifying = false, explicitPermissionPending = false))
        assertFalse(AutomaticUpdatePolicy.canCheckMetadata(verifying = true, explicitPermissionPending = false))
    }

    /** After a publish the rolling address can still name the older build: that is "not yet", not "changed". */
    @Test fun aViewOlderThanTheExactRequestIsBehind() {
        assertTrue(AutomaticUpdatePolicy.isBehind(seen = 1669, requested = 1670))
        assertFalse(AutomaticUpdatePolicy.isBehind(seen = 1670, requested = 1670))
        assertFalse(AutomaticUpdatePolicy.isBehind(seen = 1671, requested = 1670))
        assertFalse(AutomaticUpdatePolicy.isBehind(seen = 0, requested = 1670))
    }

    /** An older offer is open and the view has not caught up: keep the offer and say "retry", never drop it. */
    @Test fun aNewerRequestBesideAnOpenOfferWaitsForTheView() {
        assertTrue(AutomaticUpdatePolicy.waitsForView(offered = 1669, requested = 1670, published = 1669))
        assertFalse(AutomaticUpdatePolicy.waitsForView(offered = 1669, requested = 1670, published = 1670))
        assertFalse(AutomaticUpdatePolicy.waitsForView(offered = 0, requested = 1670, published = 1669))
        assertFalse(AutomaticUpdatePolicy.waitsForView(offered = 1670, requested = 1670, published = 1669))
    }
}
