package kr.kivilab.appbot

/** One node of the focused window, as the wake rule needs it. [text] is what the owner or AppBot typed (a shown hint is not text). */
internal data class ChatNode(
    val id: Int, val kind: String, val desc: String = "", val text: String = "",
    val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0,
    val editable: Boolean = false, val focused: Boolean = false, val clickable: Boolean = false,
    val password: Boolean = false, val visible: Boolean = true,
)

/** The focused application window: its app, the screen height and its nodes. */
internal data class ChatSnap(val app: String, val height: Int, val nodes: List<ChatNode>)

/** The phone's screen for one wake. [write] changes [input] only while it still holds [expected]. */
internal interface ChatDevice {
    fun read(): ChatSnap?
    fun write(input: ChatNode, expected: String, text: String): Boolean
    fun click(button: ChatNode): Boolean
    fun pause(ms: Long)
}

/** Whether AppBot itself typed the phrase for this target and has neither sent nor taken it back. */
internal interface WakeMemory {
    var typed: Boolean

    class Held(override var typed: Boolean = false) : WakeMemory
}

/**
 * How AppBot wakes a chat app for a notice. First rule: the owner's words are never touched: a box with text in it gets
 * nothing typed and nothing pressed. Controls are matched by name at the moment of use, never by a remembered place.
 */
internal object ChatWakeRule {
    const val PHRASE = "AppBot 알림: ai_recv 확인"

    /** The chat apps of the phone and the client names each connects as. Messengers, browsers and banks are never here. */
    private val APPS = mapOf("com.anthropic.claude" to setOf("claude-ai"), "com.openai.chatgpt" to setOf("openai-mcp", "chatgpt"))
    private val SEND = setOf("보내기", "전송", "send", "send message", "send prompt")
    private val STOP = setOf("중지", "stop")
    private val STOP_PARTS = listOf("응답 중지", "stop generating", "stop response", "stop streaming")

    fun appFor(client: String?): String? = APPS.entries.singleOrNull { client?.lowercase() in it.value }?.key

    private fun name(n: ChatNode) = n.desc.ifBlank { n.text }.trim().lowercase()

    /** The focused input; when nothing has the focus, the only one there is. Never a password field. */
    fun input(s: ChatSnap): ChatNode? {
        val inputs = s.nodes.filter { it.editable && it.visible && !it.password }
        return inputs.singleOrNull { it.focused } ?: inputs.singleOrNull()
    }

    /** A send button by name, near the right end of [input] (it may sit a row below it). */
    fun send(s: ChatSnap, input: ChatNode): ChatNode? = s.nodes.filter { n ->
        val x = (n.left + n.right) / 2
        val y = (n.top + n.bottom) / 2
        n.clickable && n.visible && name(n) in SEND && x >= input.right - (input.right - input.left) / 3 &&
            x <= input.right + 200 && y >= input.top - 100 && y <= input.bottom + 300
    }.singleOrNull()

    /** A stop button: the AI is still answering. */
    fun busy(s: ChatSnap): Boolean = s.nodes.any { n ->
        n.clickable && n.visible && name(n).let { it in STOP || STOP_PARTS.any { part -> part in it } }
    }

    /** The conversation's title: the first text of the top bar. */
    fun title(s: ChatSnap): String = s.nodes
        .filter { it.visible && it.kind.endsWith("TextView") && it.text.isNotBlank() && it.top < s.height / 8 }
        .minByOrNull { it.top }?.text.orEmpty()

    enum class Outcome(val notify: Boolean, val again: Boolean) {
        SENT(false, false), SEND_UNKNOWN(false, false), BUSY(false, true), NOT_SENT(false, true), DRAFT(true, true),
        NOT_IN_FRONT(true, false), OTHER_CONVERSATION(true, false), NO_INPUT(true, false),
    }

    /** One wake of [app] in the conversation titled [title]: every step is read back, and any difference presses nothing. */
    fun wake(device: ChatDevice, app: String, title: String, memory: WakeMemory = WakeMemory.Held()): Outcome {
        fun here(): ChatSnap? = device.read()?.takeIf { it.app == app && title(it) == title }
        val first = device.read()?.takeIf { it.app == app } ?: return Outcome.NOT_IN_FRONT
        if (title.isBlank() || title(first) != title) return Outcome.OTHER_CONVERSATION
        if (busy(first)) return Outcome.BUSY
        val box = input(first) ?: return Outcome.NO_INPUT
        // Only a phrase AppBot remembers typing for this target goes on to the press step; any other text is a draft.
        if (box.text != PHRASE || !memory.typed) {
            memory.typed = false
            if (box.text.isNotEmpty()) return Outcome.DRAFT
            if (!device.write(box, "", PHRASE)) return Outcome.DRAFT
            memory.typed = true
        }
        // Take the phrase back only while the box holds exactly it; anything else is the owner's by now.
        fun abort(): Outcome {
            here()?.let { s -> input(s)?.takeIf { it.text == PHRASE }?.let { if (device.write(it, PHRASE, "")) memory.typed = false } }
            return Outcome.NOT_SENT
        }
        var found = false
        for (i in 0 until 12) {
            device.pause(250)
            val s = here() ?: return abort()
            val typed = input(s) ?: return abort()
            if (typed.text != PHRASE) return abort()
            if (send(s, typed) != null) { found = true; break }
        }
        if (!found) return abort()
        // Read once more and press at once: the same words, no stop button, and still a send button.
        val last = here() ?: return abort()
        val typed = input(last)?.takeIf { it.text == PHRASE } ?: return abort()
        if (busy(last)) return abort()
        val button = send(last, typed) ?: return abort()
        if (!device.click(button)) return abort()
        // Pressed: whatever stays in the box is never pressed a second time.
        memory.typed = false
        for (i in 0 until 8) {
            device.pause(250)
            val s = here() ?: return Outcome.SEND_UNKNOWN
            if (input(s)?.text.isNullOrEmpty()) return Outcome.SENT
        }
        here()?.let { s -> input(s)?.takeIf { it.text == PHRASE }?.let { device.write(it, PHRASE, "") } }
        return Outcome.SEND_UNKNOWN
    }
}
