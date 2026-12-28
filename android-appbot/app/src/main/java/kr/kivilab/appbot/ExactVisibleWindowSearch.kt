package kr.kivilab.appbot

/** Read-only package search. Never broadens an explicit window or display choice. */
internal object ExactVisibleWindowSearch {
    data class Result<R, M>(val root: R, val matches: List<M>)

    fun <R, M> find(
        primary: R?,
        roots: Sequence<R>,
        owner: String,
        packageOf: (R) -> String?,
        idOf: (R) -> Int,
        search: (R) -> List<M>,
    ): Result<R, M>? {
        val seen = HashSet<Int>()
        var first: R? = null
        for (root in sequenceOfNotNull(primary) + roots) {
            if (packageOf(root) != owner || !seen.add(idOf(root))) continue
            if (first == null) first = root
            val matches = search(root)
            if (matches.isNotEmpty()) return Result(root, matches)
        }
        return first?.let { Result(it, emptyList()) }
    }

    private fun <R> sequenceOfNotNull(value: R?): Sequence<R> =
        if (value == null) emptySequence() else sequenceOf(value)
}
