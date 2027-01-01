package kr.kivilab.appbot

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The Android side of the claude install: the npm registry reads and the archive download of [ClaudeRelease.Source].
 * Nothing is downloaded unless the registry says an Android native package exists, and one install runs at a time.
 */
internal object ClaudeRuntime {
    private const val MAX_LATEST = 65_536
    private const val MAX_PACKAGE = 16_384

    /** The real network behind [ClaudeRelease.installFromRegistry]: HTTPS text reads and a streamed tarball. */
    private val source = object : ClaudeRelease.Source {
        override fun text(url: String, max: Int): String? = AgyRuntime.https(url, max)
        override fun open(url: String): Pair<Int, InputStream?> {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            return try {
                val status = conn.responseCode
                if (status != 200) {
                    conn.disconnect()
                    return status to null
                }
                val stream = conn.inputStream
                val wrapped = object : java.io.FilterInputStream(stream) {
                    override fun close() { try { super.close() } finally { conn.disconnect() } }
                }
                status to wrapped
            } catch (e: Exception) {
                conn.disconnect()
                0 to null
            }
        }
    }

    /**
     * Synchronized app-wide (the object is a singleton): a second `--install` waits for the first and then finds the
     * program in place instead of writing over the same `.part` file. The digest is checked before the rename, so a
     * running sector never sees a half-written binary.
     */
    @Synchronized
    fun install(dest: File, version: String? = null): AgyRelease.Installed {
        if (dest.isFile) return AgyRelease.Installed.Ok(dest, dest.length())
        return ClaudeRelease.installFromRegistry(dest, source, version)
    }
}
