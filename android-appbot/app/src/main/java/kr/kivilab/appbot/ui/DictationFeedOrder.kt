package kr.kivilab.appbot.ui

/** Pure ordering; only finalized archive rows reach this projection. */
internal data class DictationFeedRowKey(
    val id: String, val at: Long, val session: String? = null, val sequence: Long? = null,
) {
    val isSentence get() = session != null
}

internal object DictationFeedOrder {
    /** Collapse only consecutive identical status events in the already merged
     * timeline. A sentence, notice, other status or different severity is a
     * boundary. Retain the newest event's key/timestamp and original ordering. */
    fun <T> coalesceAdjacentStatus(items: List<T>, status: (T) -> Pair<String, Boolean>?,
        repeated: (T, Int) -> T): List<T> = buildList {
        var i = 0
        while (i < items.size) {
            val first = items[i]
            val identity = status(first)
            var end = i + 1
            if (identity != null) while (end < items.size && status(items[end]) == identity) end++
            add(if (end - i > 1) repeated(first, end - i) else first)
            i = end
        }
    }

    /** Compact preview is a summary, not an event audit. Merge equal warnings
     * even across sentence boundaries at their newest visible position.
     * Never merge or deduplicate any sentence or notice. Full history still
     * uses adjacent-only compaction. */
    fun <T> coalesceCompactStatus(items: List<T>, status: (T) -> Pair<String, Boolean>?,
        repeated: (T, Int) -> T): List<T> {
        val counts = items.mapNotNull(status).groupingBy { it }.eachCount()
        val seen = HashSet<Pair<String, Boolean>>()
        return items.mapNotNull { item ->
            val identity = status(item)
            when {
                identity == null -> item
                !seen.add(identity) -> null
                counts.getValue(identity) > 1 -> repeated(item, counts.getValue(identity))
                else -> item
            }
        }
    }

    /** Even older in-memory snapshots cannot reintroduce routine queue pressure rows.
     * A confirmed loss is still a historical event, not silently filtered. */
    fun visibleStatus(events: List<DictationStatusEvents.Event>) =
        events.filter { it.kind != DictationStatusEvents.Kind.BACKLOG || it.error }

    fun compactStatus(events: List<DictationStatusEvents.Event>) =
        visibleStatus(events).filter { it.kind != DictationStatusEvents.Kind.PHASE }


    fun <T> rows(items: List<T>, compact: Boolean, key: (T) -> DictationFeedRowKey): List<T> {
        val comparator = compareByDescending<DictationFeedRowKey> { it.at }
            .thenBy { it.session.orEmpty() }.thenByDescending { it.sequence ?: -1L }.thenBy { it.id }
        val sorted = items.map { key(it) to it }.sortedWith { a, b -> comparator.compare(a.first, b.first) }
        if (!compact) return sorted.map { it.second }
        var sentences = 0
        return sorted.filter { (row, _) -> !row.isSentence || sentences++ < 9 }.map { it.second }
    }
}
