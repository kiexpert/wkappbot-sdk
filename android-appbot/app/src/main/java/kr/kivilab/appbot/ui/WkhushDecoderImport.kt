package kr.kivilab.appbot.ui

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.UUID

/**
 * Official import path for a pure-token wkhush decoder package (`.wkdec` + `release.json`).
 *
 * The importer only moves the two caller-supplied files into the app-private install root's
 * `incoming/` folder (`<root>/incoming/package.wkdec` + `release.json`) and then runs the
 * existing host boot contract ([WkhushDecoderHost.boot] -> [WkhushDecoderStore.bootIncoming]):
 * the release pin, package SHA-256, ABI, manifest checks, decoder smoke and the atomic swap all
 * stay in [WkhushDecoderStore]; nothing is re-implemented here. The boot publishes
 * [WkhushDecoderStatus], so the answer carries the same `decoder_status` that `dictation_status`
 * reports.
 *
 * A [Source] is a folder that holds the two fixed file names. The host offers the app work
 * folder ([WorkspaceSource]) and a folder granted through the Storage Access Framework
 * ([Source] implemented in `WkhushDecoderTools`). A refused source leaves `incoming/` and the
 * active package untouched; a refused package stays in `incoming/` with its fixed code in
 * `last_error`, exactly as a capture-start refusal does today.
 */
internal object WkhushDecoderImport {
    const val SCHEMA = "wkhush-decoder-install/1"
    private val LABEL_RE = Regex("[a-z0-9][a-z0-9_-]{0,31}")

    /** Parsed `wkhush_decoder_install` arguments; null on an unknown key, wrong type or unknown source. */
    data class Request(val source: String, val path: String, val label: String)

    /** Defaults: source `workspace`, path empty (the work folder root), SAF label `documents`. */
    fun parseRequest(args: JSONObject): Request? {
        if (args.keys().asSequence().any { it !in setOf("source", "path", "label") }) return null
        val sourceArg = args.opt("source")
        val pathArg = args.opt("path")
        val labelArg = args.opt("label")
        if ((sourceArg != null && sourceArg !is String) || (pathArg != null && pathArg !is String) ||
            (labelArg != null && labelArg !is String)) return null
        val source = (sourceArg as? String ?: "workspace").trim().lowercase(Locale.ROOT)
        if (source != "workspace" && source != "saf") return null
        val label = (labelArg as? String ?: "documents").trim().lowercase(Locale.ROOT)
        if (!LABEL_RE.matches(label)) return null
        return Request(source, (pathArg as? String ?: "").trim(), label)
    }

    /** A source folder that holds `package.wkdec` and `release.json`. */
    interface Source {
        /** Short label of where the files come from (`workspace`, `saf`). */
        val kind: String
        /** Slash path below the source root (empty = the root). */
        val path: String
        /** SAF grant label when the source is a granted folder; null otherwise. */
        val label: String? get() = null

        /**
         * Copies [name] (one of the two fixed file names) from the source to [dest], refusing a
         * file larger than [maxBytes]. Every refusal is a [WkhushDecoderContract.Refusal] with a
         * fixed code.
         */
        fun copy(name: String, dest: File, maxBytes: Int)
    }

    /**
     * Validates a slash folder path below a SAF grant and joins [name] to it (`"work"` +
     * `package.wkdec` -> `"work/package.wkdec"`). Same segment rule as [resolveWorkspaceDir]:
     * absolute, NUL, `.`/`..`, blank and backslash segments are `path_invalid`.
     */
    fun safPath(path: String, name: String): String {
        val c = WkhushDecoderContract
        if (path.contains('\u0000') || path.startsWith("/")) c.refuse("path_invalid")
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.any { it.isBlank() || it == "." || it == ".." || it.contains('\\') }) c.refuse("path_invalid")
        return (segments + name).joinToString("/")
    }

    /** The app work folder (`files/work/home`), the folder `exec` writes and reads. */
    class WorkspaceSource(private val home: File, override val path: String) : Source {
        override val kind: String get() = "workspace"

        override fun copy(name: String, dest: File, maxBytes: Int) {
            val c = WkhushDecoderContract
            val dir = resolveWorkspaceDir(home, path)
            if (Files.isSymbolicLink(dir.toPath())) c.refuse("symlink_refused")
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) c.refuse("source_missing")
            val src = File(dir, name)
            if (Files.isSymbolicLink(src.toPath())) c.refuse("symlink_refused")
            if (!Files.isRegularFile(src.toPath(), NOFOLLOW_LINKS)) {
                c.refuse(if (name == c.INCOMING_PACKAGE) "package_invalid" else "release_invalid")
            }
            val length = try {
                Files.readAttributes(src.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).size()
            } catch (_: IOException) {
                c.refuse("io_error")
            } catch (_: SecurityException) {
                c.refuse("io_error")
            }
            if (length > maxBytes.toLong()) c.refuse("file_too_large")
            val input = try {
                Files.newInputStream(src.toPath(), NOFOLLOW_LINKS)
            } catch (_: IOException) {
                c.refuse("io_error")
            } catch (_: SecurityException) {
                c.refuse("io_error")
            }
            input.use { copyBounded(it, dest, maxBytes) }
        }
    }

    /**
     * Resolves a slash path below [home] to a real directory. Refuses absolute paths, NUL, `.`/`..`,
     * blank and backslash segments (`path_invalid`), symbolic links at any component
     * (`symlink_refused`) and a missing folder (`source_missing`).
     */
    fun resolveWorkspaceDir(home: File, path: String): File {
        val c = WkhushDecoderContract
        if (path.contains('\u0000') || path.startsWith("/")) c.refuse("path_invalid")
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.any { it.isBlank() || it == "." || it == ".." || it.contains('\\') }) c.refuse("path_invalid")
        if (Files.isSymbolicLink(home.toPath())) c.refuse("symlink_refused")
        if (!Files.isDirectory(home.toPath(), NOFOLLOW_LINKS)) c.refuse("source_missing")
        var current = home
        for (segment in segments) {
            val next = File(current, segment)
            if (Files.isSymbolicLink(next.toPath())) c.refuse("symlink_refused")
            current = next
        }
        if (!Files.isDirectory(current.toPath(), NOFOLLOW_LINKS)) c.refuse("source_missing")
        val base = try {
            home.canonicalFile
        } catch (_: IOException) {
            c.refuse("io_error")
        } catch (_: SecurityException) {
            c.refuse("io_error")
        }
        val real = try {
            current.canonicalFile
        } catch (_: IOException) {
            c.refuse("io_error")
        } catch (_: SecurityException) {
            c.refuse("io_error")
        }
        if (real != base && !real.path.startsWith(base.path + File.separator)) c.refuse("path_invalid")
        return current
    }

    /**
     * Streams [input] into [dest] with a hard cap of [maxBytes] and fsyncs it. Shared by the
     * workspace and SAF sources; a refusal deletes the partial [dest].
     */
    fun copyBounded(input: InputStream, dest: File, maxBytes: Int) {
        val c = WkhushDecoderContract
        var total = 0
        try {
            FileOutputStream(dest).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = try {
                        input.read(buffer)
                    } catch (_: IOException) {
                        c.refuse("io_error")
                    }
                    if (n < 0) break
                    if (total + n > maxBytes) c.refuse("file_too_large")
                    try {
                        out.write(buffer, 0, n)
                    } catch (_: IOException) {
                        c.refuse("io_error")
                    }
                    total += n
                }
                try {
                    out.fd.sync()
                } catch (_: IOException) {
                    c.refuse("io_error")
                }
            }
        } catch (e: WkhushDecoderContract.Refusal) {
            runCatching { dest.delete() }
            throw e
        } catch (_: IOException) {
            runCatching { dest.delete() }
            c.refuse("io_error")
        } catch (_: SecurityException) {
            runCatching { dest.delete() }
            c.refuse("io_error")
        }
    }

    /**
     * Copies the source's two files into `<root>/incoming/` and boots the existing host contract
     * ([WkhushDecoderHost.boot] -> [WkhushDecoderStore.bootIncoming]). Returns the install answer:
     * `ok`, `schema`, `state`, `version`, `labels`, `refs`, `last_error`, `source` and the
     * published `decoder_status`.
     *
     * `state`/`version`/`labels`/`refs`/`last_error` and `decoder_status` are the decoder
     * status after the attempt. A refused package is published by the boot; a refused source
     * copy republishes the on-disk state with `last_error` (an active decoder stays active,
     * otherwise the state becomes `error`), and a missing or invalid source never touches
     * `incoming/` or the active package.
     *
     * The whole attempt (incoming copy + boot + status read) holds the host's install-root lock
     * ([WkhushDecoderHost.locked]), so a concurrent install or a capture-start boot cannot see a
     * half-written `incoming/` pair or interleave its store writes.
     */
    fun install(root: File, source: Source, factory: WkhushDecoderEngine.Factory = NativeWkhushDecoderFactory): JSONObject =
        WkhushDecoderHost.locked {
            val copyError: String? = try {
                copyPair(root, source)
                null
            } catch (e: WkhushDecoderContract.Refusal) {
                e.code
            } catch (_: RuntimeException) {
                "io_error"
            }
            if (copyError == null) {
                // Existing boot contract: bootIncoming() verifies the release pin and package,
                // installs atomically (or refuses with a fixed code), then loadActive() and publish().
                WkhushDecoderHost.boot(root, factory).close()
            } else {
                // Same reporting rule as a refused incoming package, read from the disk: an active
                // package stays active with last_error set; a fresh root becomes error with the code.
                WkhushDecoderHost.publishDiskState(root, factory, copyError)
            }
            val snap = WkhushDecoderStatus.json()
            val state = snap.getString("state")
            val lastError = if (snap.isNull("last_error")) null else snap.getString("last_error")
            val version: Any = if (snap.isNull("package_version")) JSONObject.NULL else snap.getInt("package_version")
            val src = JSONObject().put("kind", source.kind).put("path", source.path)
            source.label?.let { src.put("label", it) }
            JSONObject()
                .put("ok", state == "active" && lastError == null)
                .put("schema", SCHEMA)
                .put("state", state)
                .put("version", version)
                .put("labels", snap.getInt("labels"))
                .put("refs", snap.getInt("refs"))
                .put("last_error", lastError ?: JSONObject.NULL)
                .put("source", src)
                .put("decoder_status", snap)
        }

    private fun copyPair(root: File, source: Source) {
        val c = WkhushDecoderContract
        ensureRealDir(root)
        val incoming = File(root, c.INCOMING_DIR)
        ensureRealDir(incoming)
        val pkgTarget = File(incoming, c.INCOMING_PACKAGE)
        val relTarget = File(incoming, c.INCOMING_RELEASE)
        // Refuse an unreplaceable target before anything is moved.
        for (target in listOf(pkgTarget, relTarget)) {
            if (Files.isSymbolicLink(target.toPath())) c.refuse("symlink_refused")
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS) && !Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS)) {
                c.refuse("not_a_file")
            }
        }
        val tag = UUID.randomUUID().toString().take(8)
        val pkgTmp = File(incoming, ".package.wkdec.tmp-$tag")
        val relTmp = File(incoming, ".release.json.tmp-$tag")
        try {
            source.copy(c.INCOMING_PACKAGE, pkgTmp, c.MAX_PACKAGE_BYTES)
            source.copy(c.INCOMING_RELEASE, relTmp, c.MAX_RELEASE_BYTES)
            // Publish the contract names only after both copies completed; when the second move
            // fails, roll both names back (no half-replaced pair left in incoming/).
            try {
                Files.move(pkgTmp.toPath(), pkgTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
                Files.move(relTmp.toPath(), relTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                rollBackPair(pkgTarget, relTarget)
                c.refuse("io_error")
            } catch (_: SecurityException) {
                rollBackPair(pkgTarget, relTarget)
                c.refuse("io_error")
            }
        } finally {
            runCatching { Files.deleteIfExists(pkgTmp.toPath()) }
            runCatching { Files.deleteIfExists(relTmp.toPath()) }
        }
    }

    /** Removes both incoming names after a failed pair move so no mismatched pair is left behind. */
    private fun rollBackPair(pkgTarget: File, relTarget: File) {
        for (target in listOf(pkgTarget, relTarget)) {
            if (!Files.isSymbolicLink(target.toPath())) runCatching { Files.deleteIfExists(target.toPath()) }
        }
    }

    private fun ensureRealDir(dir: File) {
        val c = WkhushDecoderContract
        if (Files.isSymbolicLink(dir.toPath())) c.refuse("symlink_refused")
        if (Files.exists(dir.toPath(), NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) c.refuse("not_dir")
            return
        }
        val made = try {
            dir.mkdirs()
        } catch (_: SecurityException) {
            false
        }
        if (!made && !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) c.refuse("io_error")
    }
}
