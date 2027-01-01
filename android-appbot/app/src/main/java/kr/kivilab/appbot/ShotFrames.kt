package kr.kivilab.appbot

import java.nio.ByteBuffer

/**
 * The picture a screenshot takes of a page that is not on screen, and the pixels of the frame that the private
 * window it is lent to drew.
 *
 * That window is a Presentation on a private virtual display (see [BrowserShot]); what it draws goes to an
 * ImageReader. The frame is taken only after the page was made to draw again ([Window.redraw]): a frame put out
 * before that is from before the picture was asked for, whether it reached the listener earlier, waited in the
 * reader's queue, or was still being drawn. [fresh] keeps only a frame put out after the redraw. Without one in
 * [FRAME_WAIT_MS] the caller falls back to the software draw and says so ([Source]), so a picture that may be
 * blank after a scroll is never handed out as one the display drew.
 *
 * An Image plane pads every row to [rowStride] bytes and a Bitmap does not: [pack] copies each row from its own
 * start, so the padding never shifts a row sideways and every pixel stays where the page has it.
 */
internal object ShotFrames {
    /** Bytes per pixel of the RGBA_8888 frames the private display is read in. */
    const val PIXEL_BYTES = 4
    /** How long the picture waits for a frame put out after [Window.redraw]. */
    const val FRAME_WAIT_MS = 1_500L
    /** How long one step of the wait sleeps. */
    const val STEP_MS = 50L

    /** Where the picture came from; [wire] is what the screenshot answer's `source` field says. */
    enum class Source(val wire: String) {
        /** The frame the page's private display drew: the page as the screen would show it, at any scroll. */
        FRAME("frame"),
        /** The page is in front: the software draw of the visible page, as before. */
        ONSCREEN("onscreen"),
        /** No frame came in time: the software draw, which may paint a scrolled page blank or at the wrong scale. */
        FALLBACK("fallback"),
    }

    /** The private window a page is lent to, as far as the wait is concerned. */
    interface Window {
        /**
         * Lets go of every frame put out so far and of what the reader still queues, marks the moment, and asks
         * the page to draw again.
         */
        fun redraw()
        /** True when a frame put out after [redraw], by [fresh], is waiting. */
        fun hasFreshFrame(): Boolean
    }

    /** The size of the picture for [size] px on screen: half, as the software draw always made it, and at least 1. */
    fun half(size: Int): Int = if (size > 1) size / 2 else 1

    /**
     * Whether a frame put out at [stampNanos] (the Image's own timestamp, same clock as `System.nanoTime`) is the
     * picture asked for by a redraw marked at [cutoffNanos]: only a frame put out at or after that mark. A frame
     * with no stamp (0 or less) cannot tell, and is taken as it comes: the redraw drained the reader's queue, so
     * only a draw already under way could still slip in.
     */
    fun fresh(stampNanos: Long, cutoffNanos: Long): Boolean =
        stampNanos <= 0L || cutoffNanos <= 0L || stampNanos >= cutoffNanos

    /**
     * One [width] x [height] RGBA_8888 frame ([src], rows padded to [rowStride] bytes, [pixelStride] bytes between
     * pixels) packed the way a Bitmap holds ARGB_8888 pixels: four bytes a pixel, rows back to back. Null when the
     * frame does not fit [src] or has no size.
     */
    fun pack(width: Int, height: Int, rowStride: Int, pixelStride: Int, src: ByteBuffer): ByteArray? {
        if (width <= 0 || height <= 0) return null
        val row = width * PIXEL_BYTES
        if (rowStride < row || pixelStride < PIXEL_BYTES) return null
        val out = ByteArray(row * height)
        val buf = src.duplicate()
        for (y in 0 until height) {
            val from = y * rowStride
            if (from < 0 || from + (width - 1) * pixelStride + PIXEL_BYTES > buf.limit()) return null
            if (pixelStride == PIXEL_BYTES) {
                buf.position(from)
                buf.get(out, y * row, row)
            } else {
                for (x in 0 until width) {
                    buf.position(from + x * pixelStride)
                    buf.get(out, y * row + x * PIXEL_BYTES, PIXEL_BYTES)
                }
            }
        }
        return out
    }

    /**
     * Waits up to [FRAME_WAIT_MS] for a frame put out after [Window.redraw]; [Source.FALLBACK] when none came, so
     * the caller tries the software draw the way it always did and reports that it did.
     */
    fun pick(window: Window, now: () -> Long, pause: (Long) -> Unit): Source {
        window.redraw()
        val start = now()
        while (true) {
            if (window.hasFreshFrame()) return Source.FRAME
            if (now() - start >= FRAME_WAIT_MS) return Source.FALLBACK
            pause(STEP_MS)
        }
    }
}
