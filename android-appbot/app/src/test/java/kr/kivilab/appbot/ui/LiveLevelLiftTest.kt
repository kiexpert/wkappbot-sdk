package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

class LiveLevelLiftTest {
    private val frameSize = 320

    /** Square wave at RMS [dbfs] (dB re full scale), one 20 ms frame. */
    private fun frameAt(dbfs: Double, sign: Int = 1): ShortArray {
        val amp = 10.0.pow(dbfs / 20) * 32767
        return ShortArray(frameSize) { i -> ((if (i % 2 == 0) amp else -amp) * (if (i % 4 < 2) sign else -sign)).toInt().toShort() }
    }

    private fun rms(s: ShortArray, count: Int = s.size): Double {
        var sum = 0.0
        for (i in 0 until count) sum += s[i].toDouble() * s[i]
        return sqrt(sum / count) / 32768
    }

    @Test fun quietSpeechReachesTheTargetWithinThreeFrames() {
        for (dbfs in listOf(-30.0, -40.0, -50.0)) {
            val lift = LiveLevelLift()
            val input = frameAt(dbfs)
            var out = ShortArray(0)
            repeat(3) { out = lift.frame(input, 0, frameSize).copyOf(frameSize) }
            val got = rms(out)
            assertTrue("at $dbfs dBFS the third frame must reach the target, got $got", got > 0.085 && got < 0.115)
        }
    }

    @Test fun fullScaleAfterQuietIsPassedUnchanged() {
        val lift = LiveLevelLift()
        repeat(10) { lift.frame(frameAt(-50.0), 0, frameSize) }
        // Gain 200 falls to 1 across this frame; the per-sample cap keeps every sample at or under full scale.
        val full = frameAt(0.0)
        val out = lift.frame(full, 0, frameSize)
        assertArrayEquals(full, out.copyOf(frameSize))
    }

    @Test fun loudFrameAfterLiftedQuietStaysInRange() {
        val lift = LiveLevelLift()
        repeat(10) { lift.frame(frameAt(-50.0), 0, frameSize) }
        val loud = ShortArray(frameSize) { i -> if (i % 2 == 0) 16000 else -16000 }
        val out = lift.frame(loud, 0, frameSize)
        var peak = 0
        for (i in 0 until frameSize) peak = maxOf(peak, abs(out[i].toInt()))
        assertTrue("peak $peak must be within full scale", peak <= 32767)
    }

    @Test fun silenceStaysBelowTheTarget() {
        val lift = LiveLevelLift()
        val hiss = ShortArray(frameSize) { i -> if (i % 2 == 0) 1 else -1 }
        var out = ShortArray(0)
        repeat(10) { out = lift.frame(hiss, 0, frameSize).copyOf(frameSize) }
        assertTrue("one-LSB hiss must stay below the target", rms(out) < LiveLevelLift.TARGET)
        val zeros = lift.frame(ShortArray(frameSize), 0, frameSize)
        assertEquals(0, zeros[0].toInt())
    }

    @Test fun callerPcmIsNeverWritten() {
        val lift = LiveLevelLift()
        val input = frameAt(-40.0)
        val before = input.copyOf()
        repeat(5) { lift.frame(input, 0, frameSize) }
        assertArrayEquals(before, input)
    }

    @Test fun offsetAndCountSelectTheSamples() {
        val lift = LiveLevelLift()
        val pcm = ShortArray(frameSize * 2) { i -> if (i < frameSize) 0 else frameAt(-30.0)[i - frameSize] }
        val out = lift.frame(pcm, frameSize, frameSize)
        assertTrue(rms(out, frameSize) > 0.05)
    }

    @Test fun readoutsReportTheUtteranceLevelAndTheLift() {
        val lift = LiveLevelLift()
        assertNull(lift.inputDbfs())
        assertNull(lift.liftDb())
        lift.beginUtterance()
        repeat(3) { lift.frame(frameAt(-30.0), 0, frameSize) }
        assertEquals(-30, lift.inputDbfs()!!)
        assertTrue("a -30 dBFS input needs about 10 dB of lift, got ${lift.liftDb()}", lift.liftDb()!! in 9..11)
    }

    @Test fun gainCarriesAcrossUtterancesOfOneCapture() {
        val lift = LiveLevelLift()
        repeat(3) { lift.frame(frameAt(-50.0), 0, frameSize) }
        lift.beginUtterance()
        assertNull(lift.inputDbfs())
        val out = lift.frame(frameAt(-50.0), 0, frameSize)
        assertTrue("the second utterance starts already lifted", rms(out, frameSize) > 0.085)
    }
}
