package kr.kivilab.appbot.ui
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class Rank15ObservationArchiveTest {
    private fun bytes(name:String):ByteArray = listOf("src/main/assets","app/src/main/assets","android-appbot/app/src/main/assets")
        .map{File(it,name)}.first{it.isFile}.readBytes()
    private fun base()=requireNotNull(Rank15PublicCandidateBundle.load(ByteArrayInputStream(bytes(Rank15PublicCandidateBundle.ASSET_PATH))))
    private fun data()=bytes(Rank15ObservationArchive.ASSET_PATH)
    private fun load(d:ByteArray)=Rank15ObservationArchive.load(ByteArrayInputStream(d),base())
    @Test fun exactArchiveAndOldBank() {
        val b=base();val a=requireNotNull(load(data()))
        assertEquals(619,b.labelCount);assertEquals(4770,b.observationCount)
        assertEquals(399,a.labelCount);assertEquals(962,a.observationCount)
        assertEquals(894,a.codeObjectCount);assertEquals(752,a.exactReviewKeyCount)
        assertEquals(467,a.observations().count{it.machineWhisper && it.role!=Rank15ObservationArchive.Role.SEQUENCE})
        assertEquals(104,a.observations().count{it.outcome==Rank15ObservationArchive.Outcome.CORRECT_ON_RECORDED_TEST})
    }
    @Test fun everyExactKeyParityAndArchiveIsolation() {
        val a=requireNotNull(load(data()));val rows=a.observations()
        val exhaustive=rows.filter{it.role == Rank15ObservationArchive.Role.REFERENCE}
            .groupBy{requireNotNull(a.sequence(it)).toList()}.mapValues{(_,v)->v.map{it.spelling}.distinct().sorted()}
        var ambiguous=0
        val seen=mutableSetOf<List<Int>>()
        for(row in rows){
            val key=requireNotNull(a.sequence(row)).toList()
            val expected=exhaustive[key]?:emptyList()
            assertEquals(expected,a.reviewExact(key.toIntArray()))
            if(seen.add(key)&&expected.size>1) ambiguous++
        }
        assertEquals(44,ambiguous);assertEquals(894,seen.size)
        assertEquals(142,seen.count{it !in exhaustive})
        assertTrue(a.reviewExact(intArrayOf(0)).isEmpty())
    }
    @Test fun integrityFailuresAndSizeCap() {
        val d=data()
        assertNull(load(d.copyOf(d.size-1)));assertNull(load(d+byteArrayOf(0)))
        d[100]=(d[100].toInt() xor 1).toByte();assertNull(load(d))
    }
}
