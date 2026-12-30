package kr.kivilab.appbot.ui

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Independent, local-only observation writer, off the capture/UI thread. No current live caller.
 * Missing DB can be initialized only during explicit authorized local capture; no overwrite. Migration is separately authorized.
 * Queue pressure is counted; no automatic recognition, labels, or correctness. */
internal class Rank15LocalCandidateWriter(
    context: Context,
    private val migrationAuthorized: () -> Boolean,
    private val captureAuthorized: () -> Boolean,
    private val bootstrapAuthorized: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    enum class Kind { UNCLASSIFIED_CAPTURE, WEAK_VAD_CAPTURE, GAIN_RECOVERED_CAPTURE }
    enum class State { PREPARING, READY, MISSING, SCHEMA_REFUSED, CLOSED, ERROR }
    private class Route(val generation: Long, val authorized: () -> Boolean)
    private data class Record(val route: Route, val ordinal: Long, val bytes: ByteArray,
        val spanSamples: Int, val kind: Kind, val gainDb: Double, val time: Long)
    data class Counts(val observed: Long, val duplicates: Long, val refused: Long, val dropped: Long)
    private val app = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val active = AtomicReference<Route?>()
    private var greatestGeneration = -1L
    private val state = AtomicReference(State.PREPARING)
    private val queue = ArrayBlockingQueue<Record>(16)
    private val observed = AtomicLong()
    private val duplicates = AtomicLong()
    private val refused = AtomicLong()
    private val dropped = AtomicLong()
    private val seed = AtomicReference<ByteArray?>()
    private val worker = Thread(::loop, "rank15-local-observation").apply { isDaemon = true; start() }
    fun state(): State = state.get()
    fun counts() = Counts(observed.get(), duplicates.get(), refused.get(), dropped.get())
    private fun allowed(check: () -> Boolean): Boolean {
        if (closed.get()) return false
        return try { check() } catch (_: SecurityException) { false }
    }
    private fun current(route: Route) = active.get() === route && allowed(captureAuthorized) && allowed(route.authorized)

    /** Route activation is a capture-owner control-worker call, not AudioRecord callback.
     * The caller must bind authorized to the exact session+route lifecycle. */
    @Synchronized fun beginRoute(generation: Long, authorized: () -> Boolean): Boolean {
        val before = state.get()
        if (generation < 0 || generation <= greatestGeneration ||
            (before != State.PREPARING && before != State.READY) ||
            !allowed(captureAuthorized) || !allowed(authorized)) return false
        // Register the opaque route while I/O setup runs; no disk or entropy on the producer.
        val next = Route(generation, authorized)
        greatestGeneration = generation
        active.set(next)
        val now = state.get()
        if (closed.get() || (now != State.PREPARING && now != State.READY)) {
            active.compareAndSet(next, null); return false
        }
        return true
    }

    /** Nonblocking invalidation; an already admitted transaction may settle, but no new work
     * may enter after the final authorizing check. The route nonce is never stored or exported. */
    fun endRoute(generation: Long) {
        val route = active.get() ?: return
        if (route.generation == generation) active.compareAndSet(route, null)
    }

    /** Input only a genuine bounded measured Rank15 span, never a display glyph or guessed label. */
    fun offer(routeGeneration: Long, spanOrdinal: Long, codes: IntArray, spanSamples: Int,
        gainDb: Double, weakVadEvidence: Boolean = false): Boolean {
        val route = active.get()
        val currentState = state.get()
        if (route == null || route.generation != routeGeneration ||
            (currentState != State.PREPARING && currentState != State.READY) ||
            !current(route) || spanOrdinal < 0 || spanSamples !in 512..288_000 ||
            !gainDb.isFinite() || gainDb !in 0.0..24.0 || (gainDb > 0.0 && weakVadEvidence) ||
            codes.size !in 1..128 || codes.any { !validCode(it) }) {
            refused.incrementAndGet(); return false
        }
        val stamp = clock()
        if (stamp < 0) { refused.incrementAndGet(); return false }
        val b = ByteBuffer.allocate(codes.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        codes.forEach { b.putShort(it.toShort()) }
        val kind = when {
            gainDb > 0.0 -> Kind.GAIN_RECOVERED_CAPTURE
            weakVadEvidence -> Kind.WEAK_VAD_CAPTURE
            else -> Kind.UNCLASSIFIED_CAPTURE
        }
        val record = Record(route, spanOrdinal, b.array(), spanSamples, kind, gainDb, stamp)
        if (!current(route) || !queue.offer(record)) {
            record.bytes.fill(0); dropped.incrementAndGet(); return false
        }
        // Close or route replacement may race with queue insertion. If still queued, reclaim;
        // otherwise the worker owns the bytes and will reject/wipe on its next current check.
        if (!current(route)) {
            if (queue.remove(record)) { record.bytes.fill(0); dropped.incrementAndGet() }
            return false
        }
        return true
    }

    private fun loop() {
        var db: SQLiteDatabase? = null
        try {
            val dir = app.noBackupFilesDir.canonicalFile
            val file = File(dir, Rank15LocalCandidateSchema.DB_NAME)
            if (!file.isFile) {
                // Do not create before a real current route; capture producer is never blocked.
                while (!closed.get() && allowed(bootstrapAuthorized) && !file.isFile) {
                    val route = active.get()
                    if (route == null || !current(route)) { Thread.sleep(50); continue }
                    val result = Rank15LocalCandidateBootstrap.ensure(file) {
                        current(route) && allowed(bootstrapAuthorized)
                    }
                    when (result) {
                        Rank15LocalCandidateBootstrap.Outcome.CREATED, Rank15LocalCandidateBootstrap.Outcome.EXISTS -> {
                            if (!file.isFile || file.canonicalFile != file) {
                                state.set(State.SCHEMA_REFUSED); return
                            }
                            break
                        }
                        Rank15LocalCandidateBootstrap.Outcome.REVOKED -> {
                            if (closed.get() || !allowed(bootstrapAuthorized)) return
                        }
                        Rank15LocalCandidateBootstrap.Outcome.UNAVAILABLE -> { state.set(State.ERROR); return }
                    }
                }
                if (!file.isFile) { if (!closed.get()) state.set(State.MISSING); return }
            }
            if (file.canonicalFile != file || !allowed(captureAuthorized)) { state.set(State.SCHEMA_REFUSED); return }
            db = SQLiteDatabase.openDatabase(file.path, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            if (!Rank15LocalCandidateSchema.ready(db)) {
                if (db.version != 1) { state.set(State.SCHEMA_REFUSED); return }
                // The existing DB may have a signed v1-only join. Require current real route
                // and hold a verified compatible2 policy lease (or prove no APK trust key).
                var route = active.get()
                while (!closed.get() && allowed(migrationAuthorized) &&
                    (route == null || !current(route))) {
                    Thread.sleep(50)
                    route = active.get()
                }
                val ownerRoute = route
                if (ownerRoute == null || !current(ownerRoute) || !allowed(migrationAuthorized)) return
                val authorizedMigration = { current(ownerRoute) && allowed(migrationAuthorized) }
                if (!Rank15LocalMigrationPolicy.withPermission(app, authorizedMigration) { commitAllowed ->
                        Rank15LocalCandidateSchema.migrateExisting(db, commitAllowed)
                    }) {
                    state.set(State.SCHEMA_REFUSED); return
                }
            }
            if (closed.get() || !allowed(captureAuthorized)) return
            seed.set(ByteArray(32).also(SecureRandom()::nextBytes))
            state.set(State.READY)
            if (closed.get()) return
            while (!closed.get()) {
                val record = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                try {
                    if (!current(record.route)) { refused.incrementAndGet(); continue }
                    when (append(db, record)) {
                        1 -> observed.incrementAndGet()
                        0 -> duplicates.incrementAndGet()
                        -2 -> dropped.incrementAndGet()
                        else -> refused.incrementAndGet()
                    }
                } finally { record.bytes.fill(0) }
            }
        } catch (_: java.io.IOException) { if (!closed.get()) state.set(State.ERROR) }
        catch (_: RuntimeException) { if (!closed.get()) state.set(State.ERROR) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        finally {
            active.set(null)
            seed.set(null)
            while (true) { val abandoned = queue.poll() ?: break; abandoned.bytes.fill(0); dropped.incrementAndGet() }
            try { db?.close() } finally { if (closed.get()) state.set(State.CLOSED) }
        }
    }

    /** Retry only failure to acquire the transaction, before any SQL body.
     * A commit/rollback error is never retried on this connection: Android's
     * logical inTransaction flag can already be false after a native end error. */
    private fun beginWithRetry(db: SQLiteDatabase, r: Record): Int {
        repeat(3) { attempt ->
            if (!current(r.route)) return -1
            try {
                db.beginTransactionNonExclusive()
                return 0
            } catch (locked: SQLiteDatabaseLockedException) {
                if (db.inTransaction()) throw locked
                if (!current(r.route)) return -1
                if (attempt == 2) return -2
                Thread.sleep(20L * (attempt + 1))
            }
        }
        return -2
    }

    private fun append(db: SQLiteDatabase, r: Record): Int {
        val partition = seed.get() ?: return -1
        val codeHash = sha(r.bytes)
        val keyDigest = MessageDigest.getInstance("SHA-256").apply {
            update("local-rank15-v2-event\u0000".toByteArray(Charsets.UTF_8))
            update(partition)
            update(ByteBuffer.allocate(16).putLong(r.route.generation).putLong(r.ordinal).array())
        }.digest()
        // SQL literal derived only from a fixed-length SHA-256, not user-provided SQL/text.
        val keyHex = keyDigest.joinToString("") { "%02x".format(it.toInt() and 255) }
        var begun = false
        try {
            val start = beginWithRetry(db, r)
            if (start != 0) return start
            begun = true
            if (!current(r.route)) return -1
            val prior = db.rawQuery("SELECT codes_hash,codes,evidence_kind,span_samples,gain_db FROM local_rank15_observation WHERE evidence_key=X'$keyHex'", null).use { c ->
                if (!c.moveToFirst()) null else MessageDigest.isEqual(c.getBlob(0),codeHash) &&
                    MessageDigest.isEqual(c.getBlob(1),r.bytes) && c.getString(2)==r.kind.name &&
                    c.getInt(3)==r.spanSamples && c.getDouble(4)==r.gainDb && !c.moveToNext()
            }
            if (prior != null) return if (prior) 0 else -1
            db.compileStatement("""INSERT INTO local_rank15_observation
                (codes_hash,codes,source,obs_count,confirmed,created_at,updated_at,evidence_kind,
                 noise_condition,evidence_key,span_samples,correct_hit_count,gain_db)
                VALUES(?,?,'local',1,0,?,?,?,'UNKNOWN',?,?,0,?)""").use { q ->
                q.bindBlob(1,codeHash); q.bindBlob(2,r.bytes); q.bindLong(3,r.time); q.bindLong(4,r.time)
                q.bindString(5,r.kind.name); q.bindBlob(6,keyDigest); q.bindLong(7,r.spanSamples.toLong())
                q.bindDouble(8,r.gainDb)
                if (q.executeInsert() < 0) return -1
            }
            // This is the commit admission cut: once admitted, a tiny in-flight SQLite transaction
            // may settle after nonblocking route revocation (same semantics as final archive).
            if (!current(r.route)) return -1
            db.setTransactionSuccessful()
            return 1
        } finally {
            try { if (begun) db.endTransaction() }
            finally { codeHash.fill(0); keyDigest.fill(0) }
        }
    }

    override fun close() {
        closed.set(true); active.set(null); state.set(State.CLOSED)
        // A blocked database call must not block microphone Stop or UI. Worker owns connection close.
    }
    companion object {
        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        internal fun validCode(value: Int): Boolean {
            if (value !in 0..32767) return false
            var seen = 0
            for (shift in 0..12 step 3) {
                val mask = 1 shl ((value shr shift) and 7)
                if (seen and mask != 0) return false
                seen = seen or mask
            }
            return true
        }
    }
}
