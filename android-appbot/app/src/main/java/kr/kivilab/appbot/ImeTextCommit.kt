package kr.kivilab.appbot

/**
 * Editor call order for text the AppBot keyboard window inserts.
 *
 * [android.view.inputmethod.InputConnection.commitText] replaces the editor's composing region
 * instead of appending after it. Ending that region first (finishComposingText) keeps the Korean
 * word the owner was still composing, and the spacing around it, before the new text is inserted.
 * Both calls run inside one beginBatchEdit/endBatchEdit batch, so an editor does not redraw or
 * record the half-finished edit between them.
 * Pure ordering only, with no Android types, so the host unit tests can drive it directly.
 */
internal object ImeTextCommit {
    /**
     * Runs [finishComposing] and then [commit] of [text] at cursor position 1, wrapped in one
     * [beginBatchEdit]/[endBatchEdit] batch; the batch is ended only when the editor accepted it,
     * also when either call throws. Returns what [commit] returned.
     * Empty text is never committed and leaves the composing region untouched.
     */
    fun afterComposing(
        text: String,
        beginBatchEdit: () -> Boolean,
        endBatchEdit: () -> Unit,
        finishComposing: () -> Unit,
        commit: (String, Int) -> Boolean,
    ): Boolean {
        if (text.isEmpty()) return false
        val batched = beginBatchEdit()
        try {
            finishComposing()
            return commit(text, 1)
        } finally {
            if (batched) endBatchEdit()
        }
    }
}
