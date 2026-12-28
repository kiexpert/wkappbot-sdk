package kr.kivilab.appbot.ui

import kotlin.math.sqrt
import kotlin.math.atan2
import kotlin.math.sin
import kotlin.math.cos

/** Unit quaternion active rotation from current screen frame (+X right, +Y top,
 * +Z out of screen) into initial visible screen frame. Not geographic orientation
 * or a direction to a person. Timestamp is Android's monotonic elapsed nanos. */
internal data class DictationOrientationSample(
    val x: Float, val y: Float, val z: Float, val w: Float, val elapsedNanos: Long,
    val level: DictationLevelFrame? = null,
)

/** Current displayed screen -> session-horizontal reference. Z is up, X/Y have
 * arbitrary session-relative yaw. No compass heading, translation or position. */
internal data class DictationLevelFrame(val x: Float, val y: Float, val z: Float, val w: Float)

/** Ephemeral UI publication is bound to its exact service instance and capture epoch.
 * A newly active session must not render an older baseline even between polling ticks. */
internal data class DictationOrientationObservation(
    val owner: Any, val epoch: Long, val sample: DictationOrientationSample,
) {
    fun current(activeOwner: Any?, activeEpoch: Long?, now: Long): DictationOrientationSample? =
        sample.takeIf { owner === activeOwner && epoch == activeEpoch &&
            now >= sample.elapsedNanos &&
            now - sample.elapsedNanos <= DictationOrientationObserver.MAX_AGE_NANOS }
}

internal class DictationOrientationObserver {
    companion object {
        const val MAX_AGE_NANOS = 250_000_000L
        private const val NORM_TOLERANCE = .02
        private val SQRT_HALF = sqrt(.5)
    }

    private data class Q(val x: Double, val y: Double, val z: Double, val w: Double) {
        fun unit(): Q? {
            val n = sqrt(x*x+y*y+z*z+w*w)
            return if (!n.isFinite() || n < .000001) null else Q(x/n,y/n,z/n,w/n)
        }
        fun inverse() = Q(-x,-y,-z,w)
        operator fun times(b: Q) = Q(
            w*b.x+x*b.w+y*b.z-z*b.y,
            w*b.y-x*b.z+y*b.w+z*b.x,
            w*b.z+x*b.y-y*b.x+z*b.w,
            w*b.w-x*b.x-y*b.y-z*b.z,
        )
    }
    private var origin: Q? = null
    private var horizontalOrigin: Q? = null
    private var recent: DictationOrientationSample? = null
    private var lastTime = -1L

    fun clear() { origin = null; horizontalOrigin = null; recent = null; lastTime = -1L }

    /**
     * Sensor rotation vector is x/y/z[,w[,accuracy]]; accuracy field is not pose.
     * Convert current displayed axes to Android natural device axes. Positive
     * quarter-turn follows Android Surface.ROTATION_90 = (Y,-X,Z).
     */
    fun observe(values: FloatArray, elapsedNanos: Long, now: Long,
                registrationNanos: Long, screenQuarterTurns: Int, gravityReferenced: Boolean = false): DictationOrientationSample? {
        if (elapsedNanos <= lastTime) return snapshot(now)
        if (elapsedNanos <= 0 || elapsedNanos < registrationNanos ||
            now < elapsedNanos || now - elapsedNanos > MAX_AGE_NANOS ||
            values.size !in 3..5 || screenQuarterTurns !in 0..3) {
            recent = null
            return null
        }
        lastTime = elapsedNanos
        val x = values[0].toDouble()
        val y = values[1].toDouble()
        val z = values[2].toDouble()
        val xyz = x*x+y*y+z*z
        val w = if (values.size >= 4) values[3].toDouble() else sqrt((1.0-xyz).coerceAtLeast(0.0))
        val norm = xyz+w*w
        if (!norm.isFinite() || kotlin.math.abs(norm - 1) > NORM_TOLERANCE) {
            recent = null
            return null
        }
        val natural = Q(x,y,z,w).unit() ?: run { recent = null; return null }
        val screen = when (screenQuarterTurns) {
            0 -> Q(0.0,0.0,0.0,1.0)
            1 -> Q(0.0,0.0,SQRT_HALF,SQRT_HALF)
            2 -> Q(0.0,0.0,1.0,0.0)
            else -> Q(0.0,0.0,-SQRT_HALF,SQRT_HALF)
        }
        val current = natural * screen
        val reference = origin ?: current.also { origin = it }
        // Android rotation-vector and game-vector frames have Z perpendicular
        // to ground. Remove only initial yaw so the plane remains horizontal.
        // If screen right is almost vertical, derive initial yaw from screen top.
        // Never publish the original magnetic/absolute orientation.
        val level = if (gravityReferenced) {
            val heading = horizontalOrigin ?: horizontalHeading(current).also { horizontalOrigin = it }
            (heading.inverse() * current).unit()?.let {
                val sign = if (it.w < 0) -1 else 1
                DictationLevelFrame((it.x*sign).toFloat(), (it.y*sign).toFloat(),
                    (it.z*sign).toFloat(), (it.w*sign).toFloat())
            }
        } else {
            horizontalOrigin = null
            null
        }
        val q = (reference.inverse() * current).unit() ?: run { recent = null; return null }
        // q and -q encode identical rotations. Canonicalize hemisphere for display.
        val scale = if (q.w < 0) -1 else 1
        return DictationOrientationSample((q.x*scale).toFloat(), (q.y*scale).toFloat(),
            (q.z*scale).toFloat(), (q.w*scale).toFloat(), elapsedNanos, level).also { recent = it }
    }

    private fun horizontalHeading(q: Q): Q {
        val rightX = 1 - 2*(q.y*q.y+q.z*q.z)
        val rightY = 2*(q.x*q.y+q.w*q.z)
        val yaw = if (rightX*rightX+rightY*rightY > .25) {
            atan2(rightY,rightX)
        } else {
            val topX = 2*(q.x*q.y-q.w*q.z)
            val topY = 1 - 2*(q.x*q.x+q.z*q.z)
            atan2(-topX,topY)
        }
        return Q(0.0,0.0,sin(yaw/2),cos(yaw/2))
    }

    fun snapshot(now: Long): DictationOrientationSample? {
        recent = recent?.takeIf { now >= it.elapsedNanos && now - it.elapsedNanos <= MAX_AGE_NANOS }
        return recent
    }
}
