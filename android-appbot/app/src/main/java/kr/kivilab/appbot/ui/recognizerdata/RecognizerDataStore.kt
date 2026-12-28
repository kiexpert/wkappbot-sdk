package kr.kivilab.appbot.ui.recognizerdata

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest

/** Research prototype for app-private storage. No networking, live engine or automatic activation. */
internal class RecognizerDataStore(
    private val root: Path, private val trust: ManifestTrust,
    /** Installed loader owns schema/model-format validation; it must reject executable/dynamic content. */
    private val validate: (Kind, Path) -> Boolean,
    private val diskBudget: Long,
    private val reserveBytes: Long,
    private val crash: (String) -> Unit = {},
    private val validateBundle: (Manifest, Path) -> Boolean,
) : AutoCloseable {
    data class State(val active: Long = 0, val previous: Long = 0, val highest: Long = 0)
    enum class Mutation { REJECTED, COMMITTED, COMMITTED_DURABILITY_UNCONFIRMED, UNKNOWN;
        val confirmed get() = this == COMMITTED
    }
    class Lease internal constructor(val version: Long, private val entries: Map<Kind, Pair<Entry, Path>>,
        private val closeLease: () -> Unit) : AutoCloseable {
        private var closed = false
        @Synchronized fun file(kind: Kind): Path? { check(!closed); return entries[kind]?.second }
        @Synchronized fun descriptor(kind: Kind): Entry? { check(!closed); return entries[kind]?.first }
        @Synchronized override fun close() { if (!closed) { closed = true; closeLease() } }
    }
    private var leases = 0
    private val lockChannel: FileChannel
    private val storeLock: java.nio.channels.FileLock
    private var closed = false

    @Synchronized override fun close() {
        if (closed) return
        check(leases == 0)
        closed = true
        try { storeLock.release() } finally { lockChannel.close() }
    }
    private fun openCheck() { check(!closed) }

    init {
        // The app supplies a canonical existing private parent. Never create ancestors
        // before checking them; reject symlink or ambiguous path before any write.
        val parent = requireNotNull(root.parent)
        require(root.isAbsolute && root.normalize() == root && parent.toRealPath() == parent &&
            Files.isDirectory(parent, NOFOLLOW_LINKS) && diskBudget > 0 && reserveBytes >= 0)
        if (!Files.exists(root, NOFOLLOW_LINKS)) Files.createDirectory(root)
        require(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath() == root)
        // The parent entry must be durable before bootstrap. Repeat for an
        // interrupted empty-root creation; never initialize the marker first.
        if (!Files.exists(root.resolve(".initialized-v3"), NOFOLLOW_LINKS)) {
            crash("before_parent_fsync")
            forceDirectory(parent)
            crash("after_parent_fsync")
        }
        lockChannel = FileChannel.open(root.resolve(".store-lock"), CREATE, WRITE, NOFOLLOW_LINKS)
        storeLock = try { checkNotNull(lockChannel.tryLock()) }
            catch (failure: Throwable) {
                cleanupFailedConstruction(failure) { lockChannel.close() }
                throw failure
            }
        try {
            crash("after_store_lock_before_initialize")
            initializeOrRequireState()
        } catch (failure: Throwable) {
            // Cleanup for every failure, including fatal Error, without replacing
            // the original exception. No failure is accepted as success.
            cleanupFailedConstruction(failure) { storeLock.release() }
            cleanupFailedConstruction(failure) { lockChannel.close() }
            throw failure
        }
    }

    private inline fun cleanupFailedConstruction(failure: Throwable, cleanup: () -> Unit) {
        try { cleanup() } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        }
    }

    private fun initializeOrRequireState() {
        val marker = root.resolve(".initialized-v3")
        val bytes = "WKAPPBOT_RECOGNIZER_STORE_V3".toByteArray(Charsets.US_ASCII)
        if (Files.exists(marker, NOFOLLOW_LINKS)) {
            require(sameBytes(marker, bytes))
            readState() // missing/corrupt pointer never resets highest
            return
        }
        // Only a truly fresh directory may initialize. Interrupted bootstrap
        // deliberately fails closed; no automatic state reconstruction or rollback.
        require(Files.list(root).use { names -> names.allMatch { it.fileName.toString() == ".store-lock" } })
        writeForced(marker, bytes)
        forceDirectory(root)
        writeForced(root.resolve("active.bin"), stateBytes(State()))
        forceDirectory(root)
    }
    /** One store instance per app process, and no native reader before this lease. */
    @Synchronized fun acquire(): Lease {
        openCheck()
        val state = readState()
        val stored = if (state.active == 0L) null else verifyStored(state.active)
        val version = stored?.version ?: 0
        val files = stored?.entries?.associate { e -> e.kind to (e to directory(version).resolve(e.kind.filename)) }.orEmpty()
        leases++
        return Lease(version, files) { synchronized(this) { leases--; check(leases >= 0) } }
    }

    @Synchronized fun stage(request: Manifest, signed: ByteArray, open: (Kind) -> InputStream): Mutation =
        try {
            openCheck()
            val manifest = request.copy(entries = request.entries.toList())
            val signature = signed.copyOf()
            // Snapshot under the private store lock: no old or same-version replay.
            require(trust.verify(manifest, signature))
            val state = readState()
            require(manifest.version > state.highest)
            val target = directory(manifest.version)
            require(!Files.exists(target, NOFOLLOW_LINKS))
            val bytes = manifest.entries.sumOf { it.size }
            require(bytes + 8192 <= diskBudget - usedBytes() && bytes + 8192 <= Files.getFileStore(root).usableSpace - reserveBytes)
            val work = Files.createTempDirectory(root, ".stage-")
            var renameAttempted = false
            var durable = false
            try {
                manifest.entries.forEach { e ->
                    val p = work.resolve(e.kind.filename)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var count = 0L
                    open(e.kind).use { input ->
                        FileChannel.open(p, CREATE_NEW, WRITE).use { out ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                require(n > 0 && count <= e.size - n)
                                count += n
                                digest.update(buffer, 0, n)
                                val bb = ByteBuffer.wrap(buffer, 0, n)
                                while (bb.hasRemaining()) out.write(bb)
                            }
                            out.force(true)
                        }
                    }
                    require(count == e.size && digest.digest().joinToString("") { "%02x".format(it) } == e.sha256)
                    require(validate(e.kind, p))
                }
                require(validateBundle(manifest, work))
                writeForced(work.resolve("manifest.bin"), manifest.canonical())
                writeForced(work.resolve("manifest.sig"), signature)
                forceDirectory(work)
                crash("before_package_rename")
                renameAttempted = true
                Files.move(work, target, ATOMIC_MOVE)
                crash("after_package_rename_before_fsync")
                forceDirectory(root)
                durable = true
                crash("after_package_rename")
                Mutation.COMMITTED
            } catch (failure: Exception) {
                if (!expectedDataFailure(failure)) throw failure
                if (!renameAttempted) Mutation.REJECTED
                else if (expectedDataOrNull { verifyDirectory(manifest, signature) } == true)
                    if (durable) Mutation.COMMITTED else Mutation.COMMITTED_DURABILITY_UNCONFIRMED
                else Mutation.UNKNOWN
            } finally {
                // Cleanup failure cannot misreport a potentially committed rename.
                expectedDataOrNull { deleteStaging(work) }
            }
        } catch (failure: Exception) { if (!expectedDataFailure(failure)) throw failure; Mutation.REJECTED }

    /** Only explicit activation between capture sessions; reverify every byte and manifest. */
    @Synchronized fun activate(request: Manifest, signed: ByteArray): Mutation = try {
        openCheck()
        val manifest = request.copy(entries = request.entries.toList())
        val signature = signed.copyOf()
        require(leases == 0 && trust.verify(manifest, signature))
        val old = readState()
        require(manifest.version > old.highest && verifyDirectory(manifest, signature))
        commit(old, State(manifest.version, old.active, manifest.version))
    } catch (failure: Exception) { if (!expectedDataFailure(failure)) throw failure; Mutation.REJECTED }

    /** Only the immediately prior verified bundle or baked defaults; high water never decreases. */
    @Synchronized fun rollback(request: Manifest?, signed: ByteArray?): Mutation = try {
        openCheck()
        val previous = request?.copy(entries = request.entries.toList())
        val signature = signed?.copyOf()
        require(leases == 0)
        val old = readState()
        require(old.active != 0L)
        if (old.previous == 0L) require(previous == null && signature == null)
        else require(previous?.version == old.previous && signature != null &&
            trust.verify(previous, signature) && verifyDirectory(previous, signature))
        commit(old, State(old.previous, 0, old.highest))
    } catch (failure: Exception) { if (!expectedDataFailure(failure)) throw failure; Mutation.REJECTED }

    @Synchronized fun current(): State { openCheck(); return readState() }

    /** True when no engine holds a lease; a swap or rollback only happens in such an idle window. */
    @Synchronized fun idle(): Boolean { openCheck(); return leases == 0 }

    /** Roll back to the immediately prior verified bundle (or the baked default when none); high water never decreases. */
    @Synchronized fun rollbackPrevious(): Mutation = try {
        openCheck()
        require(leases == 0)
        val old = readState()
        require(old.active != 0L)
        if (old.previous != 0L) require(verifyStored(old.previous) != null)
        commit(old, State(old.previous, 0, old.highest))
    } catch (failure: Exception) { if (!expectedDataFailure(failure)) throw failure; Mutation.REJECTED }

    private fun verifyStored(version: Long): Manifest? = expectedDataOrNull {
        val p = directory(version)
        require(Files.isDirectory(p, NOFOLLOW_LINKS))
        fun readBounded(name: String, cap: Int): ByteArray {
            val f = p.resolve(name)
            require(Files.isRegularFile(f, NOFOLLOW_LINKS) && Files.size(f) in 1..cap.toLong())
            return Files.newInputStream(f, NOFOLLOW_LINKS).use { readBoundedBytes(it, cap) }
        }
        val m = Manifest.parse(readBounded("manifest.bin",4096))
        val sig = readBounded("manifest.sig",144)
        m.takeIf { it.version == version && trust.verify(it,sig) && verifyDirectory(it,sig) }
    }

    private fun verifyDirectory(manifest: Manifest, signature: ByteArray): Boolean {
        val p = directory(manifest.version)
        if (!Files.isDirectory(p, NOFOLLOW_LINKS)) return false
        val expected = manifest.entries.map { it.kind.filename }.toSet() + setOf("manifest.bin","manifest.sig")
        val names = Files.list(p).use { stream -> stream.map { it.fileName.toString() }.collect(java.util.stream.Collectors.toSet()) }
        if (names != expected) return false
        if (!sameBytes(p.resolve("manifest.bin"), manifest.canonical()) || !sameBytes(p.resolve("manifest.sig"), signature)) return false
        return manifest.entries.all { e ->
            val f = p.resolve(e.kind.filename)
            if (!Files.isRegularFile(f, NOFOLLOW_LINKS) || Files.size(f) != e.size) false
            else Files.newInputStream(f, NOFOLLOW_LINKS).use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(8192); var count = 0L
                while (true) {
                    val n = input.read(buffer); if (n < 0) break
                    if (n == 0 || count > e.size - n) return false
                    count += n; digest.update(buffer, 0, n)
                }
                count == e.size && digest.digest().joinToString("") { "%02x".format(it) } == e.sha256
            } && validate(e.kind, f)
        } && validateBundle(manifest, p)
    }

    private fun sameBytes(p: Path, b: ByteArray) = Files.isRegularFile(p, NOFOLLOW_LINKS) &&
        Files.size(p) == b.size.toLong() && Files.newInputStream(p, NOFOLLOW_LINKS).use { readBoundedBytes(it, b.size).contentEquals(b) }
    private fun directory(version: Long): Path { require(version > 0); return root.resolve("v$version") }
    private fun readState(): State {
        val p = root.resolve("active.bin")
        require(Files.isRegularFile(p, NOFOLLOW_LINKS) && Files.size(p) == STATE_BYTES.toLong())
        val bytes = Files.newInputStream(p, NOFOLLOW_LINKS).use { readBoundedBytes(it, STATE_BYTES) }
        require(bytes.size == STATE_BYTES)
        val payload = bytes.copyOfRange(0, STATE_PAYLOAD_BYTES)
        val expected = MessageDigest.getInstance("SHA-256").digest(payload)
        require(MessageDigest.isEqual(expected, bytes.copyOfRange(STATE_PAYLOAD_BYTES, STATE_BYTES)))
        val b = ByteBuffer.wrap(payload)
        val magic = ByteArray(STATE_MAGIC.size); b.get(magic)
        require(MessageDigest.isEqual(magic, STATE_MAGIC))
        val s = State(b.long,b.long,b.long)
        require(!b.hasRemaining())
        require(s.active >= 0 && s.previous >= 0 && s.highest >= maxOf(s.active,s.previous) &&
            (s.active != s.previous || s.active == 0L))
        return s
    }
    /** Integrity against accidental torn/zero-filled pointer writes; not a MAC,
     * and not a defense against hostile same-UID filesystem rewriting or app-data reset. */
    private fun stateBytes(s: State): ByteArray {
        val payload = ByteBuffer.allocate(STATE_PAYLOAD_BYTES).put(STATE_MAGIC)
            .putLong(s.active).putLong(s.previous).putLong(s.highest).array()
        return payload + MessageDigest.getInstance("SHA-256").digest(payload)
    }
    private companion object {
        val STATE_MAGIC = "WKRDST03".toByteArray(Charsets.US_ASCII)
        const val STATE_PAYLOAD_BYTES = 32
        const val STATE_BYTES = 64
    }
    private fun commit(old: State, next: State): Mutation {
        val p = Files.createTempFile(root, ".state-", ".part")
        var attempted = false
        var durable = false
        return try {
            writeForced(p, stateBytes(next), false)
            crash("before_state_rename")
            attempted = true
            Files.move(p, root.resolve("active.bin"), ATOMIC_MOVE, REPLACE_EXISTING)
            crash("after_state_rename_before_fsync")
            forceDirectory(root)
            durable = true
            crash("after_state_rename")
            Mutation.COMMITTED
        } catch (failure: Exception) {
            if (!expectedDataFailure(failure)) throw failure
            if (!attempted) Mutation.REJECTED
            else when (expectedDataOrNull { readState() }) {
                next -> if (durable) Mutation.COMMITTED else Mutation.COMMITTED_DURABILITY_UNCONFIRMED
                old -> Mutation.REJECTED
                else -> Mutation.UNKNOWN
            }
        } finally {
            expectedDataOrNull { Files.deleteIfExists(p) }
        }
    }

    /** Explicit idle cleanup. Protect active, previous and staged (>high-water).
     * Only exact authenticated obsolete versions are eligible; unknown/corrupt
     * directories stay untouched. Never recursively traverse arbitrary paths. */
    @Synchronized fun pruneObsolete(): Int {
        openCheck()
        check(leases == 0)
        val state = readState()
        var removed = 0
        val versions = Files.list(root).use { stream ->
            stream.map { it.fileName.toString() }.collect(java.util.stream.Collectors.toList())
        }.mapNotNull { name -> name.removePrefix("v").toLongOrNull()?.takeIf { it > 0 && name == "v$it" } }
        for (version in versions) {
            if (version > state.highest || version == state.active || version == state.previous) continue
            val manifest = verifyStored(version) ?: continue
            val folder = directory(version)
            try {
                for (name in manifest.entries.map { it.kind.filename } + listOf("manifest.bin","manifest.sig"))
                    Files.delete(folder.resolve(name))
                Files.delete(folder)
                forceDirectory(root)
                removed++
            } catch (interrupted: java.nio.channels.ClosedByInterruptException) { throw interrupted }
            catch (interrupted: java.nio.channels.FileLockInterruptionException) { throw interrupted }
            catch (interrupted: java.io.InterruptedIOException) { throw interrupted }
            catch (_: java.io.IOException) { /* retain any unknown remainder; do not retry/delete recursively */ }
        }
        return removed
    }
    private fun writeForced(p: Path, bytes: ByteArray, create: Boolean = true) {
        FileChannel.open(p, if (create) setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS) else setOf(WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)).use {
            val b = ByteBuffer.wrap(bytes); while (b.hasRemaining()) it.write(b); it.force(true)
        }
    }
    private fun forceDirectory(p: Path) { FileChannel.open(p, READ).use { it.force(true) } }
    private fun usedBytes(): Long = Files.walk(root).use { stream -> stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.mapToLong(Files::size).sum() }
    private fun deleteStaging(p: Path) {
        if (Files.isDirectory(p, NOFOLLOW_LINKS) && p.parent == root && p.fileName.toString().startsWith(".stage-"))
            Files.walk(p).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

/** Bounded read using APIs available on Android's java.io. No untrusted length allocation. */
internal fun readBoundedBytes(input: InputStream, cap: Int): ByteArray {
    require(cap in 1..8192)
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(minOf(1024, cap + 1))
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        require(n > 0 && out.size() <= cap - n)
        out.write(buf,0,n)
    }
}
