package kr.kivilab.appbot

/**
 * Pure part of the chat-history reader (item 20): merge pages read while scrolling UP into one oldest-first list.
 * Each page is the visible messages top to bottom. Scrolling up reveals earlier messages at the top of the next page, and
 * the bottom of that page overlaps the top of what was already collected. Overlap is found by sequence (text and bounds
 * size), so two identical messages ("ㅇㅋ") that are really separate are kept, and a re-read page adds nothing.
 */
object HistoryReader {
    data class Msg(val text: String, val top: Int)

    class Merge {
        /** Oldest first. */
        val messages = ArrayList<Msg>()

        /** Adds one page (top to bottom). Returns how many messages were new. */
        fun add(page: List<Msg>): Int {
            if (page.isEmpty()) return 0
            if (messages.isEmpty()) { messages.addAll(page); return page.size }
            // the largest k where the page's last k texts equal the first k texts already held
            var k = minOf(page.size, messages.size)
            while (k > 0 && page.takeLast(k).map { it.text } != messages.take(k).map { it.text }) k--
            val fresh = page.dropLast(k)
            messages.addAll(0, fresh)
            return fresh.size
        }
    }

    /** The label of one compact snapshot line: its text, else its desc; null for an unlabelled line. */
    fun labelOf(line: String): String? {
        val m = Regex("^\\S+ \\S+ (?:\"((?:[^\"\\\\]|\\\\.)*)\")?").find(line)
        m?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { return it }
        return Regex("desc=\"((?:[^\"\\\\]|\\\\.)*)\"").find(line)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
    }

    fun topOf(line: String): Int = line.substringAfterLast(" [", "").split(',').getOrNull(1)?.trim()?.toIntOrNull() ?: 0

    fun page(lines: List<String>): List<Msg> =
        lines.mapNotNull { l -> labelOf(l)?.let { Msg(it, topOf(l)) } }.sortedBy { it.top }
}
