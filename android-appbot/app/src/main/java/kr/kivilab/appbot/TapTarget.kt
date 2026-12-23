package kr.kivilab.appbot

/** One OS-reported window of a display, as far as the point test needs it. */
data class TapWindow(val id: Int, val layer: Int, val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun contains(x: Int, y: Int) = x >= left && x < right && y >= top && y < bottom
}

/**
 * Which window a coordinate gesture at a point would reach, for calls that name a window or a package.
 * A gesture goes to whatever is on top, not to the window the caller read, so it is sent only when both are
 * the same window. Every doubt is a "no".
 */
object TapTarget {
    const val COVERED = "window_covered"
    const val COVERED_MESSAGE = "The named window is not the topmost window at that point (or that cannot be determined), so no gesture was sent."
    const val MISMATCH = "window_package_mismatch"
    const val MISMATCH_MESSAGE = "windowId and package do not name the same window: give only one of them, or a matching pair."

    const val UNSUPPORTED = "display_unsupported"
    const val UNSUPPORTED_MESSAGE = "This Android version cannot send a gesture to that display, so none was sent."

    /** Only Android 11 (API 30) and newer can aim a gesture at a display other than the default one. */
    fun canDispatch(displayId: Int, sdk: Int): Boolean = displayId == 0 || sdk >= 30

    /** True when (x,y) lies on a display of that real size. */
    fun onDisplay(x: Int, y: Int, width: Int, height: Int): Boolean = x >= 0 && x < width && y >= 0 && y < height

    /**
     * True when a window read again just before the gesture is still what was resolved: a known package, the same
     * one, the requested one if any, and on the same display.
     */
    fun sameTarget(requestedPackage: String?, resolvedPackage: String?, nowPackage: String?, resolvedDisplay: Int, nowDisplay: Int): Boolean =
        nowPackage != null && nowPackage == resolvedPackage &&
            (requestedPackage == null || requestedPackage == nowPackage) && resolvedDisplay == nowDisplay

    /**
     * The stroke of a swipe by [direction] (the way the finger moves) inside a box, as x1,y1,x2,y2: from 30% of
     * the box before its centre to 30% past it. Null for an unknown direction.
     */
    fun swipeLine(direction: String, left: Int, top: Int, right: Int, bottom: Int): IntArray? {
        val cx = (left + right) shr 1
        val cy = (top + bottom) shr 1
        val dx = ((right - left) * 0.3f).toInt()
        val dy = ((bottom - top) * 0.3f).toInt()
        return when (direction) {
            "up" -> intArrayOf(cx, cy + dy, cx, cy - dy)
            "down" -> intArrayOf(cx, cy - dy, cx, cy + dy)
            "left" -> intArrayOf(cx + dx, cy, cx - dx, cy)
            "right" -> intArrayOf(cx - dx, cy, cx + dx, cy)
            else -> null
        }
    }

    /** True when a requested package is given, the window's package is known, and they differ. */
    fun packagesDisagree(requested: String?, actual: String?): Boolean =
        requested != null && actual != null && requested != actual

    /** The id of the one window on top at (x,y); null when none is there or two different windows share the top layer. */
    fun topmostAt(windows: List<TapWindow>, x: Int, y: Int): Int? {
        val here = windows.filter { it.contains(x, y) }
        val top = here.maxOfOrNull { it.layer } ?: return null
        return here.filter { it.layer == top }.map { it.id }.distinct().singleOrNull()
    }

    /**
     * True only when the window on top at (x,y) is [targetId] and, with a [requestedPackage], the target's
     * [actualPackage] is that package (an unknown package is not a match).
     */
    fun allows(windows: List<TapWindow>, x: Int, y: Int, targetId: Int, requestedPackage: String?, actualPackage: String?): Boolean =
        (requestedPackage == null || requestedPackage == actualPackage) && topmostAt(windows, x, y) == targetId
}
