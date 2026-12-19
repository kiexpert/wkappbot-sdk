package kr.kivilab.appbot

/** Local policy only. Android must build these snapshots on the IME main thread. */
internal object CaptionImeInsertion {
    enum class Kind { VERIFIED_NORMAL_TEXT, PASSWORD, PIN, OTP, UNKNOWN }

    /** Use a new generation on every start, restart, finish, or input-view hide. */
    data class EditorLease(
        val generation: Long,
        val packageName: String,
        val fieldId: Int,
        /** Opaque, stable while the actual InputConnection identity is unchanged. */
        val connectionIdentity: Any,
    )

    data class Editor(
        val lease: EditorLease,
        val kind: Kind,
        val visible: Boolean,
        val unlocked: Boolean,
        val privateHint: Boolean,
        val selectionOrComposition: Boolean,
    )

    data class RowId(val sessionId: Long, val sequence: Long)
    data class Row(val id: RowId, val finalText: String) {
        override fun toString() = "Row(id=$id, finalText=<redacted>)"
    }

    /** Created only by a local user tap on a rendered final row. */
    data class Choice(val renderedWhile: EditorLease, val selected: RowId)

    /**
     * Resolve the ID only among the still-current, final-only visible rows. This callback
     * is the sole side effect and must only perform commitText(text, 1) on the verified editor.
     * No retry, editor action, key, clipboard, lookup of surrounding text, or remote call.
     */
    fun insert(
        optedIn: Boolean,
        choice: Choice?,
        current: Editor?,
        recentFinals: List<Row>,
        commit: (String) -> Boolean,
    ): Boolean {
        if (!optedIn || choice == null || current == null) return false
        if (!current.visible || !current.unlocked || current.privateHint ||
            current.selectionOrComposition || current.kind != Kind.VERIFIED_NORMAL_TEXT
        ) return false
        val old = choice.renderedWhile
        val live = current.lease
        if (live.generation <= 0 || live.packageName.isBlank() ||
            old.generation != live.generation || old.packageName != live.packageName ||
            old.fieldId != live.fieldId || old.connectionIdentity !== live.connectionIdentity
        ) return false
        if (choice.selected.sessionId <= 0 || choice.selected.sequence < 0 ||
            recentFinals.size > 9
        ) return false
        val row = recentFinals.singleOrNull { it.id == choice.selected } ?: return false
        if (row.finalText.isBlank()) return false
        return commit(row.finalText)
    }
}
