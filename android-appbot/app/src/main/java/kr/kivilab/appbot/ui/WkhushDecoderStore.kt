package kr.kivilab.appbot.ui

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/**
 * Host-owned `.wkdec` install root (`wkhush-decoder-hotswap/1`): atomic package switch, monotonic
 * version high-water mark and a verified `last_good` rollback.
 *
 * ```
 * <root>/state.json                          {"schema", "active", "last_good", "highest", ...}
 * <root>/packages/v<N>/manifest.json + decoder/rank15_decoder.py + gallery.bin
 * <root>/incoming/package.wkdec + release.json   (verified and installed at capture start)
 * ```
 *
 * The host verifies the package container, canonical manifest, file hashes and the release pin;
 * the gallery content and the smoke decode are checked by the decoder engine
 * ([WkhushDecoderEngine], the private core library). Any failure — including a full or unwritable
 * disk — is a [WkhushDecoderContract.Refusal]: it leaves `state.json` and the active package
 * untouched, cleans its staging folder, and never stops dictation.
 *
 * A crash between publishing `packages/v<N>` and writing `state.json` leaves an orphan folder the
 * state does not reference (`N > highest`), plus possibly a `.stage-*` folder; both are removed
 * before the next install so the same version can be installed again.
 */
internal class WkhushDecoderStore(
    private val root: File,
    private val factory: WkhushDecoderEngine.Factory = NativeWkhushDecoderFactory,
) {
    data class State(
        val active: Int? = null,
        val lastGood: Int? = null,
        val highest: Int = 0,
        val activeManifestSha256: String? = null,
        val lastGoodManifestSha256: String? = null,
    )

    /**
     * A loaded decoder. The verified gallery (up to 8 MiB) is handed to the native engine once
     * and is NOT retained here: only the manifest metadata and the native handle stay live for
     * the capture session, so a reload peaks at the Java copy + the JNI copy (2 x gallery) and
     * releases both when the engine is created.
     */
    class Loaded(
        val version: Int,
        val manifest: WkdecManifest,
        val engine: WkhushDecoderEngine,
        val fallback: Boolean,
        val fallbackReason: String?,
    ) : AutoCloseable {
        override fun close() = engine.close()
    }

    class Installed(val version: Int, val lastGood: Int?, val highest: Int, val manifestSha256: String)

    class Incoming(val outcome: String, val installed: Installed?)

    private val c = WkhushDecoderContract

    private fun packagesDir() = File(root, c.PACKAGES_DIR)
    private fun packageDir(version: Int) = File(packagesDir(), "v$version")
    private fun stateFile() = File(root, c.STATE_NAME)
    private fun incomingDir() = File(root, c.INCOMING_DIR)

    // ---- state.json ---------------------------------------------------------------

    fun readState(): State {
        val file = stateFile()
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return State()
        if (Files.isSymbolicLink(file.toPath())) c.refuse("symlink_refused")
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) c.refuse("state_corrupt")
        val raw = readFileBounded(file, c.MAX_STATE_BYTES, "state_corrupt")
        val obj = WkhushStrictJson.parseObject(raw, "state_corrupt")
        return validateState(obj)
    }

    private fun validateState(obj: Map<String, Any?>): State {
        val keys = setOf("schema", "active", "last_good", "highest",
            "active_manifest_sha256", "last_good_manifest_sha256")
        if (obj.keys != keys || obj["schema"] != c.STATE_SCHEMA) c.refuse("state_corrupt")
        fun optVersion(name: String): Int? {
            val v = obj[name] ?: return null
            if (v !is Long || v < 1 || v > c.MAX_VERSION) c.refuse("state_corrupt")
            return v.toInt()
        }
        val active = optVersion("active")
        val lastGood = optVersion("last_good")
        val highestRaw = obj["highest"]
        if (highestRaw !is Long || highestRaw < 0 || highestRaw > c.MAX_VERSION) c.refuse("state_corrupt")
        val highest = highestRaw.toInt()
        fun optSha(name: String): String? {
            val v = obj[name] ?: return null
            if (!c.isSha256(v)) c.refuse("state_corrupt")
            return v as String
        }
        val activeSha = optSha("active_manifest_sha256")
        val lastGoodSha = optSha("last_good_manifest_sha256")
        if ((active == null) != (activeSha == null)) c.refuse("state_corrupt")
        if ((lastGood == null) != (lastGoodSha == null)) c.refuse("state_corrupt")
        if (active == null && lastGood != null) c.refuse("state_corrupt")
        if (active != null && active == lastGood) c.refuse("state_corrupt")
        if (active != null && active > highest) c.refuse("state_corrupt")
        if (lastGood != null && lastGood > highest) c.refuse("state_corrupt")
        return State(active, lastGood, highest, activeSha, lastGoodSha)
    }

    private fun writeState(state: State) {
        val obj = linkedMapOf<String, Any?>(
            "schema" to c.STATE_SCHEMA,
            "active" to state.active?.toLong(),
            "last_good" to state.lastGood?.toLong(),
            "highest" to state.highest.toLong(),
            "active_manifest_sha256" to state.activeManifestSha256,
            "last_good_manifest_sha256" to state.lastGoodManifestSha256,
        )
        validateState(obj)
        atomicWrite(stateFile(), WkhushStrictJson.canonical(obj))
    }

    // ---- install / rollback -------------------------------------------------------

    fun install(pkgBytes: ByteArray, expectedSha256: String): Installed {
        if (!c.isSha256(expectedSha256)) c.refuse("bad_sha256")
        if (pkgBytes.isEmpty()) c.refuse("package_empty")
        if (pkgBytes.size > c.MAX_PACKAGE_BYTES) c.refuse("package_too_large")
        if (WkdecPackageReader.sha256Hex(pkgBytes) != expectedSha256) c.refuse("sha256_mismatch")

        ensureRealDir(root, create = true)
        val packages = packagesDir()
        ensureRealDir(packages, create = true)

        val pkg = WkdecPackageReader.read(pkgBytes)
        val manifest = pkg.manifest
        val state = readState()
        if (manifest.version <= state.highest) c.refuse("version_not_newer")
        // Remove leftovers of a crash between publishing packages/v<N> and writing state.json:
        // an unreferenced folder above the high-water mark, and any staging folder.
        cleanStaleInstalls(state)
        val target = packageDir(manifest.version)
        if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) c.refuse("package_exists")

        val stage = File(root, ".stage-${manifest.version}-${UUID.randomUUID().toString().take(12)}")
        var stageLive = true
        try {
            ensureRealDir(stage, create = true)
            ensureRealDir(File(stage, "decoder"), create = true)
            writeNewFile(File(stage, c.MANIFEST_NAME), manifest.canonicalBytes)
            writeNewFile(File(stage, c.FILE_DECODER), pkg.decoderBytes)
            writeNewFile(File(stage, c.FILE_GALLERY), pkg.galleryBytes)
            // Engine validation + smoke + host probe on the staged copy before it can become active.
            verifyPackageDir(stage, expectedVersion = manifest.version, expectedManifestSha256 = null).close()
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) c.refuse("package_exists")
            try {
                if (!stage.renameTo(target)) c.refuse("publish_failed")
            } catch (_: SecurityException) {
                c.refuse("publish_failed")
            }
            stageLive = false
            // A corrupt active package must never replace a healthy last_good: only keep the
            // outgoing active as last_good when it actually verifies.
            val activeHealthy = state.active != null && verifies(state.active!!, state.activeManifestSha256)
            val next = State(
                active = manifest.version,
                lastGood = if (activeHealthy) state.active else state.lastGood,
                highest = manifest.version,
                activeManifestSha256 = manifest.manifestSha256,
                lastGoodManifestSha256 = if (activeHealthy) state.activeManifestSha256 else state.lastGoodManifestSha256,
            )
            try {
                writeState(next)
            } catch (e: Throwable) {
                // state.json was not replaced: remove the orphan package folder.
                runCatching { target.deleteRecursively() }
                throw e
            }
            return Installed(manifest.version, next.lastGood, manifest.version, manifest.manifestSha256)
        } finally {
            if (stageLive) runCatching { stage.deleteRecursively() }
        }
    }

    /** Verifies a host release pin first, then installs the package. */
    fun installFromRelease(pkgBytes: ByteArray, release: Map<String, Any?>): Installed {
        val verified = WkdecPackageReader.verifyRelease(release, pkgBytes)
        val installed = install(pkgBytes, verified.packageSha256)
        if (installed.version != verified.version || installed.manifestSha256 != verified.manifestSha256) {
            c.refuse("release_manifest_mismatch")
        }
        return installed
    }

    fun rollback(): Installed {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) c.refuse("not_installed")
        val state = readState()
        if (state.active == null) c.refuse("not_installed")
        val target = state.lastGood ?: c.refuse("no_last_good")
        try {
            verifyPackageDir(packageDir(target), expectedVersion = target,
                expectedManifestSha256 = state.lastGoodManifestSha256).close()
        } catch (_: WkhushDecoderContract.Refusal) {
            c.refuse("rollback_verify_failed")
        }
        val next = State(
            active = target,
            lastGood = null,
            highest = state.highest,
            activeManifestSha256 = state.lastGoodManifestSha256,
            lastGoodManifestSha256 = null,
        )
        writeState(next)
        return Installed(target, null, state.highest, next.activeManifestSha256!!)
    }

    /** Loads the active package, falling back to a verified `last_good` when the active copy is corrupt. */
    fun loadActive(): Loaded {
        if (Files.isSymbolicLink(root.toPath())) c.refuse("symlink_refused")
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) {
            if (Files.exists(root.toPath(), NOFOLLOW_LINKS)) c.refuse("root_not_dir")
            c.refuse("not_installed")
        }
        val state = readState()
        val active = state.active ?: c.refuse("not_installed")
        try {
            return verifyPackageDir(packageDir(active), expectedVersion = active,
                expectedManifestSha256 = state.activeManifestSha256)
        } catch (e: WkhushDecoderContract.Refusal) {
            val firstError = e.code
            val lastGood = state.lastGood
            if (lastGood != null) {
                try {
                    val loaded = verifyPackageDir(packageDir(lastGood), expectedVersion = lastGood,
                        expectedManifestSha256 = state.lastGoodManifestSha256)
                    return Loaded(loaded.version, loaded.manifest, loaded.engine,
                        fallback = true, fallbackReason = firstError)
                } catch (_: WkhushDecoderContract.Refusal) {
                    c.refuse("no_usable_package")
                }
            }
            throw e
        }
    }

    /**
     * Picks up `incoming/package.wkdec` + `incoming/release.json` when both are present.
     * Returns null when there is nothing to do; a refused incoming package stays on disk and the
     * refusal code is thrown (the caller reports it, the app keeps running with the active package).
     */
    fun bootIncoming(): Incoming? {
        val dir = incomingDir()
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return null
        val pkgFile = File(dir, c.INCOMING_PACKAGE)
        val relFile = File(dir, c.INCOMING_RELEASE)
        val hasPkg = Files.exists(pkgFile.toPath(), NOFOLLOW_LINKS)
        val hasRel = Files.exists(relFile.toPath(), NOFOLLOW_LINKS)
        if (!hasPkg && !hasRel) return null
        if (!hasPkg || !hasRel) c.refuse("incoming_invalid")
        val pkgBytes = readFileBounded(pkgFile, c.MAX_PACKAGE_BYTES, "package_invalid")
        val relRaw = readFileBounded(relFile, c.MAX_RELEASE_BYTES, "release_invalid")
        val release = WkhushStrictJson.parseObject(relRaw, "release_invalid")
        val verified = WkdecPackageReader.verifyRelease(release, pkgBytes)
        val state = readState()
        if (state.active == verified.version && state.activeManifestSha256 == verified.manifestSha256) {
            consumeIncoming()
            return Incoming("already_installed", null)
        }
        val installed = try {
            install(pkgBytes, verified.packageSha256)
        } catch (e: WkhushDecoderContract.Refusal) {
            if (e.code == "version_not_newer") c.refuse("incoming_stale")
            throw e
        }
        consumeIncoming()
        return Incoming("installed", installed)
    }

    private fun consumeIncoming() {
        val dir = incomingDir()
        runCatching { File(dir, c.INCOMING_PACKAGE).delete() }
        runCatching { File(dir, c.INCOMING_RELEASE).delete() }
    }

    // ---- verification -------------------------------------------------------------

    /** Full re-verification of an installed package folder (hashes, native gallery load, smoke). */
    /** True when the installed package folder at [version] still fully verifies (read-only). */
    private fun verifies(version: Int, manifestSha256: String?): Boolean = try {
        verifyPackageDir(packageDir(version), version, manifestSha256).close()
        true
    } catch (_: WkhushDecoderContract.Refusal) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun verifyPackageDir(dir: File, expectedVersion: Int?, expectedManifestSha256: String?): Loaded {
        if (Files.isSymbolicLink(packagesDir().toPath())) c.refuse("symlink_refused")
        if (Files.isSymbolicLink(dir.toPath())) c.refuse("symlink_refused")
        if (Files.isSymbolicLink(File(dir, "decoder").toPath())) c.refuse("symlink_refused")
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) c.refuse("package_corrupt")
        val manifestRaw = readFileBounded(File(dir, c.MANIFEST_NAME), c.MAX_MANIFEST_BYTES, "package_corrupt")
        if (expectedManifestSha256 != null && WkdecPackageReader.sha256Hex(manifestRaw) != expectedManifestSha256) {
            c.refuse("manifest_mismatch")
        }
        val manifest = WkdecPackageReader.parseManifest(manifestRaw)
        if (expectedVersion != null && manifest.version != expectedVersion) c.refuse("package_corrupt")
        val decoder = readFileBounded(File(dir, c.FILE_DECODER), c.MAX_DECODER_BYTES, "package_corrupt")
        val galleryBytes = readFileBounded(File(dir, c.FILE_GALLERY), c.MAX_GALLERY_BYTES, "package_corrupt")
        if (decoder.size != manifest.decoderBytes || WkdecPackageReader.sha256Hex(decoder) != manifest.decoderSha256 ||
            galleryBytes.size != manifest.galleryBytes || WkdecPackageReader.sha256Hex(galleryBytes) != manifest.gallerySha256) {
            c.refuse("file_hash_mismatch")
        }
        // The private core engine reads the gallery, checks its label/ref counts against the
        // manifest and runs the package's smoke decode plus the host first-ref probe. The
        // gallery ByteArray is only borrowed here; it is not kept in [Loaded].
        val engine = factory.create(galleryBytes, manifest.config, manifest.labels, manifest.refs)
        try {
            if (!engine.smoke(manifest.smokeTokens, manifest.smokeOrtho, manifest.smokeExpect)) {
                c.refuse("smoke_failed")
            }
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
        return Loaded(manifest.version, manifest, engine, fallback = false, fallbackReason = null)
    }

    /** Verifies the active and `last_good` packages without switching anything. */
    fun verifyInstalled(): List<Pair<String, Int>> {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) c.refuse("not_installed")
        val state = readState()
        val active = state.active ?: c.refuse("not_installed")
        val checked = ArrayList<Pair<String, Int>>()
        verifyPackageDir(packageDir(active), active, state.activeManifestSha256).close()
        checked.add("active" to active)
        state.lastGood?.let { last ->
            verifyPackageDir(packageDir(last), last, state.lastGoodManifestSha256).close()
            checked.add("last_good" to last)
        }
        return checked
    }

    /** Installed package versions as `v<N>` directory names (read-only). */
    fun installedVersions(): List<Int> {
        val dir = packagesDir()
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return emptyList()
        return dir.list()?.mapNotNull { name ->
            if (name.length > 1 && name[0] == 'v' && name.substring(1).all { it in '0'..'9' }) name.substring(1).toIntOrNull() else null
        }?.sorted() ?: emptyList()
    }

    // ---- file helpers -------------------------------------------------------------

    private fun ensureRealDir(dir: File, create: Boolean) {
        if (Files.isSymbolicLink(dir.toPath())) c.refuse("symlink_refused")
        if (Files.exists(dir.toPath(), NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) c.refuse("not_dir")
            return
        }
        if (create) {
            val made = try { dir.mkdirs() } catch (_: SecurityException) { false }
            if (!made && !dir.isDirectory) c.refuse("io_error")
        }
    }

    /** Removes staging folders and unreferenced package folders above the high-water mark. */
    private fun cleanStaleInstalls(state: State) {
        val names = try { root.list() } catch (_: SecurityException) { null } ?: return
        for (name in names) {
            if (!name.startsWith(".stage-")) continue
            val f = File(root, name)
            if (!Files.isSymbolicLink(f.toPath()) && Files.isDirectory(f.toPath(), NOFOLLOW_LINKS)) {
                runCatching { f.deleteRecursively() }
            }
        }
        val names2 = try { root.list() } catch (_: SecurityException) { null } ?: return
        for (name in names2) {
            if (name.startsWith(".state.json.tmp-")) {
                val f = File(root, name)
                if (Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS)) runCatching { f.delete() }
            }
        }
        val packages = packagesDir()
        if (!Files.isDirectory(packages.toPath(), NOFOLLOW_LINKS)) return
        val versions = try { packages.list() } catch (_: SecurityException) { null } ?: return
        for (name in versions) {
            if (name.length <= 1 || name[0] != 'v' || !name.substring(1).all { it in '0'..'9' }) continue
            val version = name.substring(1).toIntOrNull() ?: continue
            if (version <= state.highest) continue // state-owned (active/last_good) or below the mark
            val f = File(packages, name)
            if (Files.isSymbolicLink(f.toPath())) continue
            if (Files.isDirectory(f.toPath(), NOFOLLOW_LINKS)) runCatching { f.deleteRecursively() }
        }
    }

    private fun readFileBounded(file: File, maxBytes: Int, missingCode: String): ByteArray {
        if (Files.isSymbolicLink(file.toPath())) c.refuse("symlink_refused")
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) c.refuse(missingCode)
        val len = file.length()
        if (len > maxBytes.toLong()) c.refuse("file_too_large")
        // Bounded stream read: a file that grows between length() and read is cut at maxBytes+1
        // instead of loading unbounded bytes into memory.
        return try {
            val buf = java.io.ByteArrayOutputStream(minOf(len.toInt().coerceAtLeast(0), maxBytes))
            file.inputStream().use { input ->
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    if (buf.size() + n > maxBytes) c.refuse("file_too_large")
                    buf.write(chunk, 0, n)
                }
            }
            buf.toByteArray()
        } catch (_: IOException) {
            c.refuse(missingCode)
        } catch (_: SecurityException) {
            c.refuse(missingCode)
        }
    }

    private fun writeNewFile(file: File, data: ByteArray) {
        file.parentFile?.let { ensureRealDir(it, create = true) }
        if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) c.refuse("package_exists")
        try {
            FileOutputStream(file).use { out ->
                out.write(data)
                out.fd.sync()
            }
        } catch (_: IOException) {
            runCatching { file.delete() }
            c.refuse("io_error")
        } catch (_: SecurityException) {
            runCatching { file.delete() }
            c.refuse("io_error")
        }
    }

    private fun atomicWrite(target: File, data: ByteArray) {
        ensureRealDir(target.parentFile ?: root, create = true)
        val temp = File(target.parentFile, ".${target.name}.tmp-${UUID.randomUUID().toString().take(8)}")
        try {
            try {
                FileOutputStream(temp).use { out ->
                    out.write(data)
                    out.fd.sync()
                }
            } catch (_: IOException) {
                c.refuse("state_write_failed")
            } catch (_: SecurityException) {
                c.refuse("state_write_failed")
            }
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS) && Files.isDirectory(target.toPath(), NOFOLLOW_LINKS)) {
                c.refuse("not_dir")
            }
            val renamed = try { temp.renameTo(target) } catch (_: SecurityException) { false }
            if (!renamed) c.refuse("state_write_failed")
        } finally {
            if (temp.exists()) runCatching { temp.delete() }
        }
    }
}
