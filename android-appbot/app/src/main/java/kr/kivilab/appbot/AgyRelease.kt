package kr.kivilab.appbot

import java.io.*
import java.net.*
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Antigravity CLI release (pure Kotlin). One streamed pass over the packed `.tar.gz`; the entry `antigravity` is renamed into place only after the sha512 matched. */
internal object AgyRelease {
    const val ENTRY = "antigravity"
    const val MAX_PACKED = 200L shl 20
    const val MAX_UNPACKED = 500L shl 20
    private const val HOST = "storage.googleapis.com"
    private const val PATH_PREFIX = "/antigravity-public/"
    private val FIELD = Regex("\"(version|url|sha512)\"\\s*:\\s*\"([^\"\\\\]*)\"")
    private val SHA512 = Regex("[0-9a-fA-F]{128}")

    data class Manifest(val version: String, val url: String, val sha512: String)
    sealed class Parsed { class Ok(val manifest: Manifest) : Parsed(); class Bad(val code: String) : Parsed() }
    sealed class Installed { class Ok(val file: File, val bytes: Long) : Installed(); class Failed(val code: String) : Installed() }

    /** Flat string members only; the first occurrence of each key wins. */
    fun parseManifest(json: String): Parsed {
        val f = HashMap<String, String>()
        for (m in FIELD.findAll(json)) f.putIfAbsent(m.groupValues[1], m.groupValues[2])
        val version = f["version"]; val url = f["url"]; val sha = f["sha512"]
        if (version.isNullOrBlank() || url == null || sha == null) return Parsed.Bad("manifest_fields_missing")
        if (!validUrl(url)) return Parsed.Bad("url_rejected")
        if (!SHA512.matches(sha)) return Parsed.Bad("sha512_malformed")
        return Parsed.Ok(Manifest(version.trim(), url, sha.lowercase()))
    }

    /** https, host storage.googleapis.com, no port or user info, path under /antigravity-public/, no dot segments. */
    fun validUrl(url: String): Boolean = try {
        val u = URI(url)
        u.scheme == "https" && u.host == HOST && u.port == -1 && u.userInfo == null && u.rawPath.orEmpty().startsWith(PATH_PREFIX) && !url.contains("..")
    } catch (e: URISyntaxException) { false }

    /** Streams [input] (the packed archive) into the entry [entry] (agy's `antigravity` by default; the Claude release passes its npm entry name) at [dest]; a failure leaves neither [dest] nor its `.part` file. */
    fun install(m: Manifest, input: InputStream, dest: File, maxPacked: Long = MAX_PACKED, maxUnpacked: Long = MAX_UNPACKED, entry: String = ENTRY): Installed {
        val part = File(dest.parentFile, dest.name + ".part").also { it.delete() }
        val digest = MessageDigest.getInstance("SHA-512")
        var packed = 0L
        var size = -1L
        try {
            val hashed = object : InputStream() {
                override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 1) -1 else it[0].toInt() and 0xff }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = input.read(b, off, len)
                    if (n > 0) {
                        packed += n
                        if (packed > maxPacked) throw IOException("packed_too_large")
                        digest.update(b, off, n)
                    }
                    return n
                }
            }
            GZIPInputStream(hashed).use { size = untar(it, part, maxUnpacked, entry) }
            val rest = ByteArray(8192); while (hashed.read(rest, 0, rest.size) > 0) Unit // trailing packed bytes are hashed too
            if (digest.digest().joinToString("") { "%02x".format(it) } != m.sha512) return fail(part, "digest_mismatch")
            if (size < 0) return fail(part, "entry_missing")
            part.setExecutable(true, false)
            // Rename replaces an older program in one step; deleting it first would leave none when the rename fails.
            if (!part.renameTo(dest)) return fail(part, "rename_failed")
            return Installed.Ok(dest, size)
        } catch (e: IOException) {
            return fail(part, e.message ?: "io_error")
        } catch (e: RuntimeException) {
            return fail(part, "archive_invalid")
        }
    }

    private fun fail(part: File, code: String): Installed { part.delete(); return Installed.Failed(code) }

    /** Walks a ustar stream: the one regular entry named exactly [name] (no path; agy's `antigravity`) goes to [part]; every other entry is skipped. Returns its size or -1. */
    private fun untar(src: InputStream, part: File, maxUnpacked: Long, name: String): Long {
        val h = ByteArray(512)
        var total = 0L
        var entry = -1L
        while (readHeader(src, h)) {
            if (h.all { it == 0.toByte() }) break
            val size = octal(h, 124, 12)
            total += size
            if (total > maxUnpacked) throw IOException("unpacked_too_large")
            val prefix = if (ascii(h, 257, 5) == "ustar") ascii(h, 345, 155) else ""
            val full = if (prefix.isEmpty()) ascii(h, 0, 100) else "$prefix/${ascii(h, 0, 100)}"
            val wanted = entry < 0 && (h[156] == 0.toByte() || h[156] == '0'.code.toByte()) && full == name
            if (wanted) { FileOutputStream(part).use { copy(src, size, it) }; entry = size } else copy(src, size, null)
            copy(src, (512L - size % 512L) % 512L, null)
        }
        return entry
    }

    /** Fills [h] with one 512-byte block; false at a clean end of stream, a short block is a truncated archive. */
    private fun readHeader(src: InputStream, h: ByteArray): Boolean {
        var n = 0
        while (n < h.size) { val r = src.read(h, n, h.size - n); if (r < 0) { if (n == 0) return false; throw IOException("archive_truncated") }; n += r }
        return true
    }

    private fun copy(src: InputStream, n: Long, out: OutputStream?) {
        val buf = ByteArray(1 shl 16)
        var left = n
        while (left > 0) {
            val r = src.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (r < 0) throw IOException("archive_truncated")
            out?.write(buf, 0, r); left -= r
        }
    }

    private fun ascii(h: ByteArray, off: Int, len: Int): String = String(h, off, len, Charsets.US_ASCII).substringBefore('\u0000')

    /** Octal header field; base-256 sizes are not used by this archive and are refused. */
    private fun octal(h: ByteArray, off: Int, len: Int): Long {
        val s = ascii(h, off, len).trim()
        if (h[off].toInt() and 0x80 != 0 || s.startsWith("-")) throw IOException("archive_invalid")
        return if (s.isEmpty()) 0L else s.toLong(8)
    }
}
