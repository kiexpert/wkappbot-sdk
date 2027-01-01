package kr.kivilab.appbot

import java.net.URI

/**
 * Plain-http to https upgrade for main-frame navigations, without turning cleartext on.
 *
 * The app's network security config forbids cleartext (except loopback), so an http:// link or redirect lands on
 * net::ERR_CLEARTEXT_NOT_PERMITTED. A site that redirects to http:// after a login (for example JobKorea's
 * http://m.jobkorea.co.kr/?1=1) is sent to the same https:// address instead: same host, port, path and query,
 * only the scheme changes. Local and private addresses are left alone so the loopback bridge (localhost,
 * 127.0.0.1) and the owner's LAN devices keep working exactly as before.
 */
internal object BrowserHttpsPolicy {
    /**
     * True for addresses that are not publicly reachable and must not be forced to https: localhost (and its
     * subdomains), .local mDNS names, single-label intranet names, IPv6 loopback ::1, IPv6 unique-local fc00::/7,
     * IPv6 link-local fe80::/10, IPv4-mapped private addresses, and IPv4 0.0.0.0/8, 10/8, 100.64/10, 127/8,
     * 169.254/16, 172.16/12, 192.168/16. Pure string parsing: no DNS lookup is made.
     */
    fun isLocalOrPrivateHost(host: String?): Boolean {
        val h = host?.trim()?.trim('[', ']')?.trimEnd('.')?.lowercase() ?: return false
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h == "local" || h.endsWith(".local")) return true
        if (h.contains(':')) return isLocalOrPrivateIpv6(h)
        if (!h.contains('.')) return true // a single-label name is an intranet host, not a public internet name
        return isLocalOrPrivateIpv4(h)
    }

    private fun isLocalOrPrivateIpv4(h: String): Boolean {
        val parts = h.split('.')
        if (parts.size != 4 || parts.any { p -> p.isEmpty() || p.length > 3 || p.any { it !in '0'..'9' } }) return false
        val o = parts.map { it.toIntOrNull() ?: return false }
        if (o.any { it !in 0..255 }) return false
        return o[0] == 0 || o[0] == 10 || o[0] == 127 || (o[0] == 100 && o[1] in 64..127) ||
            (o[0] == 169 && o[1] == 254) || (o[0] == 192 && o[1] == 168) || (o[0] == 172 && o[1] in 16..31)
    }

    private fun isLocalOrPrivateIpv6(h: String): Boolean {
        if (h == "::" || h == "::1" || h == "0:0:0:0:0:0:0:1") return true
        if (h.startsWith("::ffff:")) {
            val mapped = h.removePrefix("::ffff:")
            if (mapped.contains('.')) return isLocalOrPrivateIpv4(mapped)
        }
        val first = h.substringBefore(':')
        if (first.isEmpty()) return false
        val head = first.toIntOrNull(16) ?: return false
        return head in 0xfc00..0xfdff || head in 0xfe80..0xfebf // unique-local fc00::/7, link-local fe80::/10
    }

    /**
     * The https:// address to load instead of [url], or null when [url] is left to the WebView: not a main-frame
     * GET request (a POST body must not be dropped), not plain http (https, data:, about:, blob:, ...), malformed,
     * or a local/private host. An explicit http port 80 is dropped (https has its own default port); any other
     * port is kept as given.
     */
    fun upgrade(url: String?, mainFrame: Boolean = true, method: String? = "GET"): String? {
        if (!mainFrame || url == null) return null
        if (!method.isNullOrBlank() && !method.equals("GET", ignoreCase = true)) return null
        if (!url.startsWith("http://", ignoreCase = true)) return null
        val u = runCatching { URI(url) }.getOrNull() ?: return null
        val host = u.host ?: return null
        if (isLocalOrPrivateHost(host)) return null
        val raw = u.rawAuthority ?: return null
        if (raw.isEmpty()) return null
        val authority = if (u.port == 80) raw.removeSuffix(":80") else raw
        val out = StringBuilder("https://").append(authority).append(u.rawPath.orEmpty())
        u.rawQuery?.let { out.append('?').append(it) }
        u.rawFragment?.let { out.append('#').append(it) }
        return out.toString()
    }
}

/**
 * Per-WebView stop for http -> https upgrade loops. A server that keeps answering an upgraded https address with
 * a redirect back to plain http (or a page that reloads its own plain-http address) must not make the WebView
 * bounce forever: the same upgraded address is not upgraded again inside [windowMs], and one navigation chain
 * gets at most [maxPerChain] upgrades until a page lands cleanly ([onPageLanded]) or the window passes.
 * An explicit open resets the guard ([reset]) because the caller asked for a fresh navigation.
 * Callers pass monotonic [nowMs] (SystemClock.elapsedRealtime) from the main thread only.
 */
internal class HttpsUpgradeGuard(
    private val windowMs: Long = 10_000L,
    private val maxPerChain: Int = 4,
) {
    private val upgradedAt = HashMap<String, Long>()
    private var chainCount = 0
    private var chainStartMs = 0L

    /** The https:// address to load instead of [url], or null to leave [url] to the WebView. */
    fun decide(url: String?, mainFrame: Boolean, nowMs: Long, method: String? = "GET"): String? {
        val https = BrowserHttpsPolicy.upgrade(url, mainFrame, method) ?: return null
        prune(nowMs)
        if (https in upgradedAt) return null // already upgraded recently: a bounce back or a reload loop, stop
        if (chainCount > 0 && nowMs - chainStartMs >= windowMs) { chainCount = 0; chainStartMs = 0L }
        if (chainCount >= maxPerChain) return null
        if (chainCount == 0) chainStartMs = nowMs
        chainCount += 1
        upgradedAt[https] = nowMs
        return https
    }

    /** A page finished without an error: the chain ends, but an address upgraded recently stays remembered. */
    fun onPageLanded() { chainCount = 0; chainStartMs = 0L }

    /** A fresh explicit navigation (open / cdp open): forget chains and remembered addresses. */
    fun reset() {
        upgradedAt.clear()
        chainCount = 0
        chainStartMs = 0L
    }

    private fun prune(nowMs: Long) {
        val it = upgradedAt.entries.iterator()
        while (it.hasNext()) if (nowMs - it.next().value >= windowMs) it.remove()
    }
}
