package kr.kivilab.appbot

import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64

/**
 * The npm metadata of `@anthropic-ai/claude-code` that decides whether the standalone Claude Code CLI can be installed
 * on this phone (pure Kotlin, no Android import).
 *
 * Since 2.1.113 the npm package is a wrapper whose postinstall copies a per-platform native binary from an
 * optionalDependency; `install.cjs` knows a `linux-arm64-android` key, but Anthropic publishes no such package: as of
 * 2.1.358 (2026-12-24) none of the 592 published versions lists an Android optionalDependency, and
 * `@anthropic-ai/claude-code-linux-arm64-android` answers 404 on the registry. So the install reads the latest metadata
 * first and refuses at once with a named reason when the Android build is absent, before a single byte of the archive is
 * downloaded. The day the package exists, the same code downloads it, checks the registry's sha512 integrity and
 * unpacks the `package/claude` entry through [AgyRelease.install] (the one streamed, digest-checked untar).
 */
internal object ClaudeRelease {
    const val PACKAGE = "@anthropic-ai/claude-code"
    const val ANDROID_PACKAGE = "@anthropic-ai/claude-code-linux-arm64-android"
    const val REGISTRY = "https://registry.npmjs.org/"
    const val ENTRY = "package/claude"
    /** The ~350 MB native binary is about 500 MB unpacked; these limits bound one install. */
    const val MAX_PACKED = 512L shl 20
    const val MAX_UNPACKED = 768L shl 20
    private const val HOST = "registry.npmjs.org"
    private const val PATH_PREFIX = "/@anthropic-ai/claude-code-linux-arm64-android/-/"
    private val VERSION = Regex("[0-9A-Za-z][0-9A-Za-z.+-]{0,39}")

    val latestUrl: String get() = REGISTRY + PACKAGE + "/latest"
    fun versionUrl(version: String): String = REGISTRY + PACKAGE + "/" + version
    fun packageUrl(version: String): String = REGISTRY + ANDROID_PACKAGE + "/" + version

    /** A valid npm version string (a `--install --version` pin or a dependency value); anything else is refused. */
    fun validVersion(version: String): Boolean = VERSION.matches(version.trim())

    /** What [installFromRegistry] needs from the network, so the decision path is unit-testable without a socket. */
    interface Source {
        /** One text GET of at most [max] bytes; null when it could not be read. */
        fun text(url: String, max: Int): String?
        /** Opens [url]; returns the HTTP status and, on 200, its stream (the caller closes it). */
        fun open(url: String): Pair<Int, java.io.InputStream?>
    }

    /**
     * The opt-in install decision path, pure: reads the wrapper release (pinned by [version] when given, else latest),
     * refuses at once with `android_native_not_published` before opening any archive when the release has no Android
     * dependency, otherwise reads the Android package metadata and downloads, verifies and unpacks it.
     */
    fun installFromRegistry(dest: java.io.File, source: Source, version: String? = null): AgyRelease.Installed {
        val base = if (version == null) latestUrl else versionUrl(version.trim()).also { if (!validVersion(version)) return AgyRelease.Installed.Failed("invalid_version") }
        val latest = source.text(base, 65_536) ?: return AgyRelease.Installed.Failed("registry_unreachable")
        val ready = when (val l = parseLatest(latest)) {
            is Latest.Unavailable -> return AgyRelease.Installed.Failed(l.code)
            is Latest.Ready -> l
        }
        val pkg = source.text(packageUrl(ready.packageVersion), 16_384) ?: return AgyRelease.Installed.Failed("package_metadata_unreachable")
        val manifest = when (val p = parsePackage(pkg)) {
            is Parsed.Bad -> return AgyRelease.Installed.Failed(p.code)
            is Parsed.Ok -> p.manifest
        }
        val (status, stream) = source.open(manifest.url)
        if (status != 200 || stream == null) return AgyRelease.Installed.Failed("archive_http_$status")
        return stream.use { install(manifest, it, dest) }
    }

    sealed class Latest {
        /** [appVersion] is the latest wrapper release; [packageVersion] the Android native package it depends on. */
        class Ready(val appVersion: String, val packageVersion: String) : Latest()
        /** No installable Android build: [code] is `android_native_not_published` or `registry_metadata_invalid`. */
        class Unavailable(val code: String, val appVersion: String = "", val platforms: List<String> = emptyList()) : Latest()
    }

    sealed class Parsed { class Ok(val manifest: AgyRelease.Manifest) : Parsed(); class Bad(val code: String) : Parsed() }

    /** Reads `.../claude-code/latest`: an Android optionalDependency makes the build installable; its absence is the honest refusal. */
    fun parseLatest(json: String): Latest {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return Latest.Unavailable("registry_metadata_invalid")
        val app = o.optString("version").trim()
        if (app.isEmpty()) return Latest.Unavailable("registry_metadata_invalid")
        val deps = o.optJSONObject("optionalDependencies") ?: JSONObject()
        val platforms = deps.keys().asSequence().map { it.removePrefix("$PACKAGE-") }.sorted().toList()
        val v = deps.optString(ANDROID_PACKAGE).trim()
        if (v.isEmpty()) return Latest.Unavailable("android_native_not_published", app, platforms)
        if (!VERSION.matches(v)) return Latest.Unavailable("registry_metadata_invalid", app)
        return Latest.Ready(app, v)
    }

    /** Reads `.../claude-code-linux-arm64-android/<version>`: the tarball URL and its `dist.integrity` (sha512-<base64>). */
    fun parsePackage(json: String): Parsed {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return Parsed.Bad("package_metadata_invalid")
        val dist = o.optJSONObject("dist") ?: return Parsed.Bad("package_metadata_invalid")
        val url = dist.optString("tarball")
        if (!validUrl(url)) return Parsed.Bad("url_rejected")
        val hex = integritySha512(dist.optString("integrity")) ?: return Parsed.Bad("integrity_malformed")
        return Parsed.Ok(AgyRelease.Manifest(o.optString("version").trim(), url, hex))
    }

    /** `sha512-<base64 of 64 bytes>` → 128 lower-case hex; null for any other shape. */
    fun integritySha512(integrity: String): String? {
        if (!integrity.startsWith("sha512-")) return null
        val raw = try {
            Base64.getDecoder().decode(integrity.removePrefix("sha512-"))
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (raw.size != 64) return null
        return raw.joinToString("") { "%02x".format(it) }
    }

    /** https, host registry.npmjs.org, no port or user info, the Android package's own tarball folder, no dot segments. */
    fun validUrl(url: String): Boolean = try {
        val u = URI(url)
        u.scheme == "https" && u.host == HOST && u.port == -1 && u.userInfo == null &&
            u.rawPath.orEmpty().startsWith(PATH_PREFIX) && !url.contains("..")
    } catch (e: URISyntaxException) { false }

    /** The same digest-checked untar the agy download uses, with the npm entry name `package/claude`. */
    fun install(m: AgyRelease.Manifest, input: java.io.InputStream, dest: java.io.File,
                maxPacked: Long = MAX_PACKED, maxUnpacked: Long = MAX_UNPACKED): AgyRelease.Installed =
        AgyRelease.install(m, input, dest, maxPacked = maxPacked, maxUnpacked = maxUnpacked, entry = ENTRY)

    /** One plain sentence for a failure code: what happened and that nothing was downloaded or kept. Never a secret. */
    fun describe(code: String): String = when (code) {
        "android_native_not_published" ->
            "the latest $PACKAGE npm release publishes no Android native build (no $ANDROID_PACKAGE dependency; it ships " +
                "linux-x64/arm64 glibc+musl, macOS and Windows builds only), so the claude CLI cannot be installed on this " +
                "phone yet and nothing was downloaded"
        "registry_metadata_invalid" -> "the npm registry answer for $PACKAGE was not usable (registry_metadata_invalid); nothing was installed"
        "invalid_version" -> "the requested version is not a valid npm version string (invalid_version); nothing was installed"
        "registry_unreachable" -> "the npm registry could not be reached (registry_unreachable); nothing was installed"
        "package_metadata_unreachable" -> "the Android package metadata could not be reached (package_metadata_unreachable); nothing was installed"
        "package_metadata_invalid" -> "the Android package metadata was not usable (package_metadata_invalid); nothing was installed"
        "url_rejected" -> "the tarball address was not the registry's own $ANDROID_PACKAGE archive (url_rejected); nothing was installed"
        "integrity_malformed" -> "the registry integrity digest was not a sha512 digest (integrity_malformed); nothing was installed"
        "digest_mismatch" -> "the downloaded archive did not match the registry's sha512 digest (digest_mismatch); nothing was installed"
        "entry_missing" -> "the package archive held no $ENTRY binary (entry_missing); nothing was installed"
        "packed_too_large" -> "the archive was larger than the install limit (packed_too_large); nothing was installed"
        "unpacked_too_large" -> "the binary was larger than the install limit (unpacked_too_large); nothing was installed"
        "rename_failed" -> "the verified binary could not be moved into place (rename_failed); nothing was installed"
        else -> if (code.startsWith("archive_http_")) "the registry archive download answered HTTP ${code.removePrefix("archive_http_")} (nothing was installed)"
        else "the claude CLI install failed ($code); nothing was installed"
    }
}
