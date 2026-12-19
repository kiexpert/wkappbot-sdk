package kr.kivilab.appbot

/** A layout check shared by messenger adapters; never invents a room identifier. */
internal object MessengerConversationLayout {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = (right - left).coerceAtLeast(0)
        val height get() = (bottom - top).coerceAtLeast(0)
        val area get() = width.toLong() * height
    }

    /** A conversation has a visible timeline above its composer. Search and room lists do not. */
    fun timeline(timelines: List<Box>, composers: List<Box>, window: Box): Int? {
        if (window.area == 0L) return null
        val candidates = timelines.indices.filter { i ->
            val list = timelines[i]
            list.area > 0L && composers.any { composer ->
                val overlap = minOf(list.right, composer.right) - maxOf(list.left, composer.left)
                composer.area > 0L && list.top >= window.top && list.bottom <= composer.top &&
                    overlap >= composer.width / 2 && composer.bottom <= window.bottom
            }
        }
        val largest = candidates.maxOfOrNull { timelines[it].area } ?: return null
        return candidates.singleOrNull { timelines[it].area == largest }
    }
}
