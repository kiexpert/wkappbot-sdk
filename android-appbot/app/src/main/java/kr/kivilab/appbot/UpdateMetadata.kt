package kr.kivilab.appbot

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

/**
 * Reads which build is published. The version file at its plain download address comes first: it costs no API quota. The
 * releases API (60 calls an hour without sign-in, shared by everything on the same address) is asked only when that file is
 * missing or unreadable. Nothing here decides an install: the checksum, version and signer checks stay with the updater.
 */
internal object UpdateMetadata {
    /** The download of a half-published release does not match its version file yet: try again, never install. */
    private const val MISMATCH = "published_build_not_visible_yet_retry: update APK sha256 mismatch"
    private val GITHUB_HOSTS = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")
    private const val MAX_REDIRECTS = 5

    /** [asset] is read from [root]; [api] names the release's assets for the second road. [trusted] judges every address. */
    fun read(root: String, api: String, asset: String, trusted: (URL) -> Boolean = ::githubOnly): JSONObject {
        runCatching { versionFile(root + asset, trusted) }.onSuccess { return it }
        val assets = getJson(api).optJSONArray("assets") ?: throw Exception("latest release has no assets")
        val url = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.optString("name") == asset }?.optString("browser_download_url")
        check(url == root + asset) { "unexpected_release_metadata_asset" }
        return versionFile(root + asset, trusted)
    }

    fun githubOnly(url: URL): Boolean = url.protocol == "https" && url.host in GITHUB_HOSTS

    fun checkDigest(actual: String, published: String) = check(actual == published) { MISMATCH }

    private fun versionFile(url: String, trusted: (URL) -> Boolean): JSONObject {
        val file = getJson(url, trusted)
        check(file.optLong("versionCode") > 0 && file.optString("versionName").isNotEmpty() &&
            file.optString("sha256").matches(Regex("[a-f0-9]{64}")) && file.optString("url").isNotEmpty()) { "unreadable_version_file" }
        return file
    }

    /** With [trusted], redirects are followed one by one and each address is judged; without it the platform's own rules apply. */
    fun getJson(url: String, trusted: ((URL) -> Boolean)? = null): JSONObject {
        var at = URL(url)
        repeat(MAX_REDIRECTS + 1) {
            check(trusted == null || trusted(at)) { "untrusted_update_address" }
            val conn = at.openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.instanceFollowRedirects = trusted == null
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "appbot-android-update-check")
            try {
                val code = conn.responseCode
                val next = if (trusted != null && code in 300..399) conn.getHeaderField("Location") else null
                if (next == null) {
                    if (code !in 200..299) throw Exception(failure(conn, code, url))
                    return JSONObject(conn.inputStream.bufferedReader().readText())
                }
                at = URL(at, next)
            } finally { conn.disconnect() }
        }
        throw Exception("too_many_redirects")
    }

    private fun failure(conn: HttpURLConnection, code: Int, url: String): String {
        val wait = conn.getHeaderField("Retry-After")?.toLongOrNull()?.let { Instant.now().plusSeconds(it).epochSecond }
        val reset = conn.getHeaderField("x-ratelimit-reset")?.toLongOrNull()
            ?.takeIf { conn.getHeaderField("x-ratelimit-remaining") == "0" }
        val until = (wait ?: reset)?.takeIf { code == 403 || code == 429 }
        return if (until != null) "rate limited, retry after ${Instant.ofEpochSecond(until)}: GET $url -> HTTP $code"
        else "GET $url -> HTTP $code"
    }
}
