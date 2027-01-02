package kr.kivilab.appbot

/**
 * Editor call order for text the AppBot IME window inserts, plus who owns the editor's composing
 * region.
 *
 * [android.view.inputmethod.InputConnection.commitText] replaces the editor's composing region
 * instead of appending after it. Ending that region first (finishComposingText) keeps the Korean
 * word the owner was still composing, and the spacing around it, before the new text is inserted.
 * The exception is a composing region this tool created through typeText(compose = true): there
 * commitText is meant to replace it, which is the behavior ime_type callers already rely on
 * (composing "한" then committing "한글" yields "한글", not "한한글"). The same holds for empty
 * text, which cancels the composing region as before this change.
 *
 * Ownership ends whenever this service ends or may end the composing region: commit, caption
 * insertion, finishComposing, key events, deletion, and editor replacement (resetStrip). It is not
 * taken from InputMethodService.onUpdateSelection: that callback is delivered asynchronously to the
 * main thread while typeText runs on the caller's thread, so a late "no composing region" notice
 * from just before setComposingText would clear a region this tool had just created.
 * Pure Kotlin with no Android types, so the host tests can drive a fake editor directly.
 */
internal class ImeTextCommit {
    @Volatile
    private var toolComposing = false

    /**
     * typeText(compose = true): update the composing region through [setComposing]. When the editor
     * accepts it the region now belongs to this tool; an empty string leaves no composing region, so
     * it is not owned.
     */
    fun compose(text: String, setComposing: (String, Int) -> Boolean): Boolean {
        val accepted = setComposing(text, 1)
        if (accepted) toolComposing = text.isNotEmpty()
        return accepted
    }

    /**
     * typeText(compose = false): commit [text] at cursor position 1 through [commit].
     * - Our own composing region: commit directly, which replaces it in place.
     * - Empty text: commit directly, which cancels any composing region as before this change.
     * - Any other composing region: end it first inside one [beginBatchEdit]/[endBatchEdit] batch.
     * Ownership ends with this call.
     */
    fun commit(
        text: String,
        beginBatchEdit: () -> Boolean,
        endBatchEdit: () -> Unit,
        finishComposing: () -> Unit,
        commit: (String, Int) -> Boolean,
    ): Boolean {
        val owned = toolComposing
        toolComposing = false
        if (owned || text.isEmpty()) return commit(text, 1)
        return afterComposing(text, beginBatchEdit, endBatchEdit, finishComposing, commit)
    }

    /**
     * Caption tap: keep the composing word (whoever made it), then insert the caption text.
     * Empty caption never ends composing and never commits: returns false. Ownership ends with this
     * call.
     */
    fun insertCaption(
        text: String,
        beginBatchEdit: () -> Boolean,
        endBatchEdit: () -> Unit,
        finishComposing: () -> Unit,
        commit: (String, Int) -> Boolean,
    ): Boolean {
        toolComposing = false
        return afterComposing(text, beginBatchEdit, endBatchEdit, finishComposing, commit)
    }

    /** Forget ownership: the composing region ended or the editor was replaced. */
    fun clear() {
        toolComposing = false
    }

    companion object {
        /**
         * Runs [finishComposing] and then [commit] of [text] at cursor position 1, wrapped in one
         * [beginBatchEdit]/[endBatchEdit] batch; the batch is ended only when the editor accepted it,
         * also when either call throws. Returns what [commit] returned. Empty text is never committed
         * and leaves the composing region untouched (returns false).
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
}
