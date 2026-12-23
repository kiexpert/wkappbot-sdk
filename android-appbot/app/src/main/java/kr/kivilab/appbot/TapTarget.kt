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
