package kr.kivilab.appbot

import java.net.URI

/** Display only an actual web origin: never credentials, path, query, fragment, or page title. */
internal object BrowserPageIdentity {
    fun origin(url: String?): String? {
        val uri = runCatching { URI(url ?: return null) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "https" || it == "http" } ?: return null
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
        val port = uri.port
        if (port !in -1..65535) return null
        return "$scheme://$host" + if (port != -1) ":$port" else ""
    }

    fun title(raw: String?): String? = raw?.filterNot {
        Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt()
    }?.trim()?.take(80)?.takeIf { it.isNotBlank() }

    fun canLoadChild(url: String): Boolean = url == "about:blank" || origin(url) != null
}
