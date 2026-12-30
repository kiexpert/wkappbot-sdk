package kr.kivilab.appbot

import java.net.URI
import java.util.concurrent.CountDownLatch

/** One requested navigation of one page, so an open answers about its own page. Mutated on the main thread. */
internal class PageLoad(val jump: Boolean, /** The address asked for; only compared, never logged. */ val asked: String = "") {
    /** Debug record of the starts counted for this open: how many, and the kind ([kindOf]) of the last one. */
    var starts = 0
    var startedBy = "none"
    val done = CountDownLatch(1)
    /** The page reported this navigation starting; a finish reported before that belongs to the one it replaced. */
    var started = false
    var ignoredFinishCallbacks = 0
        private set

    /** Preserve the existing finish gate; count only callbacks ignored before start. */
    fun finishCallback() {
        if (started || jump) done.countDown()
        else if (ignoredFinishCallbacks < Int.MAX_VALUE) ignoredFinishCallbacks++
    }
    var error: String? = null
    var httpStatus = 0
    /** Given up on from outside: a newer open, a closed tab, a dead page. */
    var dropped = false
        private set

    fun drop(why: String) {
        if (done.count == 0L) return
        dropped = true
        error = why
        done.countDown()
    }

    companion object {
        /** A page address as one of a few fixed words, safe to log: never the address itself. */
        fun kindOf(url: String?, asked: String, home: String): String = when {
            url.isNullOrEmpty() -> "none"
            url == asked -> "asked"
            url.startsWith(home) -> "sdk-home"
            url.startsWith("data:") -> "other-data"
            url.startsWith("about:") -> "about"
            url.startsWith("https://") || url.startsWith("http://") -> "other-web"
            else -> "other"
        }
        /** A move to a #part of the page already shown reports no start, only a finish. */
        fun isJump(shown: String?, asked: String): Boolean =
            shown != null && '#' in asked && shown.substringBefore('#') == asked.substringBefore('#')

        /**
         * Where an http(s) open ended up when that is another page than the one asked for, as origin and path only:
         * a redirect's query or fragment can carry a sign-in code, which must not travel back to the caller.
         */
        fun redirectedTo(asked: String, landed: String?): String? {
            val to = landed?.let(::pageOf) ?: return null
            return to.takeIf { it != pageOf(asked) }
        }

        private fun pageOf(url: String): String? {
            val u = runCatching { URI(url) }.getOrNull() ?: return null
            val scheme = u.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return null
            val host = u.host ?: return null
            val port = if (u.port == -1) "" else ":${u.port}"
            return "$scheme://${host.lowercase()}$port${u.rawPath.orEmpty().ifEmpty { "/" }}"
        }
    }
}
