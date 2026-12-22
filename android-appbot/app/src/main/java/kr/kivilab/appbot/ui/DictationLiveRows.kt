package kr.kivilab.appbot.ui

/** Presentation-only snapshots. Stream IDs must be stable, genuine producer IDs, not guessed
 * speaker labels. Null means the existing single unclassified capture route. Ordering is input
 * order (producer keeps stream creation order); replacements never edit or join archive rows. */
internal object DictationLiveRows {
    data class Row(val streamId: String?, val view: LocalCaptionPreview.View) {
        val key: String get() = streamId?.let { "live:source:$it" } ?: "live:unclassified"
    }

    fun project(input: List<Row>): List<Row> {
        // Each producer snapshot may contain one update per stream. Last update wins,
        // but the original insertion order/row key is retained.
        val ordered = linkedMapOf<String, Row>()
        for (row in input) {
            if (row.streamId != null && row.streamId.isBlank()) continue
            if ((row.view.stable + row.view.tentative).isNotBlank()) ordered[row.key] = row
            else ordered.remove(row.key)
        }
        return ordered.values.toList()
    }
}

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
}
