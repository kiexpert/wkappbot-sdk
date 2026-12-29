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
