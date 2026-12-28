package kr.kivilab.appbot

/** What changed between two compact snapshots of one window. A line is "<ref> <what> [l,t,r,b]". */
internal object SnapshotDiff {
    data class Result(val added: List<String>, val removed: List<String>, val moved: Int) {
        val changed: Boolean get() = added.isNotEmpty() || removed.isNotEmpty() || moved > 0
    }

    /** The row without its ref and bounds. */
    fun sig(line: String) = line.substringAfter(' ').substringBeforeLast(" [")

    fun of(was: List<String>, now: List<String>): Result {
        val before = was.map { sig(it) }.toHashSet()
        val after = now.map { sig(it) }.toHashSet()
        // A row that keeps its label but not its bounds scrolled or slid: the screen moved.
        val places = was.map { it.substringAfter(' ') }.toHashSet()
        val moved = now.count { sig(it) in before && it.substringAfter(' ') !in places }
        return Result(now.filter { sig(it) !in before }, was.filter { sig(it) !in after }, moved)
    }
}
