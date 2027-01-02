package kr.kivilab.appbot.ui

import java.io.File
import java.io.FileOutputStream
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
 * Any failure leaves `state.json` and the active package untouched and cleans its staging folder.
 * A corrupt active package never runs: `loadActive` re-verifies hashes, gallery and the package's
 * own smoke decode and falls back to the verified `last_good` (read-only; only `rollback` switches
 * state). The package's decoder source file is opaque bytes here — it is hash-pinned and kept on
 * disk, while the on-device decode is the fixed host adapter ([WkhushSpanDecoder]).
 */
internal class WkhushDecoderStore(private val root: File) {
    data class State(
        val active: Int? = null,
        val lastGood: Int? = null,
        val highest: Int = 0,
        val activeManifestSha256: String? = null,
        val lastGoodManifestSha256: String? = null,
    )

    class Loaded(
        val version: Int,
        val manifest: WkdecManifest,
        val packages: WkdecPackage,
        val decoder: WkhushSpanDecoder,
        val fallback: Boolean,
        val fallbackReason: String?,
    )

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
        val target = packageDir(manifest.version)
        if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) c.refuse("package_exists")

        val stage = File(root, ".stage-${manifest.version}-${UUID.randomUUID().toString().take(12)}")
        var stageLive = true
        var published = false
        try {
            ensureRealDir(stage, create = true)
            ensureRealDir(File(stage, "decoder"), create = true)
            writeNewFile(File(stage, c.MANIFEST_NAME), manifest.canonicalBytes)
            writeNewFile(File(stage, c.FILE_DECODER), pkg.decoderBytes)
            writeNewFile(File(stage, c.FILE_GALLERY), pkg.galleryBytes)
            // Smoke + host probe on the staged copy before it can become active.
            verifyPackageDir(stage, expectedVersion = manifest.version, expectedManifestSha256 = null)
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) c.refuse("package_exists")
            if (!stage.renameTo(target)) c.refuse("publish_failed")
            stageLive = false
            published = true
            val next = State(
                active = manifest.version,
                lastGood = state.active,
                highest = manifest.version,
                activeManifestSha256 = manifest.manifestSha256,
                lastGoodManifestSha256 = state.activeManifestSha256,
            )
            try {
                writeState(next)
            } catch (e: Throwable) {
                // state.json was not replaced: remove the orphan package folder. The staging folder
                // was already renamed away and is not removed when it may be the only copy.
                if (published) target.deleteRecursively()
                throw e
            }
            return Installed(manifest.version, next.lastGood, manifest.version, manifest.manifestSha256)
        } finally {
            if (stageLive) stage.deleteRecursively()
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
                expectedManifestSha256 = state.lastGoodManifestSha256)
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
                    return Loaded(loaded.version, loaded.manifest, loaded.packages, loaded.decoder,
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

    /** Full re-verification of an installed package folder (hashes, gallery, smoke, host probe). */
    private fun verifyPackageDir(dir: File, expectedVersion: Int?, expectedManifestSha256: String?): Loaded {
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
        val gallery = Wk15Gal1Codec.decode(galleryBytes)
        if (gallery.nLabels != manifest.labels || gallery.nRefs != manifest.refs) c.refuse("gallery_mismatch")
        val pkg = WkdecPackage(manifest, decoder, galleryBytes, gallery)
        val engine = WkhushSpanDecoder(gallery, manifest.config)
        // Package-declared smoke decode must reproduce its own expected text.
        val smoke = try {
            engine.decodeStream(manifest.smokeTokens, manifest.smokeOrtho)
        } catch (_: WkhushDecoderContract.Refusal) {
            c.refuse("smoke_failed")
        }
        if (smoke.text != manifest.smokeExpect || !c.isUiText(smoke.text)) c.refuse("smoke_failed")
        // Host-derived probe, independent of the manifest smoke: first ref must decode exact to its label.
        if (!engine.hostProbe()) c.refuse("smoke_failed")
        return Loaded(manifest.version, manifest, pkg, engine, fallback = false, fallbackReason = null)
    }

    /** Verifies the active and `last_good` packages without switching anything. */
    fun verifyInstalled(): List<Pair<String, Int>> {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) c.refuse("not_installed")
        val state = readState()
        val active = state.active ?: c.refuse("not_installed")
        val checked = ArrayList<Pair<String, Int>>()
        verifyPackageDir(packageDir(active), active, state.activeManifestSha256)
        checked.add("active" to active)
        state.lastGood?.let { last ->
            verifyPackageDir(packageDir(last), last, state.lastGoodManifestSha256)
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
        if (create && !dir.mkdirs() && !dir.isDirectory) c.refuse("not_dir")
    }

    private fun readFileBounded(file: File, maxBytes: Int, missingCode: String): ByteArray {
        if (Files.isSymbolicLink(file.toPath())) c.refuse("symlink_refused")
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) c.refuse(missingCode)
        val len = file.length()
        if (len > maxBytes.toLong()) c.refuse("file_too_large")
        return try {
            file.readBytes().also { if (it.size > maxBytes) c.refuse("file_too_large") }
        } catch (_: java.io.IOException) {
            c.refuse(missingCode)
        }
    }

    private fun writeNewFile(file: File, data: ByteArray) {
        file.parentFile?.let { ensureRealDir(it, create = true) }
        if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) c.refuse("package_exists")
        FileOutputStream(file).use { out ->
            out.write(data)
            out.fd.sync()
        }
    }

    private fun atomicWrite(target: File, data: ByteArray) {
        ensureRealDir(target.parentFile ?: root, create = true)
        val temp = File(target.parentFile, ".${target.name}.tmp-${UUID.randomUUID().toString().take(8)}")
        try {
            FileOutputStream(temp).use { out ->
                out.write(data)
                out.fd.sync()
            }
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS) && Files.isDirectory(target.toPath(), NOFOLLOW_LINKS)) {
                c.refuse("not_dir")
            }
            if (!temp.renameTo(target)) c.refuse("state_write_failed")
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}
