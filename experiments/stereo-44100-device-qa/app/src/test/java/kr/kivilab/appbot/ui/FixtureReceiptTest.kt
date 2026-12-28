package kr.kivilab.appbot.ui

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class FixtureReceiptTest {
    private fun phase(m:FixtureReceipt,l:Int,r:Int,windows:Int=25,amp:Int=8500,startMs:Long=0L){
        for(i in 0 until windows*320){
            fun sample(hz:Int)=(amp*sin(2*PI*hz*i/16000)).toInt().toShort()
            m.observe(sample(l),sample(r),startMs+(i/320)*20)
        }
    }
    @Test fun distinctRequiresBothOrderedPhases(){
        val m=FixtureReceipt()
        phase(m,2600,1000);assertFalse(m.distinctReceived)
        phase(m,1000,2600);assertFalse(m.distinctReceived)
        phase(m,2600,1000,24);assertFalse(m.distinctReceived)
        phase(m,2600,1000,1);assertTrue(m.distinctReceived)
        assertFalse(m.duplicateReceived)
    }
    @Test fun duplicateRequiresBothOrderedPhases(){
        val m=FixtureReceipt();phase(m,1000,1000);assertFalse(m.duplicateReceived)
        phase(m,2600,2600);assertTrue(m.duplicateReceived);assertFalse(m.distinctReceived)
        m.reset();assertFalse(m.duplicateReceived);assertEquals(0,m.windows)
    }
    @Test fun acceptedStreakStartIsFirstWindowNotConfirmation(){
        val m=FixtureReceipt();phase(m,1000,2600,startMs=900)
        phase(m,2600,1000,startMs=2000)
        assertArrayEquals(longArrayOf(900,2000,0,0),m.observationStarts())
        assertArrayEquals(longArrayOf(1380,2480,0,0),m.observationEnds())
        phase(m,1000,2600,startMs=3000)
        assertEquals(900L,m.observationStarts()[0])
        m.reset();assertArrayEquals(LongArray(4),m.observationStarts())
    }
    @Test fun unrelatedQuietOrShortWindowsReject(){
        val m=FixtureReceipt();phase(m,700,1700,100)
        phase(m,1000,2600,25,100);phase(m,2600,1000,25,100)
        phase(m,1000,2600,24);phase(m,2600,1000,25)
        assertFalse(m.distinctReceived);assertFalse(m.duplicateReceived)
    }
}
