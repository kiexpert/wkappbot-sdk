package kr.kivilab.appbot.ui

/** Pure follow-mode reducer. A growing tail alone never disables following. */
internal object DictationFollowPolicy {
    data class Mode(val following: Boolean = true, val manualScroll: Boolean = false)
    fun observe(mode: Mode, scrolling: Boolean, near: Boolean, automatic: Boolean): Mode = when {
        automatic -> mode
        scrolling -> Mode(near, manualScroll = true)
        mode.manualScroll -> Mode(near, manualScroll = false)
        else -> mode
    }
    fun nearTail(canScrollForward: Boolean, lastIndex: Int?, lastEnd: Int?, count: Int,
                 viewportEnd: Int, distance: Int): Boolean =
        !canScrollForward || (lastIndex != null && lastEnd != null &&
            lastIndex >= count - 2 && lastEnd <= viewportEnd + distance)

    /** Scroll position is an anchor. Layout growth alone never changes user intent. */
    data class Horizontal(val mode: Mode = Mode(), val position: Int? = null, val max: Int? = null)
    fun observeHorizontal(old: Horizontal, position: Int, max: Int, scrolling: Boolean, automatic: Boolean): Horizontal {
        if (max == Int.MAX_VALUE) return old // ScrollState has not been measured.
        val near = position >= max
        // A discrete accessibility scroll may complete before snapshotFlow sees
        // movement, even in the same frame as line growth. Only a provable
        // clamp on a shrinking maximum is layout motion, not user intent.
        val previous = old.position
        val previousMax = old.max
        val clamped = previous != null && previousMax != null && max < previousMax &&
            previous > max && position == max
        val discrete = !automatic && !scrolling && previous != null && previous != position && !clamped
        val mode = if (discrete) Mode(near) else observe(old.mode, scrolling, near, automatic)
        return Horizontal(mode, position, max)
    }

    data class HorizontalRequest(val from: Int, val end: Int)
    fun requestHorizontal(state: Horizontal, moving: Boolean): HorizontalRequest? {
        val position = state.position ?: return null
        val max = state.max ?: return null
        return if (state.mode.following && !state.mode.manualScroll && !moving &&
            max != Int.MAX_VALUE && position != max) HorizontalRequest(position, max) else null
    }
    fun requestStillCurrent(request: HorizontalRequest, position: Int, max: Int, moving: Boolean) =
        !moving && request.from == position && request.end == max
}
