package kr.kivilab.appbot.research

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class PublicWordReviewScoreTest {
    private val zero = DoubleArray(324)
    private val scale = DoubleArray(324) { 2.0 }

    @Test fun knownDistancesTiesAndNoAcceptance() {
        val one = DoubleArray(324).apply { this[0] = 4.0 }
        val result = PublicWordReviewScore.rank(zero, zero, scale, listOf(
            PublicWordReviewScore.Reference("b", zero),
            PublicWordReviewScore.Reference("a", zero),
            PublicWordReviewScore.Reference("c", one),
            PublicWordReviewScore.Reference("c", DoubleArray(324) { 8.0 }),
        ))
        assertEquals(listOf("a", "b", "c"), result.map { it.label })
        assertEquals(listOf(0.0, 0.0, 2.0), result.map { it.distance })
        assertTrue(result.none { it.autoAccept })
    }

    @Test fun exactLittleEndianAndInvalidInputFailClosed() {
        val bytes = ByteBuffer.allocate(324 * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(324) { bytes.putDouble(it.toDouble()) }
        assertArrayEquals(DoubleArray(324) { it.toDouble() }, PublicWordReviewScore.decodeLE(bytes.array()), 0.0)
        assertTrue(runCatching { PublicWordReviewScore.decodeLE(ByteArray(8)) }.isFailure)
        assertTrue(runCatching { PublicWordReviewScore.rank(zero, zero, zero, emptyList()) }.isFailure)
        assertTrue(runCatching { PublicWordReviewScore.rank(DoubleArray(324) { Double.NaN }, zero, scale, emptyList()) }.isFailure)
        assertTrue(PublicWordReviewScore.rank(zero, zero, scale, emptyList()).isEmpty())
    }
}
