package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class Rank15CandidateSearchTest {
    private fun code(a: Int, b: Int, c: Int, d: Int, e: Int) =
        (a shl 12) or (b shl 9) or (c shl 6) or (d shl 3) or e
    private val a = code(0,1,2,3,4)
    private val b = code(4,3,2,1,0)
    private fun obs(id: Int, vararg tokens: Int) = Rank15CandidateSearch.Observation(id,tokens)
    @Test fun fixedDtwWeights() {
        assertEquals(0,Rank15CandidateSearch.dtw24(IntArray(24){a},IntArray(24){a}))
        assertEquals(48*Integer.bitCount(a xor b),Rank15CandidateSearch.dtw24(IntArray(24){a},IntArray(24){b}))
    }
    @Test fun independentDtwMatrixOracle() {
        // Independent full matrix reference checks exact weighted DP with band,
        // including random valid 15-bit rank patterns and unequal sequences.
        val random = java.util.Random(123L)
        fun seq() = IntArray(24) {
            val ranks=(0..7).toMutableList()
            java.util.Collections.shuffle(ranks,random)
            ranks.take(5).fold(0) { x,y -> (x shl 3) or y }
        }
        repeat(192) {
            val x=seq(); val y=seq();val matrix=Array(25) { IntArray(25) { 30000 } }
            for (i in 1..24) for (j in 1..24) if (kotlin.math.abs(i-j)<=4) {
                val h=Integer.bitCount(x[i-1] xor y[j-1])
                matrix[i][j]=if(i==1&&j==1)2*h else
                    minOf(matrix[i-1][j-1]+2*h,matrix[i-1][j]+h,matrix[i][j-1]+h)
            }
            assertEquals(matrix[24][24],Rank15CandidateSearch.dtw24(x,y))
        }
    }
    @Test fun exactOriginalCandidateOnly() {
        val bank=Rank15CandidateSearch.build(listOf(obs(634,a,a,b),obs(635,b,a,a)))!!
        val result=bank.query(intArrayOf(a,a,b))
        assertEquals(Rank15CandidateSearch.Status.CANDIDATE_ONLY,result.status)
        assertEquals(634,result.candidates.first().canonicalSyllableId)
        assertFalse(result.topTied)
    }
    @Test fun noCutoffTieTruncation() {
        val bank=Rank15CandidateSearch.build((634..640).map { obs(it,a) })!!
        val result=bank.query(intArrayOf(a))
        assertEquals(7,result.candidates.size)
        assertTrue(result.topTied)
    }
    @Test fun capOverflowAbstains() {
        val bank=Rank15CandidateSearch.build((634..674).map { obs(it,a) })!!
        val result=bank.query(intArrayOf(a))
        assertEquals(Rank15CandidateSearch.Status.SHORTLIST_OVERFLOW,result.status)
        assertTrue(result.candidates.isEmpty())
    }
    @Test fun invalidAndEmptyDoNotPredict() {
        assertNull(Rank15CandidateSearch.build(listOf(obs(634,0))))
        assertNull(Rank15CandidateSearch.build(listOf(obs(898,a))))
        assertNull(Rank15CandidateSearch.build(List(11){obs(634,a)}))
        val empty=Rank15CandidateSearch.build(emptyList())!!
        assertEquals(Rank15CandidateSearch.Status.EMPTY_BANK,empty.query(intArrayOf(a)).status)
        assertEquals(Rank15CandidateSearch.Status.INVALID_SEQUENCE,empty.query(intArrayOf(32768)).status)
    }
    @Test fun defensiveSampling() {
        val seq=intArrayOf(a,b,a)
        val bank=Rank15CandidateSearch.build(listOf(Rank15CandidateSearch.Observation(634,seq)))!!
        seq.fill(0)
        assertEquals(634,bank.query(intArrayOf(a,b,a)).candidates.single().canonicalSyllableId)
    }
}
