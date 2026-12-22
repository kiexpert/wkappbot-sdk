package kr.kivilab.appbot

/**
 * Why a window read came back with nothing to act on. An empty tree used to look like a failure of the tool; it is usually a fact about the app: a game,
 * a video or a canvas draws its own pixels and exposes no accessibility nodes, an overlay is hidden, an icon-only screen carries no labels. The answer names the
 * cause and the next move so an AI does not retry the same read. Pure Kotlin (no Android types).
 */
object EmptyTreeReason {
    const val NO_CHILD_NODES = "no_child_nodes"
    const val NO_VISIBLE_NODES = "no_visible_nodes"
    const val NO_LABELLED_NODES = "no_labelled_nodes"

    /** What a walk of the window found: all nodes, the ones visible to the user, and the ones that carry a label or an action. */
    class Facts(val total: Int, val visible: Int, val useful: Int)

    /** The reason code for a window that yielded no lines, or null when the window does have something usable (the read was empty for another cause). */
    fun of(f: Facts): String? = when {
        f.total <= 1 -> NO_CHILD_NODES
        f.visible == 0 -> NO_VISIBLE_NODES
        f.useful == 0 -> NO_LABELLED_NODES
        else -> null
    }

    private fun text(code: String) = when (code) {
        NO_CHILD_NODES -> "the window exposes no accessibility nodes below its root: the app draws its own pixels (a game, a video, a canvas, or a view with accessibility off). " +
            "Read its text with a11y_ocr (on-device OCR: lines with the x,y to tap) or look at a11y_screenshot, and act with a11y_tap at coordinates; text drawn into pixels cannot be read from the tree."
        NO_VISIBLE_NODES -> "the window has nodes but none is visible to the user (covered, animating or an overlay in the way). " +
            "Wait a moment and read again, or look at a11y_screenshot (a11y_ocr reads the text in it)."
        else -> "the window has visible nodes but none carries text, a description or an action (an icon-only or custom-drawn screen). " +
            "Use a11y_ocr to read its text, or a11y_screenshot to see it, and a11y_tap at coordinates."
    }

    /** The `reason` field value: `<code>: <what it means and what to do>`, the same shape as a11y_history's reasons. */
    fun reason(code: String) = "$code: ${text(code)}"
}
