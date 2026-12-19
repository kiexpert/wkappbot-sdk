package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.RequiredSkillOnLoad.Call
import kr.kivilab.appbot.RequiredSkillOnLoad.Decision
import kr.kivilab.appbot.RequiredSkillOnLoad.Manifest
import kr.kivilab.appbot.RequiredSkillOnLoad.ReadOutcome
import kr.kivilab.appbot.RequiredSkillOnLoad.Reason
import kr.kivilab.appbot.RequiredSkillOnLoad.VerifiedSession

class RequiredSkillOnLoadTest {
    private val a = VerifiedSession("owner-a", "session")
    private val b = VerifiedSession("owner-a", "another-session")
    private val otherOwnerSameId = VerifiedSession("owner-b", "session")
    private val alpha = "fixture/alpha"
    private val beta = "fixture/beta"
    private val gate = RequiredSkillOnLoad().apply { installManifest(manifest("v1", alpha, beta)) }

    private fun manifest(revision: String, vararg skill: String) =
        Manifest.fromConfig(revision, skill.toList())!!

    private fun read(id: String, session: VerifiedSession = a): RequiredSkillOnLoad.ReadTicket =
        (gate.admit(session, Call.FullSkillRead(id)) as Decision.BootstrapRead).ticket

    private fun expectMissing(vararg ids: String, session: VerifiedSession = a) =
        assertEquals(Decision.Block(Reason.REQUIRED_SKILLS_NOT_READ, ids.toList()),
            gate.admit(session, Call.Ordinary))

    @Test fun allSuccessfulFullReadsRequiredBeforeOrdinaryEvenIfDuplicate() {
        expectMissing(alpha, beta)
        val first = read(alpha)
        gate.recordDelivery(first, ReadOutcome.FULL_SUCCESS)
        gate.recordDelivery(first, ReadOutcome.FULL_SUCCESS) // duplicate completion of the same call
        gate.recordDelivery(read(alpha), ReadOutcome.FULL_SUCCESS) // repeated read, same skill
        expectMissing(beta)
        gate.recordDelivery(read(beta), ReadOutcome.FULL_SUCCESS)
        assertEquals(Decision.Allow, gate.admit(a, Call.Ordinary))
    }

    @Test fun searchPartialFailureAttemptAndUnlistedDoNotCount() {
        assertEquals(Decision.Allow, gate.admit(a, Call.SkillSearch))
        assertEquals(Decision.Block(Reason.REQUIRED_SKILLS_NOT_READ, listOf(alpha, beta)),
            gate.admit(a, Call.FullSkillRead("fixture/unrelated")))
        read(alpha) // being admitted is not delivery
        val partial = read(alpha)
        gate.recordDelivery(partial, ReadOutcome.PARTIAL_SUCCESS)
        gate.recordDelivery(partial, ReadOutcome.FULL_SUCCESS) // same request is already finalized
        gate.recordDelivery(read(beta), ReadOutcome.FAILURE)
        expectMissing(alpha, beta)
    }

    @Test fun twoVerifiedSessionsAndOtherOwnerNeverShareProgress() {
        gate.recordDelivery(read(alpha), ReadOutcome.FULL_SUCCESS)
        gate.recordDelivery(read(beta), ReadOutcome.FULL_SUCCESS)
        expectMissing(alpha, beta, session = b)
        expectMissing(alpha, beta, session = otherOwnerSameId)
    }

    @Test fun priorInFlightReadCannotSatisfyNewRevisionOrNewSessionLifecycle() {
        val stale = read(alpha)
        gate.installManifest(manifest("v2", alpha, beta))
        val closed = read(beta)
        gate.closeSession(a)
        val live = read(alpha)
        gate.recordDelivery(stale, ReadOutcome.FULL_SUCCESS)
        gate.recordDelivery(closed, ReadOutcome.FULL_SUCCESS)
        expectMissing(alpha, beta)
        gate.recordDelivery(live, ReadOutcome.FULL_SUCCESS)
        expectMissing(beta)
    }

    @Test fun changingSkillListEvenWithoutChangingVersionInvalidatesOldRead() {
        val pending = read(alpha)
        val gamma = "fixture/gamma"
        gate.installManifest(manifest("v1", alpha, gamma))
        read(gamma)
        gate.recordDelivery(pending, ReadOutcome.FULL_SUCCESS)
        expectMissing(alpha, gamma)
    }

    @Test fun emptyInvalidAndMissingManifestFailClosedWhileProtocolStillWorks() {
        assertNull(Manifest.fromConfig("v1", emptyList()))
        assertNull(Manifest.fromConfig("", listOf(alpha)))
        assertNull(Manifest.fromConfig("v1", listOf("/invalid")))
        assertNull(Manifest.fromConfig("v1", listOf("../invalid")))
        assertNull(Manifest.fromConfig("v1", listOf(alpha, alpha)))
        gate.installManifest(null)
        assertEquals(Decision.Allow, gate.admit(null, Call.Protocol))
        assertEquals(Decision.Block(Reason.CONFIG_REQUIRED), gate.admit(a, Call.Ordinary))
        assertEquals(Decision.Block(Reason.VERIFIED_SESSION_REQUIRED), gate.admit(null, Call.SkillSearch))
        assertEquals(Decision.Block(Reason.CONFIG_REQUIRED), gate.admit(a, Call.FullSkillRead(alpha)))
    }

    @Test fun reinstallingEquivalentManifestRetainsProgressButDisabledConfigDropsIt() {
        val source = mutableListOf(beta, alpha)
        gate.installManifest(Manifest.fromConfig("v1", source))
        gate.recordDelivery(read(alpha), ReadOutcome.FULL_SUCCESS)
        source.clear() // external mutation does not change the installed snapshot
        expectMissing(beta)
        gate.installManifest(manifest("v1", alpha, beta))
        expectMissing(beta)
        gate.installManifest(null)
        gate.installManifest(manifest("v1", alpha, beta))
        expectMissing(alpha, beta)
    }

    @Test fun evictedInFlightReceiptNeverReopensSession() {
        val tiny = RequiredSkillOnLoad(1).apply { installManifest(manifest("v1", alpha)) }
        val previous = (tiny.admit(a, Call.FullSkillRead(alpha)) as Decision.BootstrapRead).ticket
        tiny.admit(b, Call.FullSkillRead(alpha))
        tiny.admit(a, Call.FullSkillRead(alpha))
        tiny.recordDelivery(previous, ReadOutcome.FULL_SUCCESS)
        assertEquals(Decision.Block(Reason.REQUIRED_SKILLS_NOT_READ, listOf(alpha)), tiny.admit(a, Call.Ordinary))
    }
}
