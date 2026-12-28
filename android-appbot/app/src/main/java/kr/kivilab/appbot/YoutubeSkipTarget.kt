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

    /**
     * Root of the event's own window. The active root is only a shortcut: on DeX YouTube plays in an
     * inactive, unfocused window on the external display while another app (seen live: Claude Duet on
     * display 0) is active, so the window list of every display is searched by the event's window id.
     * The same window may be listed more than once there, so the first match wins.
     */
    fun <W, R> eventRoot(
        activeRoot: R?,
        windows: List<W>,
        windowId: Int,
        idOf: (W) -> Int,
        isApplication: (W) -> Boolean,
        rootOf: (W) -> R?,
        matches: (R) -> Boolean
    ): R? {
        if (activeRoot != null && matches(activeRoot)) return activeRoot
        return windows.asSequence()
            .filter { idOf(it) == windowId && isApplication(it) }
            .mapNotNull { rootOf(it)?.takeIf(matches) }
            .firstOrNull()
    }

    /**
     * YouTube's skip control lives in the player. A text or description match outside any node whose
     * id names a player (watch_player, player_overlays, ...) is page content, such as a comment
     * starting with the skip word, and pressing its row would open it. Matches by the skip button's
     * own view id are kept wherever they are.
     */
    fun <N> inPlayer(node: N, parentOf: (N) -> N?, idOf: (N) -> String?): Boolean {
        var n: N? = node
        var steps = 0
        while (n != null && steps < 64) {
            if (idOf(n)?.substringAfterLast('/')?.contains("player") == true) return true
            n = parentOf(n)
            steps++
        }
        return false
    }

    /**
     * One press per skip button. A content event and the secondary-display poll can both see the same
     * button in the ~100 ms before YouTube hides it; the second press would land on whatever YouTube
     * shows next. The same control is not pressed again within [windowMs]; another control (the next
     * ad's button, a new fixture) is pressed at once. Record only presses that were dispatched.
     */
    class PressGuard(private val windowMs: Long = 1500L) {
        private var lastKey: Any? = null
        private var lastAtMs = 0L

        @Synchronized
        fun recentlyPressed(key: Any, nowMs: Long): Boolean =
            key == lastKey && nowMs - lastAtMs in 0 until windowMs

        @Synchronized
        fun notePressed(key: Any, nowMs: Long) {
            lastKey = key
            lastAtMs = nowMs
        }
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
