package kr.kivilab.appbot

import java.net.URI

/** AppBot's portable command, not a raw remote CDP listener. [mode] null keeps the slot's current browser mode. */
internal data class BrowserOpenRoute(val url: String, val slot: Int, val mode: BrowserMode? = null) {
    companion object {
        const val USAGE = "사용법: wkappbot cdp open <http(s) or data:text/html URL> [--tab 0..9 | --new-tab [0..9]] [--mode desktop|mobile] (typed argv)"
        private const val TAB_RANGE = "탭 번호는 0~9 한 자리이고, 옵션 뒤에는 그것만 올 수 있어요"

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
                else -> flagRefusal(args.drop(3)) ?: "URL을 읽을 수 없어요"
            }
            return "cdp open 거절: $why. $USAGE"
        }

        /** Why the options after the URL are not accepted, or null when they are. */
        private fun flagRefusal(rest: List<String>): String? {
            var i = 0
            var sawSlot = false
            var sawMode = false
            while (i < rest.size) {
                when (rest[i]) {
                    "--tab" -> {
                        if (sawSlot) return "탭 옵션은 하나만 쓸 수 있어요"
                        rest.getOrNull(i + 1)?.singleOrNull()?.takeIf { it in '0'..'9' } ?: return TAB_RANGE
                        sawSlot = true
                        i += 2
                    }
                    "--new-tab" -> {
                        if (sawSlot) return "탭 옵션은 하나만 쓸 수 있어요"
                        sawSlot = true
                        val next = rest.getOrNull(i + 1)
                        i += if (next?.singleOrNull()?.takeIf { it in '0'..'9' } != null) 2 else 1
                    }
                    "--mode" -> {
                        if (sawMode) return "모드 옵션은 하나만 쓸 수 있어요"
                        if (BrowserMode.parse(rest.getOrNull(i + 1)) == null) return "모드는 desktop 또는 mobile만 돼요"
                        sawMode = true
                        i += 2
                    }
                    else -> return "모르는 옵션이에요 (--tab, --new-tab, --mode만 돼요)"
                }
            }
            return null
        }

        /** A URL a browser slot may load: the same scheme, host, credential and whitespace rules as `cdp open`. */
        fun checkedUrl(url: String): String? {
            if (url.length !in 1..4096 || url.any { it.isWhitespace() || it.isISOControl() }) return null
            // data:text/html (percent-encoded, no whitespace) opens a local test page with an opaque origin.
            if (CdpAdapter.isDataPage(url)) return url
            val u = runCatching { URI(url) }.getOrNull() ?: return null
            if (u.scheme !in setOf("http", "https") || u.host == null || u.rawUserInfo != null) return null
            return url
        }

        fun parse(args: List<String>): BrowserOpenRoute? {
            if (args.take(2) != listOf("cdp", "open") || args.size < 3) return null
            val url = checkedUrl(args[2]) ?: return null
            val rest = args.drop(3)
            var slot = 1
            var slotSeen = false
            var mode: BrowserMode? = null
            var i = 0
            while (i < rest.size) {
                when (rest[i]) {
                    "--tab" -> {
                        if (slotSeen) return null
                        val n = rest.getOrNull(i + 1)?.singleOrNull()?.takeIf { it in '0'..'9' }?.digitToInt() ?: return null
                        slot = n; slotSeen = true; i += 2
                    }
                    "--new-tab" -> {
                        if (slotSeen) return null
                        val next = rest.getOrNull(i + 1)
                        val n = next?.singleOrNull()?.takeIf { it in '0'..'9' }?.digitToInt()
                        if (n != null) { slot = n; i += 2 } else { slot = 0; i += 1 }
                        slotSeen = true
                    }
                    "--mode" -> {
                        if (mode != null) return null
                        mode = BrowserMode.parse(rest.getOrNull(i + 1)) ?: return null
                        i += 2
                    }
                    else -> return null
                }
            }
            return BrowserOpenRoute(url, slot, mode)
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
