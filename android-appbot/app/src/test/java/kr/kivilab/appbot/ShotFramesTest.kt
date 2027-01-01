package kr.kivilab.appbot

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ShotFramesTest {
    /** A frame of RGBA bytes with [rowStride] per row, every byte of a row at [x] * 4 + [y] * 100 (and padding 0x7F). */
    private fun frame(width: Int, height: Int, rowStride: Int, pixelStride: Int = 4): ByteBuffer {
        val buf = ByteBuffer.allocate(rowStride * height)
        for (y in 0 until height) for (x in 0 until width) for (b in 0 until 4)
            buf.put(y * rowStride + x * pixelStride + b, (y * 100 + x * 4 + b).toByte())
        for (y in 0 until height) for (i in width * pixelStride until rowStride) buf.put(y * rowStride + i, 0x7F)
        return buf
    }

    @Test fun paddedRowsArePackedBackToBackWithoutShiftingARow() {
        // Three pixels a row, four bytes of padding: the padding must not move any pixel of the next row.
        val packed = ShotFrames.pack(3, 2, 16, 4, frame(3, 2, 16))!!
        assertEquals(24, packed.size)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11), packed.copyOfRange(0, 12))
        assertArrayEquals(byteArrayOf(100, 101, 102, 103, 104, 105, 106, 107, 108, 109, 110, 111), packed.copyOfRange(12, 24))
    }

    @Test fun aFrameWithoutPaddingIsCopiedAsItIs() {
        val packed = ShotFrames.pack(2, 2, 8, 4, frame(2, 2, 8))!!
        assertArrayEquals(ByteArray(16) { ((it / 8) * 100 + (it % 8)).toByte() }, packed)
    }

    @Test fun pixelsThatAreStridedWiderTakeTheirOwnFirstFourBytes() {
        // RGBA_8888 is four bytes a pixel; a wider stride still reads every pixel from its own start.
        val packed = ShotFrames.pack(2, 1, 20, 8, frame(2, 1, 20, pixelStride = 8))!!
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7), packed)
    }

    @Test fun aFrameThatDoesNotFitTheBufferIsNotPacked() {
        val short = frame(3, 2, 16)
        short.limit(16 + 2 * 4 + 3) // the last pixel of the last row is missing
        assertNull(ShotFrames.pack(3, 2, 16, 4, short))
        assertNull(ShotFrames.pack(3, 2, 8, 4, frame(3, 2, 16))) // a row stride narrower than a row
        assertNull(ShotFrames.pack(0, 2, 16, 4, frame(3, 2, 16)))
        assertNull(ShotFrames.pack(3, 0, 16, 4, frame(3, 2, 16)))
    }

    @Test fun thePictureIsHalfTheViewAsTheSoftwareDrawAlwaysMadeIt() {
        assertEquals(540, ShotFrames.half(1080))
        assertEquals(960, ShotFrames.half(1920))
        assertEquals(1, ShotFrames.half(1))
        assertEquals(1, ShotFrames.half(0))
    }

    @Test fun onlyAFramePutOutAfterTheRedrawIsFresh() {
        // 16 ms before the redraw was still being drawn or sat in the reader's queue when the redraw drained it.
        assertFalse(ShotFrames.fresh(984_000_000L, cutoffNanos = 1_000_000_000L))
        assertTrue(ShotFrames.fresh(1_000_000_000L, cutoffNanos = 1_000_000_000L))
        assertTrue(ShotFrames.fresh(1_016_000_000L, cutoffNanos = 1_000_000_000L))
    }

    @Test fun aFrameWithoutAStampIsTakenAsItComes() {
        assertTrue(ShotFrames.fresh(0L, cutoffNanos = 1_000_000_000L))
        assertTrue(ShotFrames.fresh(-1L, cutoffNanos = 1_000_000_000L))
        assertTrue(ShotFrames.fresh(5L, cutoffNanos = 0L)) // no redraw mark: nothing to compare against
    }

    /**
     * A private window on a fake clock: after [redraw] a frame comes [frameAfterMs] later (null: never). Before the
     * redraw it holds an old frame, as the real one does after the page was lent.
     */
    private class Fake(private val frameAfterMs: Long?) : ShotFrames.Window {
        var clock = 0L
        var redraws = 0
        var askedBeforeRedraw = false
        var usedStaleFrame = false
        private var redrawnAt = -1L

        override fun redraw() {
            redraws++
            redrawnAt = clock
        }

        override fun hasFreshFrame(): Boolean {
            if (redrawnAt < 0) {
                askedBeforeRedraw = true
                usedStaleFrame = true // an old frame is on hand from before the redraw
                return true
            }
            return frameAfterMs != null && clock - redrawnAt >= frameAfterMs
        }

        fun run(): ShotFrames.Source = ShotFrames.pick(this, { clock }, { clock += it })
    }

    @Test fun afterAScrollTheFrameTheWindowDrawsIsThePicture() {
        val window = Fake(frameAfterMs = 300)
        assertEquals(ShotFrames.Source.FRAME, window.run())
        assertEquals(1, window.redraws)
        assertEquals(300L, window.clock)
        assertFalse(window.askedBeforeRedraw)
        assertFalse(window.usedStaleFrame)
    }

    @Test fun aFrameAlreadyWaitingRightAfterTheRedrawIsUsedAtOnce() {
        val window = Fake(frameAfterMs = 0)
        assertEquals(ShotFrames.Source.FRAME, window.run())
        assertEquals(0L, window.clock)
    }

    @Test fun aFrameThatArrivesOnTheLastStepIsStillUsed() {
        val window = Fake(frameAfterMs = ShotFrames.FRAME_WAIT_MS)
        assertEquals(ShotFrames.Source.FRAME, window.run())
        assertEquals(ShotFrames.FRAME_WAIT_MS, window.clock)
    }

    @Test fun aWindowThatDrawsNoFrameInTimeFallsBackToTheSoftwareDraw() {
        val window = Fake(frameAfterMs = null)
        assertEquals(ShotFrames.Source.FALLBACK, window.run())
        assertEquals(1, window.redraws)
        assertEquals(ShotFrames.FRAME_WAIT_MS, window.clock)
        assertFalse(window.askedBeforeRedraw)
    }

    @Test fun aFrameLaterThanTheWaitIsNotThePicture() {
        val window = Fake(frameAfterMs = ShotFrames.FRAME_WAIT_MS + ShotFrames.STEP_MS)
        assertEquals(ShotFrames.Source.FALLBACK, window.run())
        assertEquals(ShotFrames.FRAME_WAIT_MS, window.clock)
    }

    /**
     * A window that keeps frames the way the real one does: a frame reaches the listener only when [ShotFrames.fresh]
     * accepts its stamp against the redraw mark; a frame put out before the redraw is dropped as it arrives.
     */
    private class Stamped(private val staleAtMs: Long, private val freshAtMs: Long) : ShotFrames.Window {
        var clock = 1_000L
        private var cutoffNs = 0L
        var redraws = 0
        override fun redraw() {
            redraws++
            cutoffNs = clock * 1_000_000L
        }
        override fun hasFreshFrame(): Boolean {
            if (redraws == 0) return true // an old frame is on hand before the redraw
            // An old frame (stamp 16 ms before the redraw) reaches the listener after it: fresh() drops it.
            if (clock >= staleAtMs && ShotFrames.fresh(cutoffNs - 16_000_000L, cutoffNs)) return true
            // The frame the redraw asked for is put out and arrives freshAtMs after the redraw.
            val stamp = cutoffNs + (clock - 1_000L) * 1_000_000L
            return clock >= freshAtMs && ShotFrames.fresh(stamp, cutoffNs)
        }
        fun run(): ShotFrames.Source = ShotFrames.pick(this, { clock }, { clock += it })
    }

    @Test fun aFramePutOutBeforeTheRedrawDoesNotEndTheWait() {
        val window = Stamped(staleAtMs = 1_020L, freshAtMs = 1_250L)
        assertEquals(ShotFrames.Source.FRAME, window.run())
        assertEquals(1, window.redraws)
        assertEquals(1_250L, window.clock) // not 1_020: the old frame that arrived then was dropped
    }

    @Test fun aWindowOfferingOnlyAnOldFrameFallsBack() {
        val window = Stamped(staleAtMs = 1_020L, freshAtMs = 1_000_000L)
        assertEquals(ShotFrames.Source.FALLBACK, window.run())
        assertEquals(1_000L + ShotFrames.FRAME_WAIT_MS, window.clock)
    }

    @Test fun theSourceWireNamesTellTheThreeOriginsApart() {
        assertEquals("frame", ShotFrames.Source.FRAME.wire)
        assertEquals("onscreen", ShotFrames.Source.ONSCREEN.wire)
        assertEquals("fallback", ShotFrames.Source.FALLBACK.wire)
        assertEquals(3, ShotFrames.Source.values().map { it.wire }.toSet().size)
        assertTrue(ShotFrames.Source.values().none { it.wire.isEmpty() })
    }
}
