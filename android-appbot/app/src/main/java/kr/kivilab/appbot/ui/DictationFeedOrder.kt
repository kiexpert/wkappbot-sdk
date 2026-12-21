package kr.kivilab.appbot.ui

/** Pure ordering; only finalized archive rows reach this projection. */
internal data class DictationFeedRowKey(
    val id: String, val at: Long, val session: String? = null, val sequence: Long? = null,
) {
    val isSentence get() = session != null
}

internal object DictationFeedOrder {
    fun <T> rows(items: List<T>, compact: Boolean, key: (T) -> DictationFeedRowKey): List<T> {
        val comparator = compareByDescending<DictationFeedRowKey> { it.at }
            .thenBy { it.session.orEmpty() }.thenByDescending { it.sequence ?: -1L }.thenBy { it.id }
        val sorted = items.map { key(it) to it }.sortedWith { a, b -> comparator.compare(a.first, b.first) }
        if (!compact) return sorted.map { it.second }
        var sentences = 0
        return sorted.filter { (row, _) -> !row.isSentence || sentences++ < 9 }.map { it.second }
    }
}
