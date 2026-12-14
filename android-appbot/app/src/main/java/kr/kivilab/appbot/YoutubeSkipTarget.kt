package kr.kivilab.appbot

/**
 * Picks the one control to press from the skip-labelled nodes of a single window. Pure and generic
 * over the node type, so the JVM unit tests drive it with plain fakes.
 *
 * Real YouTube does not look like the old one-node CI fixture. Its skip control is a clickable
 * container (id skip_ad_button, often with content-desc "Skip ad") holding a TextView or
 * LinearLayout with the text "Skip" (or its Korean label), and the text node is not clickable and can sit
 * more than one level below the container. The strict rule from PR 799 (exactly one labelled
 * node, and only that node or its direct parent may be clickable) therefore stopped on every real
 * ad with ambiguous_target (container and its text both labelled) or target_not_clickable (text
 * two levels down). Here every labelled node is resolved to its nearest clickable ancestor in the
 * same window, and hits that resolve to the same control, or to controls nested in one another,
 * count as one button (the innermost is pressed). Two separate buttons still fail closed as
 * ambiguous_target.
 */
internal object YoutubeSkipTarget {

    /** How many parents above a labelled node may be searched for the clickable control. */
    const val MAX_ANCESTOR_STEPS = 6

    sealed class Pick<out N> {
        data class Press<N>(val control: N) : Pick<N>()
        data class Stop(val stage: String) : Pick<Nothing>()
    }

    /**
     * [hits]: visible, enabled, skip-labelled nodes of one window. [parentOf] returns the parent only
     * while it is still in that same window (null otherwise). [actionable]: same window, visible,
     * enabled and clickable.
     */
    fun <N> pick(hits: List<N>, parentOf: (N) -> N?, actionable: (N) -> Boolean): Pick<N> {
        if (hits.isEmpty()) return Pick.Stop("no_visible_target")
        val controls = ArrayList<N>()
        for (hit in hits) {
            val control = nearestActionable(hit, parentOf, actionable) ?: continue
            if (controls.none { it == control }) controls.add(control)
        }
        if (controls.isEmpty()) return Pick.Stop("target_not_clickable")
        // Controls nested in one another are one button. Keep the innermost: a label that climbed to a
        // player-wide clickable surface must not win over the skip control inside it.
        val inner = controls.filter { c -> controls.none { other -> other != c && isAncestor(c, other, parentOf) } }
        return inner.singleOrNull()?.let { Pick.Press(it) } ?: Pick.Stop("ambiguous_target")
    }

    private fun <N> nearestActionable(node: N, parentOf: (N) -> N?, actionable: (N) -> Boolean): N? {
        var n: N? = node
        var steps = 0
        while (n != null && steps <= MAX_ANCESTOR_STEPS) {
            if (actionable(n)) return n
            n = parentOf(n)
            steps++
        }
        return null
    }

    private fun <N> isAncestor(ancestor: N, node: N, parentOf: (N) -> N?): Boolean {
        var n = parentOf(node)
        var steps = 0
        while (n != null && steps < 64) {
            if (n == ancestor) return true
            n = parentOf(n)
            steps++
        }
        return false
    }
}
