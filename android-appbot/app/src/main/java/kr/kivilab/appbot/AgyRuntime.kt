package kr.kivilab.appbot

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/** One finished or killed agy process: exit -1 when it was stopped, timedOut at the time limit, [stopped] when the hook watch ended it. */
internal class AgyRun(val exit: Int, val output: String, val timedOut: Boolean, val stopped: String? = null)

/** The Android side of the agy road: an argv run (no shell) and the one-time HTTPS download checked by [AgyRelease]. */
internal object AgyRuntime {
    /** The official manifest URL. Empty until the release owner sets it; an empty URL refuses the download, it never guesses one. */
    const val MANIFEST_URL = "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json"
    private const val MAX_OUTPUT = 64_000
    private const val MAX_MANIFEST = 16_384
    private const val POLL_MS = 100L

    /** Starts [argv] in [cwd] with HOME set to [home]; ends it and what it started when [timeoutMs] runs out or [watch] says stop. */
    fun run(argv: List<String>, cwd: File, home: File, timeoutMs: Long, watch: AgyHookWatch? = null,
            env: Map<String, String?> = emptyMap(),
            kill: (Int) -> Unit = { android.os.Process.killProcess(it) }): AgyRun {
        cwd.mkdirs(); home.mkdirs()
        val marker = java.util.UUID.randomUUID().toString()
        val p = ProcessBuilder(argv).directory(cwd).redirectErrorStream(true)
            .apply { env.forEach { (k, v) -> if (v == null) environment().remove(k) else environment()[k] = v }; environment()["HOME"] = home.path; environment()[ShellProcess.MARKER] = marker }.start()
        val out = ByteArrayOutputStream()
        val reader = Thread { p.inputStream.use { it.copyTo(out, 8192) } }.apply { start() }
        fun text() = String(out.toByteArray(), Charsets.UTF_8).take(MAX_OUTPUT)
        val began = System.nanoTime()
        var done = false
        var stopped: String? = null
        while (true) {
            val left = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
            if (p.waitFor(left.coerceIn(0L, POLL_MS), TimeUnit.MILLISECONDS)) { done = true; break }
            if (left <= 0) break
            stopped = watch?.check(text(), timeoutMs - left, false)
            if (stopped != null) break
        }
        if (!done) { ShellProcess.endMarked(p, argv, marker, kill); p.destroyForcibly(); p.waitFor(5, TimeUnit.SECONDS) }
        reader.join(2_000)
        return AgyRun(if (done) p.exitValue() else -1, text(), !done && stopped == null, stopped)
    }

    /** Downloads the manifest, then the archive it names, into [dest] through [AgyRelease]; any failure is a code, never a partial file. */
    fun install(dest: File): AgyRelease.Installed {
        if (MANIFEST_URL.isEmpty()) return AgyRelease.Installed.Failed("manifest_url_unset")
        val json = https(MANIFEST_URL, MAX_MANIFEST) ?: return AgyRelease.Installed.Failed("manifest_unreachable")
        val m = when (val parsed = AgyRelease.parseManifest(json)) {
            is AgyRelease.Parsed.Bad -> return AgyRelease.Installed.Failed(parsed.code)
            is AgyRelease.Parsed.Ok -> parsed.manifest
        }
        val conn = URL(m.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000; conn.readTimeout = 60_000
        return try {
            if (conn.responseCode != 200) AgyRelease.Installed.Failed("archive_http_${conn.responseCode}")
            else AgyRelease.install(m, conn.inputStream, dest)
        } finally { conn.disconnect() }
    }

    /** One HTTPS GET of at most [max] bytes; shared with [ClaudeRuntime], which reads npm registry metadata the same way. */
    internal fun https(url: String, max: Int): String? {
        if (!url.startsWith("https://")) return null
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000; conn.readTimeout = 30_000
        return try {
            if (conn.responseCode != 200) return null
            conn.inputStream.use { s ->
                val buf = ByteArray(max)
                var n = 0
                while (n < max) { val r = s.read(buf, n, max - n); if (r < 0) break; n += r }
                String(buf, 0, n, Charsets.UTF_8)
            }
        } catch (e: java.io.IOException) { null } finally { conn.disconnect() }
    }
}
