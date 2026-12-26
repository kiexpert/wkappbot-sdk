package kr.kivilab.appbot.ui

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class Rank15PublicCandidateBundleTest {
    private fun bytes() = File("src/main/assets/" + Rank15PublicCandidateBundle.ASSET_PATH).readBytes()
    private fun load(b: ByteArray) = Rank15PublicCandidateBundle.load(ByteArrayInputStream(b))
    @Test fun actualPublicBundle() {
        val bank = requireNotNull(load(bytes()))
        assertEquals(619, bank.labelCount)
        assertEquals(4770, bank.observationCount)
        assertEquals(634, bank.labelFor('갑')?.publicCanonicalId)
        assertNull(bank.labelFor('가')?.publicCanonicalId)
        assertNotNull(bank.labelFor('가'))
    }
    @Test fun integrityFailures() {
        val original = bytes()
        assertNull(load(original.copyOf(original.size - 1)))
        assertNull(load(original + byteArrayOf(0)))
        original[100] = (original[100].toInt() xor 1).toByte()
        assertNull(load(original))
    }
    @Test fun noAcceptedAnswerOrMalformedResult() {
        val bank = requireNotNull(load(bytes()))
        val query = intArrayOf(1889, 1889, 1894, 2790, 1116, 1116, 668)
        val result = bank.reviewAlignedSequence(query)
        assertEquals(Rank15CandidateSearch.Status.CANDIDATE_ONLY, result.status)
        assertTrue(result.candidates.isNotEmpty())
        assertEquals(Rank15CandidateSearch.Status.INVALID_SEQUENCE, bank.reviewAlignedSequence(intArrayOf(0)).status)
    }
}
