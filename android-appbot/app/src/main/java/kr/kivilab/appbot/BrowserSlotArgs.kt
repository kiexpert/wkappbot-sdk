package kr.kivilab.appbot

import org.json.JSONObject

/**
 * The optional `slot` argument shared by every browser_* tool.
 *
 * Slot 1 is the SDK tab and the default: an omitted (or explicit) slot 1 keeps the original behaviour.
 * Slots 2..9 are the numbered tabs of `browser_open {"url":..., "slot":2}` and `cdp open --tab 2`. A tool that
 * names a numbered slot is answered by that slot's WebView only; when no page is open there it is refused with
 * [NOT_OPEN] and is never answered by slot 1.
 */
internal object BrowserSlotArgs {
    const val KEY = "slot"
    const val DEFAULT = 1
    const val MIN = 1
    const val MAX = 9
    /** The error code a numbered slot with no live page answers with. */
    const val NOT_OPEN = "slot_not_open"
    const val BAD = "slot must be an integer from 1 to 9"

    /** The JSON schema of the optional `slot` property. */
    fun schema(): JSONObject = JSONObject()
        .put("type", "integer").put("minimum", MIN).put("maximum", MAX)
        .put("description", "Browser slot (optional, default 1): 1 is the SDK tab; 2 to 9 is a numbered tab. " +
            "browser_open opens or reuses that tab; every other browser_* tool answers slot_not_open when no tab is open there.")

    /** The slot named in [a]: 1 when omitted. Only a JSON integer from 1 to 9 is accepted. */
    fun parse(a: JSONObject): Int {
        if (!a.has(KEY)) return DEFAULT
        val v = a.opt(KEY)
        val slot = when (v) {
            is Int -> v
            is Long -> if (v in MIN.toLong()..MAX.toLong()) v.toInt() else 0
            else -> 0
        }
        require(slot in MIN..MAX) { BAD }
        return slot
    }

    /** The refusal for a numbered slot with no open tab: which slot, and how to open it. */
    fun notOpen(slot: Int): String =
        "$NOT_OPEN: no browser tab is open in slot $slot; open it with browser_open {\"url\": ..., \"slot\": $slot}"

    /** Refuses (throws) a numbered slot with no live page. Slot 1 is never refused here: it is created on demand. */
    fun requireOpen(slot: Int, isOpen: (Int) -> Boolean) {
        if (slot != DEFAULT && !isOpen(slot)) throw IllegalStateException(notOpen(slot))
    }

    /**
     * The slot a tool call targets: [parse], then [requireOpen] unless the tool may create the tab ([creates],
     * browser_open only). The answer is always the requested slot itself; it never falls back to slot 1.
     */
    fun target(a: JSONObject, creates: Boolean = false, isOpen: (Int) -> Boolean = { false }): Int {
        val slot = parse(a)
        if (!creates) requireOpen(slot, isOpen)
        return slot
    }

    /**
     * browser_open answers an http -> https upgrade the same way on every slot: `upgradedFrom` is the URL the caller
     * asked for. [BrowserController.openCdp] names the same upgrade `upgradedTo`; this maps it for the browser_open
     * answer (slot 1's open already answers `upgradedFrom`) and leaves every other field alone.
     */
    fun upgradedFrom(url: String, result: JSONObject): JSONObject =
        if (result.has("upgradedTo")) result.apply { remove("upgradedTo"); put("upgradedFrom", url) } else result
}
