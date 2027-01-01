package kr.kivilab.appbot

/**
 * How the in-app browser presents itself to sites.
 *
 * [DESKTOP] is the default: a desktop Chrome User-Agent with a wide viewport, so sites serve their PC pages
 * (for example a resume list carrying the Copy button that the m.* mobile page leaves out, and PC paths such as
 * /resume/list that a mobile User-Agent bounces back to the mobile host). [MOBILE] puts the WebView's own
 * Android User-Agent and default viewport back. Cookies, logins and the browser lens are untouched by the choice.
 */
internal enum class BrowserMode(val id: String) {
    DESKTOP("desktop"),
    MOBILE("mobile");

    companion object {
        /** Desktop unless a call or the owner's setting says otherwise. */
        val DEFAULT = DESKTOP

        /** "desktop" or "mobile" (trimmed, case-insensitive); null for anything else. */
        fun parse(text: String?): BrowserMode? = when (text?.trim()?.lowercase()) {
            DESKTOP.id -> DESKTOP
            MOBILE.id -> MOBILE
            else -> null
        }
    }
}

/**
 * User-Agent and viewport choices for [BrowserMode]. Pure Kotlin (no Android types) so the JVM tests cover it;
 * [BrowserController] reads the WebView's default User-Agent and applies what this returns to its WebSettings.
 */
internal object BrowserUserAgent {
    /** The most common desktop Chrome platform string; no Mobile, wv or Android token is ever added. */
    const val DESKTOP_PREFIX = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
    const val DESKTOP_SUFFIX = " Safari/537.36"
    /** Only used when the WebView's default User-Agent carries no Chrome version at all. */
    const val FALLBACK_CHROME_VERSION = "120.0.0.0"
    private val CHROME = Regex("""Chrome/([0-9]+(?:\.[0-9]+){0,3})""")
    /** Tokens that mark a mobile Android WebView; a desktop User-Agent carries none of them. */
    val MOBILE_TOKENS = listOf("Mobile", "wv", "Android")

    /** The Chrome version of the WebView's default User-Agent (for example "131.0.6778.200"), or null. */
    fun chromeVersion(defaultUa: String?): String? = defaultUa?.let { CHROME.find(it)?.groupValues?.getOrNull(1) }

    /**
     * A modern desktop Chrome User-Agent carrying the WebView's own Chrome version, so the claim matches the engine
     * that actually renders the page. The default Android WebView tokens (Mobile, wv, Android) are never copied.
     */
    fun desktop(defaultUa: String?): String =
        DESKTOP_PREFIX + "Chrome/" + (chromeVersion(defaultUa) ?: FALLBACK_CHROME_VERSION) + DESKTOP_SUFFIX

    /**
     * The value for WebSettings.userAgentString in [mode]; null for [BrowserMode.MOBILE] means keep the WebView's
     * own default Android User-Agent (setting null restores it).
     */
    fun forMode(mode: BrowserMode, defaultUa: String?): String? = when (mode) {
        BrowserMode.DESKTOP -> desktop(defaultUa)
        BrowserMode.MOBILE -> null
    }

    /** Desktop lays out the page at its desktop width; the mobile layout uses the WebView defaults (false). */
    fun useWideViewport(mode: BrowserMode): Boolean = mode == BrowserMode.DESKTOP

    /** Desktop zooms out to show the whole layout width; the mobile layout uses the WebView defaults (false). */
    fun loadWithOverviewMode(mode: BrowserMode): Boolean = mode == BrowserMode.DESKTOP
}
