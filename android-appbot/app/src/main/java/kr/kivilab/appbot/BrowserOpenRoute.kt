package kr.kivilab.appbot

import java.net.URI

/** AppBot's portable command, not a raw remote CDP listener. */
internal data class BrowserOpenRoute(val url: String, val slot: Int) {
    companion object {
        fun parse(args: List<String>): BrowserOpenRoute? {
            if (args.take(2) != listOf("cdp", "open") || args.size !in 3..5) return null
            val slot = when {
                args.size == 3 -> 1
                args.size == 4 && args[3] == "--new-tab" -> 0
                args.size == 5 && args[3] in setOf("--new-tab", "--tab") ->
                    args[4].singleOrNull()?.takeIf { it in '0'..'9' }?.digitToInt() ?: return null
                else -> return null
            }
            val url = args[2]
            if (url.length !in 1..4096 || url.any { it.isWhitespace() || it.isISOControl() }) return null
            // data:text/html (percent-encoded, no whitespace) opens a local test page with an opaque origin.
            if (CdpAdapter.isDataPage(url)) return BrowserOpenRoute(url, slot)
            val u = runCatching { URI(url) }.getOrNull() ?: return null
            if (u.scheme !in setOf("http", "https") || u.host == null || u.rawUserInfo != null) return null
            return BrowserOpenRoute(url, slot)
        }
    }
}

/** Slot 1 is always the SDK tab. Automatic allocation never recycles it. */
internal object BrowserTabSlots {
    data class Slot(val id: Int, val lastUsed: Long, val visible: Boolean, val ownerControlled: Boolean)
    fun select(requested: Int, slots: Collection<Slot>): Int? {
        if (requested !in 0..9) return null
        if (requested != 0) return requested.takeUnless { id -> slots.any { it.id == id && it.ownerControlled } }
        val occupied = slots.map { it.id }.toSet()
        return (2..9).firstOrNull { it !in occupied }
            ?: slots.asSequence().filter { it.id in 2..9 && !it.visible && !it.ownerControlled }
                .minWithOrNull(compareBy<Slot> { it.lastUsed }.thenBy { it.id })?.id
    }
}
