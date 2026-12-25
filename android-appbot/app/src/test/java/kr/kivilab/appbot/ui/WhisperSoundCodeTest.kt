package kr.kivilab.appbot.ui

import kotlin.math.*
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class WhisperSoundCodeTest {
    private fun tone(hz: Double, amplitude: Double, n: Int = 16000) = ShortArray(n) {
        (amplitude * sin(2*PI*hz*it/16000)).roundToInt().toShort()
    }
    private fun vowelLike(n: Int = 16000) = ShortArray(n) {
        (3500*sin(2*PI*500*it/16000)+1800*sin(2*PI*1500*it/16000)+
            1200*sin(2*PI*2250*it/16000)+900*sin(2*PI*3000*it/16000)).roundToInt().toShort()
    }
    private fun d(a: ShortArray) = checkNotNull(WhisperSoundCode.describe(a,a.size))
    private fun invariant(a: ShortArray): WhisperSoundCode.Descriptor {
        val original = a.copyOf(); val desc = d(a)
        assertArrayEquals(original,a)
        assertTrue(desc.lowFraction in 0.0..1.0 && desc.highFraction in 0.0..1.0)
        assertTrue(desc.interior.all { it.isFinite() && it <= 0.0 && it >= ln(1e-4)-1e-9 })
        assertTrue(desc.activeFrames in 0..desc.frames)
        return desc
    }
    @Test fun quietNotDiscarded() {
        val normal=vowelLike(); val quiet=ShortArray(normal.size){(normal[it]/8.0).roundToInt().toShort()}
        val a=invariant(normal); val b=invariant(quiet)
        assertEquals(WhisperSoundCode.Hint.NONE,a.hint); assertEquals(a.hint,b.hint)
        assertEquals(48,a.interior.size); assertEquals(48,b.interior.size)
        assertTrue(a.interior.zip(b.interior).all { abs(it.first-it.second)<.05 })
    }
    @Test fun pureOuterHintsRemainMetadata() {
        val low=invariant(tone(125.0,6000.0)); val high=invariant(tone(7750.0,6000.0))
        assertEquals(WhisperSoundCode.Hint.LOW_TONE,low.hint)
        assertEquals(WhisperSoundCode.Hint.HIGH_TONE,high.hint)
        assertTrue(low.lowFraction>.9); assertTrue(high.highFraction>.9)
        assertEquals(48,low.interior.size); assertEquals(48,high.interior.size)
    }
    @Test fun diffuseAndImpulseAreSoftHints() {
        val r=Random(17); val noise=ShortArray(16000){ r.nextInt(-3000,3001).toShort() }
        val impulse=ShortArray(16000); impulse[8000]=20000
        assertEquals(WhisperSoundCode.Hint.DIFFUSE,invariant(noise).hint)
        assertTrue(invariant(impulse).hint in setOf(WhisperSoundCode.Hint.TRANSIENT,WhisperSoundCode.Hint.DIFFUSE))
    }
    @Test fun mixedToneAndQuietVowelLikeNotHardGated() {
        val a=vowelLike(); val b=tone(125.0,5000.0); val c=tone(7750.0,4000.0)
        val mixed=ShortArray(a.size){(a[it].toInt()+b[it]+c[it]).toShort()}
        assertEquals(WhisperSoundCode.Hint.NONE,invariant(mixed).hint)
    }
    @Test fun silenceInvalidAndBorrowedTail() {
        val empty=ShortArray(512); assertEquals(WhisperSoundCode.Hint.SILENT,d(empty).hint)
        for (n in listOf(-1,0,511,513,Int.MAX_VALUE)) assertNull(WhisperSoundCode.describe(empty,n))
        val a=vowelLike(512); val appended=a+ShortArray(3000){32767}
        assertEquals(d(a),WhisperSoundCode.describe(appended,a.size))
        assertNull(WhisperSoundCode.describe(ShortArray(288001),288001))
    }
    @Test fun digitalSilenceMustCoverEntireBorrowedSpanIncludingIncompleteFftTail() {
        val tail = ShortArray(673).also { it[it.lastIndex] = 1 }
        assertNull(WhisperSoundCode.hint(tail, tail.size))
        assertNull(WhisperSoundCode.describe(tail, tail.size))
        assertEquals(WhisperSoundCode.Hint.SILENT, WhisperSoundCode.hint(tail, 512))
        assertEquals(WhisperSoundCode.Hint.SILENT, WhisperSoundCode.describe(tail, 512)?.hint)
    }
    @Test fun hintOnlyMatchesDescriptorWithoutChangingBorrowedPcm() {
        val rng=Random(111)
        for (n in listOf(512, 673, 4000, 16000, 288000)) {
            val cases=listOf(ShortArray(n), tone(125.0,200.0,n), tone(7750.0,1000.0,n),
                vowelLike(n), ShortArray(n){rng.nextInt(-3000,3001).toShort()},
                ShortArray(n){if(it in n/3 until minOf(n/3+500,n)) rng.nextInt(-2200,2201).toShort() else 0})
            for(a in cases) {
                val original=a.copyOf()
                assertEquals(WhisperSoundCode.describe(a,n)?.hint,WhisperSoundCode.hint(a,n))
                assertArrayEquals(original,a)
            }
        }
        val a=vowelLike(512)
        assertEquals(WhisperSoundCode.hint(a,512),WhisperSoundCode.hint(a+ShortArray(1024){32767},512))
        for(n in listOf(-1,0,511,513,Int.MAX_VALUE)) assertNull(WhisperSoundCode.hint(a,n))
        assertNull(WhisperSoundCode.hint(ShortArray(288001),288001))
    }
    @Test fun hintOnlyCancellationMatchesBorrowedDescriptor() {
        val a=vowelLike(288000)
        for (limit in listOf(1,10,1802,3000,3596)) {
            var full=0; var fast=0
            assertEquals(WhisperSoundCode.describe(a,a.size){++full<limit}?.hint,
                WhisperSoundCode.hint(a,a.size){++fast<limit})
            assertEquals(full,fast)
        }
    }
    @Test fun rollingFrameRmsIsBitExactAgainstFullFrameScan() {
        val rng = Random(20261225)
        for (n in listOf(512, 513, 671, 672, 673, 16000, 32000, 288000)) {
            val samples = listOf(
                ShortArray(n), ShortArray(n) { Short.MIN_VALUE },
                ShortArray(n) { if (it % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE },
                ShortArray(n) { rng.nextInt(-32768, 32768).toShort() },
                ShortArray(n) { if (it == n - 1) 1.toShort() else 0.toShort() }
            )
            for (pcm in samples) {
                val expected = DoubleArray(1 + (n - 512) / 160) { f ->
                    var power = 0.0
                    for (i in 0 until 512) {
                        val x = pcm[f * 160 + i].toDouble()
                        power += x*x
                    }
                    sqrt(power/512)
                }
                val original = pcm.copyOf()
                val actual = DoubleArray(expected.size)
                var checks = 0
                val max = checkNotNull(WhisperSoundCode.fillFrameRms(pcm, actual) { checks++; true })
                assertEquals(expected.size, checks)
                assertEquals(expected.maxOrNull()!!.toRawBits(), max.toRawBits())
                for (i in expected.indices) assertEquals(expected[i].toRawBits(), actual[i].toRawBits())
                assertArrayEquals(original, pcm)
            }
        }
    }
    @Test fun boundedAndCancelable() {
        val a=vowelLike(288000); val start=System.nanoTime(); val max=invariant(a)
        assertEquals(1797,max.frames); assertEquals(48,max.interior.size)
        println("SoundCode max host elapsed ns="+(System.nanoTime()-start))
        var checks=0; assertNull(WhisperSoundCode.describe(a,a.size){++checks<10})
        assertEquals(10,checks)
        var secondPass=0; assertNull(WhisperSoundCode.describe(a,a.size){++secondPass<1802})
        assertEquals(1802,secondPass)
    }
}
