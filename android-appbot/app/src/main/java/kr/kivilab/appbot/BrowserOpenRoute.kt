package kr.kivilab.appbot

import java.net.URI

/** AppBot's portable command, not a raw remote CDP listener. */
internal data class BrowserOpenRoute(val url: String, val slot: Int) {
    companion object {
        const val USAGE = "사용법: wkappbot cdp open <http(s) or data:text/html URL> [--tab 0..9 | --new-tab [0..9]] (typed argv)"

        /**
         * Why a `cdp open` was not accepted, then the usage line. The URL is never repeated: it may carry a password.
         * [typed] is false when the command came as one string or with non-string items.
         */
        fun refusal(args: List<String>, typed: Boolean): String {
            val url = args.getOrNull(2)
            val u = url?.let { runCatching { URI(it) }.getOrNull() }
            val why = when {
                !typed -> "args는 문자열 배열로 보내야 해요 (한 줄 문자열은 안 받아요)"
                url.isNullOrEmpty() -> "URL이 없어요"
                url.length > 4096 -> "URL이 4096자를 넘어요"
                url.any { it.isWhitespace() || it.isISOControl() } -> "URL에 공백이나 제어 문자가 있어요 (%20처럼 인코딩해 주세요)"
                !CdpAdapter.isDataPage(url) && u?.scheme !in setOf("http", "https") ->
                    "http, https, data:text/html 주소만 열어요"
                !CdpAdapter.isDataPage(url) && u?.rawUserInfo != null -> "URL에 사용자 이름이나 비밀번호를 넣을 수 없어요"
                !CdpAdapter.isDataPage(url) && u?.host == null -> "URL에 호스트 이름이 없어요"
                args.size == 3 -> "URL을 읽을 수 없어요"
                args[3] !in setOf("--tab", "--new-tab") -> "모르는 옵션이에요 (--tab, --new-tab만 돼요)"
                else -> "탭 번호는 0~9 한 자리이고, 옵션 뒤에는 그것만 올 수 있어요"
            }
            return "cdp open 거절: $why. $USAGE"
        }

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
    /** Why [select] gave no slot, or why a tab is not the agent's to close. */
    fun refusal(requested: Int): String =
        if (requested != 0) "사용자가 ${requested}번 탭을 쓰거나 보고 있어요. 다른 번호나 --tab 0을 써 주세요."
        else "덮어쓸 수 있는 브라우저 탭이 없어요. 모두 사용자가 쓰거나 보고 있어요."

    fun select(requested: Int, slots: Collection<Slot>): Int? {
        if (requested !in 0..9) return null
        if (requested != 0) return requested.takeUnless { id -> slots.any { it.id == id && it.ownerControlled } }
        val occupied = slots.map { it.id }.toSet()
        return (2..9).firstOrNull { it !in occupied }
            ?: slots.asSequence().filter { it.id in 2..9 && !it.visible && !it.ownerControlled }
                .minWithOrNull(compareBy<Slot> { it.lastUsed }.thenBy { it.id })?.id
    }
}
