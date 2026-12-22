package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

class AnonymousSpeakerTracksTest {
    private val a=floatArrayOf(1f,0f,0f)
    private val b=floatArrayOf(0f,1f,0f)
    private val c=floatArrayOf(0f,0f,1f)
    private fun o(id:Int, v:FloatArray?, seconds:Float=2.5f, votes:Map<Int,Float> = emptyMap()) =
        AnonymousSpeakerTracks.Observation(id,v,votes,seconds)
    @Test fun unknownCountAndWindowPermutation() {
        val t=AnonymousSpeakerTracks(3)
        assertEquals(mapOf(0 to 0,1 to 1), t.assign(listOf(o(0,a),o(1,b))))
        assertEquals(mapOf(7 to 1,8 to 0,9 to 2), t.assign(listOf(o(7,b),o(8,a),o(9,c))))
    }
    @Test fun conflictingTemporalAndSimilarEmbeddingAbstain() {
        val t=AnonymousSpeakerTracks(3)
        t.assign(listOf(o(0,a),o(1,b)))
        assertEquals(mapOf<Int,Int?>(2 to null,3 to null),
            t.assign(listOf(o(2,floatArrayOf(1f,1f,0f)),o(3,b,votes=mapOf(0 to 2f)))))
        assertEquals(2,t.trackCount)
    }
    @Test fun duplicateCompetingForOneTrackAbstain() {
        val t=AnonymousSpeakerTracks(3)
        t.assign(listOf(o(0,a)))
        assertEquals(mapOf<Int,Int?>(1 to null,2 to null),t.assign(listOf(o(1,a),o(2,a))))
    }
    @Test fun shortMixedInvalidVectorsAbstain() {
        val t=AnonymousSpeakerTracks(3)
        assertEquals(mapOf<Int,Int?>(1 to null,2 to null,3 to null,4 to null,5 to null), t.assign(listOf(
            o(1,null),o(2,a,.3f),o(3,floatArrayOf(Float.NaN,0f,0f)),o(4,floatArrayOf(1f)),o(5,floatArrayOf(0f,0f,0f)))))
        assertEquals(0,t.trackCount)
    }
    @Test fun resetAndCap() {
        val t=AnonymousSpeakerTracks(3,1)
        assertEquals(mapOf<Int,Int?>(0 to 0,1 to null),t.assign(listOf(o(0,a),o(1,b))))
        t.reset()
        assertEquals(0,t.trackCount)
        assertEquals(mapOf(1 to 0),t.assign(listOf(o(1,b))))
    }
    @Test fun callerVectorNotRetainedOrMutated() {
        val t=AnonymousSpeakerTracks(3)
        val input=a.copyOf()
        t.assign(listOf(o(0,input)))
        assertArrayEquals(a,input,0f)
        input[0]=0f; input[1]=1f
        assertEquals(mapOf(1 to 0),t.assign(listOf(o(1,a))))
    }
}
