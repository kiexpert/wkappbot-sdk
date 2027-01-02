package kr.kivilab.appbot.ui

import java.security.MessageDigest
import java.util.zip.CRC32

/** A verified `.wkdec` package: closed manifest + its bytes. The gallery bytes are opaque here;
 * the private core engine validates and reads them. */
internal class WkdecPackage(
    val manifest: WkdecManifest,
    val decoderBytes: ByteArray,
    val galleryBytes: ByteArray,
)

/** Validated `manifest.json` of a `.wkdec` package (`wkhush-decoder-hotswap/1`). */
internal class WkdecManifest(
    val version: Int,
    val minHostApi: Int,
    val labels: Int,
    val refs: Int,
    val decoderSha256: String,
    val decoderBytes: Int,
    val gallerySha256: String,
    val galleryBytes: Int,
    val config: WkhushDecoderContract.Config,
    val smokeTokens: IntArray,
    val smokeOrtho: List<String?>?,
    val smokeExpect: String,
    /** The already-canonical manifest bytes (checked to equal their own canonical form). */
    val canonicalBytes: ByteArray,
) {
    val manifestSha256: String get() = WkdecPackageReader.sha256Hex(canonicalBytes)
}

/** Verified host release pin `wkhush-decoder-release/1`. */
internal class VerifiedRelease(
    val version: Int,
    val channel: String,
    val packageSha256: String,
    val packageBytes: Int,
    val manifestSha256: String,
)

internal object WkdecPackageReader {
    private val ALLOWED = setOf(
        WkhushDecoderContract.MANIFEST_NAME,
        WkhushDecoderContract.FILE_DECODER,
        WkhushDecoderContract.FILE_GALLERY,
    )
    private val RELEASE_KEYS = setOf(
        "schema", "channel", "version", "package_sha256", "package_bytes", "abi", "min_host_api",
        "manifest_sha256",
    )
    private val CHANNELS = setOf("stable", "beta", "canary")
    private val MANIFEST_REQUIRED = setOf(
        "schema", "abi", "version", "min_host_api", "files", "labels", "refs", "smoke",
    )
    private val MANIFEST_ALLOWED = MANIFEST_REQUIRED + "config"

    /** Reads and verifies a `.wkdec` package (strict ZIP entries, canonical manifest, file hashes).
     * The gallery content is validated by the decoder engine when the package is loaded. */
    fun read(pkg: ByteArray): WkdecPackage {
        val c = WkhushDecoderContract
        if (pkg.isEmpty()) c.refuse("package_empty")
        if (pkg.size > c.MAX_PACKAGE_BYTES) c.refuse("package_too_large")
        val entries = readEntries(pkg)
        val manifest = parseManifest(entries.getValue(c.MANIFEST_NAME))
        val decoder = entries.getValue(c.FILE_DECODER)
        val galleryBytes = entries.getValue(c.FILE_GALLERY)
        if (decoder.size != manifest.decoderBytes || sha256Hex(decoder) != manifest.decoderSha256) {
            c.refuse("file_hash_mismatch")
        }
        if (galleryBytes.size != manifest.galleryBytes || sha256Hex(galleryBytes) != manifest.gallerySha256) {
            c.refuse("file_hash_mismatch")
        }
        return WkdecPackage(manifest, decoder, galleryBytes)
    }

    /**
     * Verifies a host release pin against package bytes BEFORE the install root is touched.
     * Returns the verified identity; any mismatch is a fixed-code refusal.
     */
    fun verifyRelease(release: Map<String, Any?>, pkg: ByteArray): VerifiedRelease {
        val c = WkhushDecoderContract
        if (release.keys != RELEASE_KEYS) c.refuse("release_invalid")
        if (release["schema"] != c.RELEASE_SCHEMA) c.refuse("release_invalid")
        val channel = release["channel"] as? String
        if (channel == null || channel !in CHANNELS) c.refuse("release_invalid")
        val version = release["version"]
        if (version !is Long || version < 1 || version > c.MAX_VERSION) c.refuse("release_invalid")
        if (!c.isSha256(release["package_sha256"])) c.refuse("release_invalid")
        val pkgBytes = release["package_bytes"]
        if (pkgBytes !is Long || pkgBytes < 1 || pkgBytes > c.MAX_PACKAGE_BYTES) c.refuse("release_invalid")
        val abi = release["abi"] as? String ?: c.refuse("release_invalid")
        if (abi != c.ABI_SCHEMA) c.refuse("release_abi_mismatch")
        val minHost = release["min_host_api"]
        if (minHost !is Long || minHost < 1) c.refuse("release_invalid")
        if (minHost > c.HOST_API) c.refuse("release_host_api_too_new")
        val manifestPin = release["manifest_sha256"]
        if (manifestPin != null && !c.isSha256(manifestPin)) c.refuse("release_invalid")

        if (pkg.size.toLong() != pkgBytes) c.refuse("release_size_mismatch")
        if (sha256Hex(pkg) != release["package_sha256"]) c.refuse("release_sha256_mismatch")
        val entries = try {
            readEntries(pkg)
        } catch (_: WkhushDecoderContract.Refusal) {
            c.refuse("release_invalid")
        }
        val manifestRaw = entries.getValue(c.MANIFEST_NAME)
        val manifestSha = sha256Hex(manifestRaw)
        if (manifestPin != null && manifestSha != manifestPin) c.refuse("release_manifest_mismatch")
        val parsed = WkhushStrictJson.parseObject(manifestRaw, "release_invalid")
        if (!WkhushStrictJson.canonical(parsed).contentEquals(manifestRaw)) c.refuse("release_invalid")
        val keys = parsed.keys
        if (!(keys.containsAll(MANIFEST_REQUIRED) && MANIFEST_ALLOWED.containsAll(keys))) c.refuse("release_invalid")
        if (parsed["schema"] != c.HOTSWAP_SCHEMA) c.refuse("release_invalid")
        if (parsed["abi"] != c.ABI_SCHEMA) c.refuse("release_abi_mismatch")
        val mVersion = parsed["version"]
        if (mVersion !is Long) c.refuse("release_invalid")
        if (mVersion != version) c.refuse("release_version_mismatch")
        val mHost = parsed["min_host_api"]
        if (mHost !is Long || mHost < 1) c.refuse("release_invalid")
        if (mHost > c.HOST_API) c.refuse("release_host_api_too_new")
        if (mHost != minHost) c.refuse("release_invalid")
        return VerifiedRelease(version.toInt(), channel, release["package_sha256"] as String,
            pkgBytes.toInt(), manifestSha)
    }

    /** Parses and validates `manifest.json` bytes (closed keys, canonical JSON, smoke, config). */
    fun parseManifest(raw: ByteArray): WkdecManifest {
        val c = WkhushDecoderContract
        if (raw.isEmpty() || raw.size > c.MAX_MANIFEST_BYTES) c.refuse("manifest_invalid")
        val obj = WkhushStrictJson.parseObject(raw, "manifest_invalid")
        // SPEC: manifest.json is closed canonical JSON; a non-canonical manifest is refused so a
        // later canonical re-write can never change its sha256.
        if (!WkhushStrictJson.canonical(obj).contentEquals(raw)) c.refuse("manifest_invalid")
        val keys = obj.keys
        if (!(keys.containsAll(MANIFEST_REQUIRED) && MANIFEST_ALLOWED.containsAll(keys))) c.refuse("manifest_invalid")
        if (obj["schema"] != c.HOTSWAP_SCHEMA) c.refuse("manifest_invalid")
        if (obj["abi"] != c.ABI_SCHEMA) c.refuse("abi_mismatch")
        val version = obj["version"]
        if (version !is Long || version < 1 || version > c.MAX_VERSION) c.refuse("manifest_invalid")
        val minHost = obj["min_host_api"]
        if (minHost !is Long || minHost < 1 || minHost > 1_000_000) c.refuse("manifest_invalid")
        if (minHost > c.HOST_API) c.refuse("host_api_too_new")
        val labels = obj["labels"]
        if (labels !is Long || labels < 0 || labels > c.GALLERY_MAX_LABELS) c.refuse("manifest_invalid")
        val refs = obj["refs"]
        if (refs !is Long || refs < 1 || refs > c.GALLERY_MAX_REFS) c.refuse("manifest_invalid")

        val files = obj["files"] as? Map<*, *> ?: c.refuse("manifest_invalid")
        if (files.keys != setOf(c.FILE_DECODER, c.FILE_GALLERY)) c.refuse("manifest_invalid")
        fun fileEntry(name: String, cap: Int): Pair<String, Int> {
            val entry = files[name] as? Map<*, *> ?: c.refuse("manifest_invalid")
            if (entry.keys != setOf("sha256", "bytes")) c.refuse("manifest_invalid")
            val sha = entry["sha256"]
            if (!c.isSha256(sha)) c.refuse("manifest_invalid")
            val size = entry["bytes"]
            if (size !is Long || size < 1 || size > cap) c.refuse("manifest_invalid")
            return (sha as String) to size.toInt()
        }
        val (decoderSha, decoderBytes) = fileEntry(c.FILE_DECODER, c.MAX_DECODER_BYTES)
        val (gallerySha, galleryBytes) = fileEntry(c.FILE_GALLERY, c.MAX_GALLERY_BYTES)

        val smoke = obj["smoke"] as? Map<*, *> ?: c.refuse("manifest_invalid")
        if (!setOf("tokens", "expect_text").all { it in smoke.keys } ||
            smoke.keys.any { it != "tokens" && it != "ortho" && it != "expect_text" }) c.refuse("manifest_invalid")
        val tokensRaw = smoke["tokens"] as? List<*> ?: c.refuse("manifest_invalid")
        if (tokensRaw.size !in 1..4096) c.refuse("manifest_invalid")
        val tokens = IntArray(tokensRaw.size) { i ->
            val t = tokensRaw[i]
            if (t !is Long || t < -32768 || t > 65535) c.refuse("manifest_invalid")
            t.toInt()
        }
        val orthoRaw = smoke["ortho"]
        val ortho: List<String?>? = when (orthoRaw) {
            null -> null
            is List<*> -> {
                if (orthoRaw.size > tokens.size) c.refuse("manifest_invalid")
                orthoRaw.map { o ->
                    if (o == null) null
                    else {
                        if (o !is String || o.length != 5 || o.any { it != '0' && it != '1' }) c.refuse("manifest_invalid")
                        o
                    }
                }
            }
            else -> c.refuse("manifest_invalid")
        }
        val expect = smoke["expect_text"] as? String ?: c.refuse("manifest_invalid")
        if (expect.toByteArray(Charsets.UTF_8).size > 2048) c.refuse("manifest_invalid")

        val configMap = obj["config"] ?: emptyMap<String, Any?>()
        val configObj = configMap as? Map<*, *> ?: c.refuse("manifest_invalid")
        @Suppress("UNCHECKED_CAST")
        val config = c.parseConfig(configObj as Map<String, Any?>)

        return WkdecManifest(
            version = version.toInt(), minHostApi = minHost.toInt(), labels = labels.toInt(), refs = refs.toInt(),
            decoderSha256 = decoderSha, decoderBytes = decoderBytes, gallerySha256 = gallerySha, galleryBytes = galleryBytes,
            config = config, smokeTokens = tokens, smokeOrtho = ortho, smokeExpect = expect, canonicalBytes = raw.copyOf(),
        )
    }

    /** Strict `.wkdec` ZIP reader: exactly the three allowed stored entries, no comment/trailing bytes. */
    private fun readEntries(pkg: ByteArray): Map<String, ByteArray> {
        val c = WkhushDecoderContract
        // End of central directory must be the last 22 bytes, with no archive comment.
        if (pkg.size < 22) c.refuse("package_invalid")
        val eocd = pkg.size - 22
        if (u32(pkg, eocd) != 0x06054b50L) c.refuse("package_invalid")
        val disk = u16(pkg, eocd + 4)
        val cdDisk = u16(pkg, eocd + 6)
        val onDisk = u16(pkg, eocd + 8)
        val total = u16(pkg, eocd + 10)
        val cdSize = u32(pkg, eocd + 12)
        val cdOffset = u32(pkg, eocd + 16)
        val commentLen = u16(pkg, eocd + 20)
        if (commentLen != 0 || disk != 0 || cdDisk != 0) c.refuse("package_invalid")
        if (onDisk != ALLOWED.size || total != ALLOWED.size) c.refuse("unsafe_entry")
        if (cdOffset + cdSize != eocd.toLong()) c.refuse("package_invalid")

        class Entry(val name: String, val method: Int, val crc: Long, val size: Int, val localOffset: Int)

        val entries = ArrayList<Entry>(ALLOWED.size)
        var p = cdOffset.toInt()
        val cdEnd = (cdOffset + cdSize).toInt()
        repeat(total) {
            if (p + 46 > cdEnd || u32(pkg, p) != 0x02014b50L) c.refuse("package_invalid")
            val flags = u16(pkg, p + 8)
            val method = u16(pkg, p + 10)
            val crc = u32(pkg, p + 16)
            val compSize = u32(pkg, p + 20)
            val uncompSize = u32(pkg, p + 24)
            val nameLen = u16(pkg, p + 28)
            val extraLen = u16(pkg, p + 30)
            val entryCommentLen = u16(pkg, p + 32)
            val diskStart = u16(pkg, p + 34)
            val extAttr = u32(pkg, p + 38)
            val localOffset = u32(pkg, p + 42)
            if (p + 46 + nameLen + extraLen + entryCommentLen > cdEnd) c.refuse("package_invalid")
            val name = String(pkg, p + 46, nameLen, Charsets.UTF_8)
            p += 46 + nameLen + extraLen + entryCommentLen
            if (name !in ALLOWED || name.any { it == '\u0000' || it == '\\' } || name.startsWith("/") || name.endsWith("/")) {
                c.refuse("unsafe_entry")
            }
            if (entries.any { it.name == name }) c.refuse("unsafe_entry")
            // Any flag bit (encryption, data descriptor, UTF-8 extras, …) and any extra field or
            // per-entry comment is refused: a .wkdec has one canonical byte layout only.
            if (flags != 0) c.refuse("unsafe_entry")
            if (extraLen != 0 || entryCommentLen != 0) c.refuse("unsafe_entry")
            if (method != 0) c.refuse("unsafe_entry") // deterministic .wkdec is ZIP_STORED only
            if (diskStart != 0) c.refuse("package_invalid")
            val mode = ((extAttr ushr 16) and 0xF000).toInt()
            if (mode != 0 && mode != 0x8000) c.refuse("unsafe_entry")
            if (compSize != uncompSize) c.refuse("package_invalid")
            val cap = when (name) {
                c.MANIFEST_NAME -> c.MAX_MANIFEST_BYTES
                c.FILE_DECODER -> c.MAX_DECODER_BYTES
                else -> c.MAX_GALLERY_BYTES
            }
            if (uncompSize > cap.toLong()) c.refuse("file_too_large")
            if (compSize > Int.MAX_VALUE) c.refuse("package_invalid")
            if (localOffset > Int.MAX_VALUE) c.refuse("package_invalid")
            entries.add(Entry(name, method, crc, compSize.toInt(), localOffset.toInt()))
        }
        if (p != cdEnd) c.refuse("package_invalid")
        if (entries.map { it.name }.toSet() != ALLOWED) c.refuse("unsafe_entry")

        val out = HashMap<String, ByteArray>()
        val ranges = ArrayList<IntArray>()
        for (e in entries) {
            val lh = e.localOffset
            if (lh < 0 || lh + 30 > cdOffset) c.refuse("package_invalid")
            if (u32(pkg, lh) != 0x04034b50L) c.refuse("package_invalid")
            val flags = u16(pkg, lh + 6)
            val method = u16(pkg, lh + 8)
            val crc = u32(pkg, lh + 14)
            val compSize = u32(pkg, lh + 18)
            val uncompSize = u32(pkg, lh + 22)
            val nameLen = u16(pkg, lh + 26)
            val extraLen = u16(pkg, lh + 28)
            if (flags != 0) c.refuse("unsafe_entry")
            if (extraLen != 0) c.refuse("unsafe_entry")
            if (method != e.method) c.refuse("package_invalid")
            if (crc != e.crc || compSize != e.size.toLong() || uncompSize != e.size.toLong()) c.refuse("package_invalid")
            val nameAt = lh + 30
            if (nameAt + nameLen + extraLen > cdOffset) c.refuse("package_invalid")
            if (String(pkg, nameAt, nameLen, Charsets.UTF_8) != e.name) c.refuse("package_invalid")
            val dataAt = nameAt + nameLen + extraLen
            val dataEnd = dataAt + e.size
            if (dataEnd > cdOffset) c.refuse("package_invalid")
            ranges.add(intArrayOf(lh, dataEnd))
            val data = pkg.copyOfRange(dataAt, dataEnd)
            val crc32 = CRC32().apply { update(data) }.value
            if (crc32 != e.crc) c.refuse("package_invalid")
            out[e.name] = data
        }
        // Every byte from 0 to the central directory must belong to one local entry, contiguously:
        // no prefix, no hidden gap and no overlapping local header or data.
        ranges.sortBy { it[0] }
        var covered = 0
        for (r in ranges) {
            if (r[0] != covered || r[1] < r[0]) c.refuse("package_invalid")
            covered = r[1]
        }
        if (covered != cdOffset.toInt()) c.refuse("package_invalid")
        return out
    }

    fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append("0123456789abcdef"[v shr 4])
                append("0123456789abcdef"[v and 0xF])
            }
        }
    }

    private fun u16(data: ByteArray, at: Int): Int =
        (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(data: ByteArray, at: Int): Long =
        (data[at].toLong() and 0xFF) or
            ((data[at + 1].toLong() and 0xFF) shl 8) or
            ((data[at + 2].toLong() and 0xFF) shl 16) or
            ((data[at + 3].toLong() and 0xFF) shl 24)
}
