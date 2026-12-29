package kr.kivilab.appbot

/** The input a wake is bound to: its window, what names the conversation there, and what the owner typed ("" when empty). */
internal data class WakeField(val windowId: Int, val conversation: String, val text: String)

internal enum class WakeClick { CLICKED, REFUSED, NOT_FOUND }

/** What one wake needs from the screen. */
internal interface WakeScreen {
    /** Every visible, editable, non-password input of the target that the wake's input name matches. */
    fun inputs(): List<WakeField>
    /** The window the owner is looking at, or null. */
    fun activeWindow(): Int?
    /** Writes into the input of [windowId]; false when Android refused. The caller reads back. */
    fun write(windowId: Int, text: String): Boolean
    /** Presses the send control of the same window. */
    fun send(windowId: Int): WakeClick
    /** Hands the owner's draft back when it cannot go into its input any more. */
    fun keepForOwner(draft: String)
    fun pause(ms: Long)
}

/**
 * How well a node matches a control's [name]: a resource id (full, or the part after `:id/`) outranks a content description,
 * then a hint, then exact visible text. -1 is no match, and a password field never matches.
 */
internal fun wakeRank(name: String, resourceId: String?, description: CharSequence?, hint: CharSequence?, text: CharSequence?,
                      password: Boolean): Int = when {
    password -> -1
    resourceId != null && (resourceId == name || resourceId.substringAfter(":id/") == name) -> 0
    description?.toString() == name -> 1
    hint?.toString() == name -> 2
    text?.toString() == name -> 3
    else -> -1
}

/**
 * One wake: save the draft, clear, type the phrase, send, put the draft back. It stays bound to one window and conversation,
 * checked again before every write and the click. Words the owner typed meanwhile are never overwritten; a draft that cannot
 * go back is handed to the owner. Returns an outcome code, never any text.
 */
internal object WakeSession {
    private const val CLEAR_POLLS = 15
    private const val CLEAR_PAUSE_MS = 200L

    fun run(screen: WakeScreen, phrase: String): String {
        val found = screen.inputs()
        if (found.isEmpty()) return "input_not_found"
        val bound = found.singleOrNull() ?: screen.activeWindow().let { active -> found.singleOrNull { it.windowId == active } }
            ?: return "input_ambiguous"
        val draft = bound.text
        var held = draft.isNotEmpty() // the draft is out of its input until this turns false

        fun now() = screen.inputs().singleOrNull { it.windowId == bound.windowId && it.conversation == bound.conversation }
        fun put(text: String) = screen.write(bound.windowId, text) && now()?.text == text
        fun handOver(): String {
            screen.keepForOwner(draft)
            held = false
            return "draft_kept_for_owner"
        }
        /** Nothing was sent: the input goes back to what it held, unless it now holds the owner's words. */
        fun undo(reason: String): String {
            val f = now()
            if (f != null && f.text == draft) return reason
            if (f != null && (f.text.isEmpty() || f.text == phrase) && put(draft)) return reason
            if (draft.isNotEmpty()) return handOver()
            return if (f == null || f.text == phrase) "phrase_left_in_input" else reason
        }

        try {
            if (draft.isNotEmpty() && !put("")) return undo("draft_clear_failed")
            if (now()?.text != "") return undo("owner_typing")
            if (!put(phrase)) return undo("type_rejected")
            if (now()?.text != phrase) return undo("owner_typing")
            when (screen.send(bound.windowId)) {
                WakeClick.NOT_FOUND -> return undo("send_not_found")
                WakeClick.REFUSED -> return undo("send_rejected")
                WakeClick.CLICKED -> {}
            }
            // The click was accepted: from here the phrase is never sent again. Wait for the app to empty the input.
            var after = now()
            var polls = 0
            while (after?.text == phrase && polls++ < CLEAR_POLLS) {
                screen.pause(CLEAR_PAUSE_MS)
                after = now()
            }
            return when {
                after == null -> { if (held) handOver(); "send_unknown" }
                after.text == phrase -> { if (!put(draft) && held) handOver(); "send_unknown" }
                !held -> "sent"
                after.text.isEmpty() && put(draft) -> "sent"
                else -> handOver()
            }
        } catch (e: RuntimeException) {
            if (held) screen.keepForOwner(draft)
            return "error"
        }
    }
}
