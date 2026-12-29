package kr.kivilab.appbot

/**
 * Which card a screen-lock prompt was opened for. The prompt's result can only ever decide that id, whatever other
 * card arrived meanwhile. No Android type, so the rule is covered by a unit test.
 */
class LockPrompt(askedFor: String? = null) {
    /** The id Allow was tapped on while its prompt is open; kept in the activity's saved state. */
    var askedFor: String? = askedFor
        private set

    /** The Allow tap. False while a prompt is already open. */
    fun ask(cardId: String): Boolean {
        if (askedFor != null) return false
        askedFor = cardId
        return true
    }

    /** The card to show when [incoming] arrives: an open prompt keeps its own. */
    fun shown(incoming: String): String = askedFor ?: incoming

    /** The prompt closed: the id to allow, or null when it did not succeed or none was asked. */
    fun closed(succeeded: Boolean): String? = askedFor.takeIf { succeeded }.also { askedFor = null }
}

/** A connection code is made only after the screen lock: the tap asks, the prompt's success generates. */
class PairingCodeGate(val prompt: LockPrompt, private val generate: () -> String) {
    /** The Generate tap. True when a screen-lock prompt should open; nothing is generated here. */
    fun tap(): Boolean = prompt.ask(ASK)
    fun closed(succeeded: Boolean): String? = prompt.closed(succeeded)?.let { generate() }
    private companion object { const val ASK = "pairing-code" }
}
