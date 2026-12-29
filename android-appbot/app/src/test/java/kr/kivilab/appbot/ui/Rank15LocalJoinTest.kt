package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.recognizerdata.PublicRankTestAssets
import org.junit.Assert.*
import org.junit.Test

class Rank15LocalJoinTest {
    private val policy = Rank15EnginePolicy(1,true,897,8,24,40,24,"band_rank","l1",4,"none",
        16.0,emptyList(),true,2.0,true,1,1,1,intArrayOf(1260),'가')
    private val first = Rank15PolicySearch.Scored(1,10.0)
    private val second = Rank15PolicySearch.Scored(2,16.0)
    private val original = Rank15PolicySearch.Result(Rank15PolicySearch.Status.CANDIDATE_ONLY,
        listOf(first,second),listOf(first,second))
    private fun review(p: Rank15EnginePolicy = policy, rows: (Int)->List<Rank15LocalJoin.Observation>?):
        Rank15PolicySearch.Result? =
        Rank15LocalJoin.review(original,p,0,Rank15LocalJoin.Observations(rows),{ 44031+it },{0.0})
    private fun row(cp:Int, mode:Int=0, confidence:Double=1.0) =
        Rank15LocalJoin.Observation(cp,mode,intArrayOf(1260),confidence)

    @Test fun joinsSameLabelOnly() {
        val got = review { cp -> if(cp==44033) listOf(row(cp)) else emptyList() }!!
        assertEquals(2,got.candidates[0].canonicalSyllableId)
        assertEquals(16.0/3.0,got.candidates[0].distance,0.0001)
        assertEquals(10.0,got.candidates[1].distance,0.0001)
    }
    @Test fun duplicatesDoNotMultiplyWeight() {
        val a = review { cp -> listOf(row(cp)) }
        val b = review { cp -> List(20) { row(cp) } }
        assertEquals(a,b)
        assertEquals(original, review(policy.copy(localMinObservations=2)) { cp -> List(20) { row(cp) } })
    }
    @Test fun invalidAndMissingRowsFailClosed() {
        assertEquals(original,review { null })
        assertNull(review(policy.copy(localPublicFallback=false)) { null })
        assertEquals(original,review { cp -> listOf(row(cp,1)) })
        assertEquals(original,review { cp -> listOf(row(cp+1)) })
        assertEquals(original,review { cp -> List(21) {row(cp)} })
        assertEquals(original,review { cp -> listOf(row(cp,confidence=Double.NaN)) })
        assertEquals(original,review { emptyList() })
        assertEquals(original,review(policy.copy(localMinObservations=21)) { cp -> List(20) { row(cp) } })
    }
    @Test fun disabledPolicyNeverReadsLocal() {
        assertEquals(original,review(policy.copy(localJoinEnabled=false)) { error("local read") })
        assertEquals(original,review(policy.copy(modeSplit=false)) { error("local read") })
    }
    @Test fun tiedCandidatesRemainAmbiguous() {
        val tied = original.copy(scored=listOf(first,Rank15PolicySearch.Scored(2,10.0)))
        val got = Rank15LocalJoin.review(tied,policy,0,Rank15LocalJoin.Observations { cp -> listOf(row(cp)) },
            { 44031+it },{0.0})!!
        assertTrue(got.topTied)
        assertEquals(listOf(1,2),got.candidates.map {it.canonicalSyllableId})
        assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY,got.status)
    }
    @Test fun realPinnedBundleCallUsesExistingMetric() {
        val file = PublicRankTestAssets.bank().toFile()
        val bank = file.inputStream().use { Rank15PublicCandidateBundle.load(it) }!!
        val q = intArrayOf(1260,1260,1372,1372,1372,1260,1253,1305,675,4378,4381,
            797,797,797,797,741,797,797,797,797,797,797,797,797,741,741)
        val pure = bank.policyReviewAlignedSequence(q,policy,0)!!
        val missing = bank.policyReviewWithLocal(q,policy,0,Rank15LocalJoin.Observations { null })
        assertEquals(pure,missing)
        val got = bank.policyReviewWithLocal(q,policy,0,Rank15LocalJoin.Observations { cp ->
            listOf(Rank15LocalJoin.Observation(cp,0,q,1.0))
        })!!
        assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY,got.status)
        assertEquals(pure.candidates.map { it.label },got.candidates.map {it.label})
        assertTrue(got.candidates.first().distance <= pure.candidates.first().distance)
    }
}
