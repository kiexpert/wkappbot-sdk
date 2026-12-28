package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

class DictationOrientationSampleTest {
    @org.junit.Test fun publicationNeverSurvivesServiceOrEpochChangeOrAge() {
        val service = Any()
        val measured = DictationOrientationSample(0f, 0f, 0f, 1f, 1_000_000_000L)
        val observation = DictationOrientationObservation(service, 4L, measured)
        check(observation.current(service, 4L, measured.elapsedNanos + 250_000_000L) == measured)
        check(observation.current(service, 4L, measured.elapsedNanos + 250_000_001L) == null)
        check(observation.current(service, 5L, measured.elapsedNanos) == null)
        check(observation.current(Any(), 4L, measured.elapsedNanos) == null)
        check(observation.current(service, null, measured.elapsedNanos) == null)
        check(observation.current(service, 4L, measured.elapsedNanos - 1) == null)
    }

    private val o = DictationOrientationObserver()
    private val t = 1_000_000_000L
    private val h = sqrt(.5).toFloat()
    private val identity = floatArrayOf(0f,0f,0f,1f)
    private fun sample(v: FloatArray, at: Long = t, now: Long = at, turns: Int = 0, start: Long = t) =
        o.observe(v, at, now, start, turns)
    private fun assertQ(s: DictationOrientationSample?, x: Float=0f, y: Float=0f, z: Float=0f, w: Float=1f) {
        requireNotNull(s)
        assertEquals(x,s.x,1e-5f); assertEquals(y,s.y,1e-5f); assertEquals(z,s.z,1e-5f); assertEquals(w,s.w,1e-5f)
    }

    @Test fun levelFrameRemovesInitialYawButPreservesGravityTilt() {
        val tilt = floatArrayOf(h,0f,0f,h)
        val first = o.observe(tilt,t,t,t,0,true)!!
        assertQ(first)
        assertEquals(h,first.level!!.x,1e-5f)
        assertEquals(h,first.level.w,1e-5f)
        val flat = o.observe(identity,t+1,t+1,t,0,true)!!
        assertEquals(0f,flat.level!!.x,1e-5f)
        assertEquals(1f,flat.level.w,1e-5f)
        o.clear()
        val heading = o.observe(floatArrayOf(0f,0f,h,h),t+2,t+2,t,0,true)!!
        assertEquals(0f,heading.level!!.z,1e-5f)
        assertEquals(1f,heading.level.w,1e-5f)
    }

    @Test fun levelFrameRequiresGravityProvenanceAndResetsWithSession() {
        assertNull(sample(identity)!!.level)
        val positive = o.observe(floatArrayOf(h,0f,0f,h),t+1,t+1,t,0,true)!!.level!!
        val negative = o.observe(floatArrayOf(-h,0f,0f,-h),t+2,t+2,t,0,true)!!.level!!
        assertEquals(positive.x,negative.x,1e-5f)
        assertEquals(positive.w,negative.w,1e-5f)
        assertNull(o.observe(floatArrayOf(Float.NaN,0f,0f,1f),t+3,t+3,t,0,true))
        o.clear()
        assertNull(sample(identity,t+4)!!.level)
    }
    @Test fun horizontalFallbackWhenScreenRightVerticalAndDisplayRemaps() {
        val first = o.observe(floatArrayOf(0f,h,0f,h),t,t,t,0,true)!!
        // Initial right is vertical; top establishes arbitrary horizontal yaw.
        assertEquals(h,first.level!!.y,1e-5f)
        assertEquals(h,first.level.w,1e-5f)
        o.clear()
        val remapped = o.observe(identity,t+1,t+1,t,1,true)!!
        assertEquals(0f,remapped.level!!.z,1e-5f)
        assertEquals(1f,remapped.level.w,1e-5f)
    }

    @Test fun firstValidPoseIsIdentityAndNoAbsoluteHeadingLeaves() {
        assertQ(sample(floatArrayOf(0f,0f,h,h)))
        assertQ(sample(floatArrayOf(0f,0f,1f,0f),t+1),z=h,w=h)
    }
    @Test fun relativeQuaternionPreservesTiltAndDirection() {
        assertQ(sample(identity))
        assertQ(sample(floatArrayOf(h,0f,0f,h),t+1),x=h,w=h)
        assertQ(sample(floatArrayOf(0f,-h,0f,h),t+2),y=-h,w=h)
    }
    @Test fun AndroidScreenQuarterTurnUsesDisplayedAxes() {
        assertQ(sample(identity))
        assertQ(sample(identity,t+1,turns=1),z=h,w=h)
        assertQ(sample(identity,t+2,turns=2),z=1f,w=0f)
        assertQ(sample(identity,t+3,turns=3),z=-h,w=h)
        // Natural device turns -90 while display remaps +90: displayed basis is unchanged.
        assertQ(sample(floatArrayOf(0f,0f,-h,h),t+4,turns=1))
    }
    @Test fun equivalentThreeAndFiveValueSensorVectorsAndHemisphere() {
        assertQ(sample(floatArrayOf(0f,0f,0f)))
        assertQ(sample(floatArrayOf(0f,0f,h,h,Float.NaN),t+1),z=h,w=h)
        assertQ(sample(floatArrayOf(0f,0f,-h,-h),t+2),z=h,w=h)
    }
    @Test fun rejectsInvalidNonUnitAndUnknownScreenRotation() {
        assertNull(sample(floatArrayOf(Float.NaN,0f,0f,1f)))
        assertNull(sample(floatArrayOf(0f,0f,0f,0f),t+1))
        assertNull(sample(floatArrayOf(0f,0f,2f),t+2))
        assertNull(sample(identity,t+3,turns=4))
        assertQ(sample(identity,t+4))
    }
    @Test fun staleFuturePreRegistrationAndOutOfOrderNeverPromoteNewSample() {
        assertNull(sample(identity,t-1))
        assertNull(sample(identity,t,now=t-1))
        assertNull(sample(identity,t,now=t+DictationOrientationObserver.MAX_AGE_NANOS+1))
        val fresh=sample(identity,t+1)!!
        assertEquals(fresh,sample(floatArrayOf(h,0f,0f,h),t,now=t+2))
        assertNull(o.snapshot(t+1+DictationOrientationObserver.MAX_AGE_NANOS+1))
        assertNull(o.snapshot(t+2))
    }
    @Test fun clearingResetsSessionAndRejectsLatePriorPose() {
        assertQ(sample(identity))
        assertQ(sample(floatArrayOf(h,0f,0f,h),t+1),x=h,w=h)
        o.clear()
        assertNull(o.snapshot(t+2))
        assertNull(sample(identity,t+1,start=t+2))
        assertQ(sample(floatArrayOf(h,0f,0f,h),t+2,start=t+2))
    }
}
