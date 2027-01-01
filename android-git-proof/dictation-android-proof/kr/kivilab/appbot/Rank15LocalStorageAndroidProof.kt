package kr.kivilab.appbot

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.SystemClock
import kr.kivilab.appbot.ui.Rank15LocalCandidateBootstrap
import kr.kivilab.appbot.ui.Rank15LocalCandidateSchema
import kr.kivilab.appbot.ui.Rank15LocalCandidateWriter
import kr.kivilab.appbot.ui.Rank15LocalExport
import kr.kivilab.appbot.ui.Rank15LocalMigrationPolicy
import kr.kivilab.appbot.ui.Rank15EnginePolicy
import kr.kivilab.appbot.ui.recognizerdata.RecognizerDataTrustRoot
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Existing debug archive-only emulator proof. All SQLite rows are disposable synthetic fixtures.
 * The real owner DB path, microphone permission, network, key provisioning and capture are untouched. */
internal object Rank15LocalStorageAndroidProof {
    private const val code = 18056 // five distinct 3-bit band indices; synthetic test only
    private val bytes = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(code.toShort()).array()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun run(app: Context) {
        check(app.packageName == "kr.kivilab.appbot.debug")
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(Build.HARDWARE in listOf("goldfish","ranchu"))
        check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
        val parent = app.noBackupFilesDir.canonicalFile
        val actual = File(parent, Rank15LocalCandidateSchema.DB_NAME)
        // Never touch any pre-existing owner data, even in a mistakenly reused emulator.
        check(!actual.exists() && actual.canonicalFile == actual)
        val root = File.createTempFile("rank15-local-proof-", ".tmp", parent)
        check(root.delete() && root.mkdir() && root.canonicalFile.parentFile == parent)
        try {
            proveBootstrap(File(root,"bootstrap").also { check(it.mkdir()) })
            proveMigration(File(root,"migration.sqlite"))
            proveWriter(app, File(root,"writer").also { check(it.mkdir()) })
            check(!actual.exists())
            check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            println("PASS: actual Android SQLite Rank15 private bootstrap, v1 policy preservation, route rollback, unknown capture writer; no real owner DB or microphone")
        } finally {
            check(root.deleteRecursively())
        }
    }

    private fun proveBootstrap(dir: File) {
        val f = File(dir, Rank15LocalCandidateSchema.DB_NAME)
        check(Rank15LocalCandidateBootstrap.ensure(f){false} == Rank15LocalCandidateBootstrap.Outcome.REVOKED)
        check(!f.exists())
        var stage = Rank15LocalCandidateBootstrap.Stage.VALIDATE_PARENT
        val outcome = Rank15LocalCandidateBootstrap.ensure(f, { stage = it }) { true }
        check(outcome == Rank15LocalCandidateBootstrap.Outcome.CREATED) {
            "bootstrap outcome=$outcome stage=$stage published=${f.exists()}"
        }
        val before = f.readBytes()
        check(Rank15LocalCandidateBootstrap.ensure(f){true} == Rank15LocalCandidateBootstrap.Outcome.EXISTS)
        check(before.contentEquals(f.readBytes()))
        // Force a competing destination after the initial path check, before native publication.
        val race = File(dir, "race").also { check(it.mkdir()) }
        val existing = File(race, Rank15LocalCandidateSchema.DB_NAME)
        val sentinel = byteArrayOf(19, 23, 31)
        val lostRace = Rank15LocalCandidateBootstrap.ensure(existing, { s ->
            if (s == Rank15LocalCandidateBootstrap.Stage.RENAME_DESTINATION) {
                check(existing.createNewFile())
                existing.writeBytes(sentinel)
            }
        }) { true }
        check(lostRace == Rank15LocalCandidateBootstrap.Outcome.EXISTS && existing.readBytes().contentEquals(sentinel)) {
            "atomic no-replace race failed: outcome=$lostRace"
        }
        val danglingDir = File(dir, "dangling").also { check(it.mkdir()) }
        val dangling = File(danglingDir, Rank15LocalCandidateSchema.DB_NAME)
        val danglingTarget = File(danglingDir, "missing-target")
        val refusedDangling = Rank15LocalCandidateBootstrap.ensure(dangling, { stage ->
            if (stage == Rank15LocalCandidateBootstrap.Stage.RENAME_DESTINATION) {
                android.system.Os.symlink(danglingTarget.path, dangling.path)
            }
        }) { true }
        check(refusedDangling == Rank15LocalCandidateBootstrap.Outcome.EXISTS &&
            android.system.OsConstants.S_ISLNK(android.system.Os.lstat(dangling.path).st_mode) &&
            !danglingTarget.exists()) { "atomic no-replace dangling race failed: outcome=$refusedDangling" }
        check(dangling.delete())
        open(f, true).use { db ->
            check(Rank15LocalCandidateSchema.ready(db))
            check(count(db,"SELECT count(*) FROM local_rank15_observation")==0)
        }
    }

    private fun policy(max: Int): Rank15EnginePolicy = requireNotNull(Rank15EnginePolicy.parse(
        """{"schema":"WK15ENGINE1","policyVersion":1,"modeSplit":true,"maxLabels":897,
        "coarse":{"bits":32,"topK":96,"cap":192},
        "fine":{"resample":48,"feature":"band_rank_cmvn","distance":"l2","band":8,"slope":"none"},
        "aggregate":{"softminTau":32},"equivalenceClasses":[[634,635]],
        "localJoin":{"enabled":true,"personalWeight":1.0,"publicFallback":true,"minObservations":1},
        "localDbSchemaMin":1,"localDbSchemaMax":$max,
        "smoke":{"sequence":[1260,1260,1372,1372,1372,1260,1253,1305,675,4378,4381,797,797,797,797,741,797,797,797,797,797,797,797,797,741,741],"expect":"나"}}""".toByteArray()))

    private fun proveMigration(file: File) {
        check(file.createNewFile())
        open(file, false).use { db ->
            v1Ddl.forEach { db.execSQL(it) }
            db.version = 1
            db.execSQL("INSERT INTO local_rank15_observation(label_cp,mode,rate_bucket,codes_hash,codes,source,confidence,obs_count,confirmed,created_at,updated_at) VALUES(44032,0,'1',?,?,'local',.8,7,1,10,20)", arrayOf(hash,bytes))
            val key = RecognizerDataTrustRoot.APK_ASSET
            fun attempt(max: Int, allowed: () -> Boolean): Boolean =
                Rank15LocalMigrationPolicy.gate(arrayOf(key), allowed,
                    { work -> work(policy(max).compatibleWithLocalDb(2)) },
                    { commit -> Rank15LocalCandidateSchema.migrateExisting(db,commit) })
            check(!attempt(1){true} && db.version==1)
            // Revocation at actual final version2 check causes transaction rollback to v1.
            check(!attempt(2){db.version==1} && db.version==1)
            check(count(db,"SELECT count(*) FROM local_rank15_observation WHERE confirmed=1 AND obs_count=7")==1)
            check(attempt(2){true} && Rank15LocalCandidateSchema.ready(db))
            check(count(db,"SELECT count(*) FROM local_rank15_observation WHERE confirmed=1 AND evidence_kind='LEGACY_LABELED' AND obs_count=7")==1)
            db.rawQuery("SELECT codes,codes_hash FROM local_rank15_observation",null).use { c ->
                check(c.moveToFirst() && c.getBlob(0).contentEquals(bytes) && c.getBlob(1).contentEquals(hash) && !c.moveToNext())
            }
        }
    }

    private fun proveWriter(app: Context, dir: File) {
        val fixture = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = dir
        }
        val board = Rank15LocalCandidateWriter(fixture, { true }, { true }, bootstrapAuthorized = { true })
        try {
            check(board.beginRoute(1){true})
            check(board.offer(1,0,intArrayOf(code),1600,0.0))
            waitFor { board.state() == Rank15LocalCandidateWriter.State.READY && board.counts().observed == 1L }
            check(board.offer(1,0,intArrayOf(code),1600,0.0))
            check(board.offer(1,1,intArrayOf(code),1600,12.0))
            waitFor { board.counts().observed == 2L && board.counts().duplicates == 1L }
            board.endRoute(1)
            check(!board.offer(1,2,intArrayOf(code),1600,0.0))
            check(!board.beginRoute(1){true})
            val f = File(dir,Rank15LocalCandidateSchema.DB_NAME)
            open(f, true).use { db ->
                check(Rank15LocalCandidateSchema.ready(db))
                check(count(db,"SELECT count(*) FROM local_rank15_observation WHERE confirmed=0 AND label_cp IS NULL AND mode IS NULL AND rate_bucket IS NULL AND correct_hit_count=0 AND obs_count=1")==2)
                check(count(db,"SELECT count(*) FROM local_rank15_observation WHERE evidence_kind='GAIN_RECOVERED_CAPTURE' AND gain_db=12")==1)
                check(count(db,"SELECT count(*) FROM v_rank15_gallery_join")==0)
                check(count(db,"SELECT count(*) FROM local_rank15_observation WHERE length(codes)=2 AND length(codes_hash)=32")==2)
            }
            proveExport(dir, f) // the writer still holds its own connection
        } finally {
            board.close()
            // Worker polls in 250ms; let the disposable connection close before cleanup.
            SystemClock.sleep(500)
        }
    }

    /** The owner's export on real SQLite: one committed state, the source byte for byte as before, no private copy left. */
    private fun proveExport(dir: File, source: File) {
        val export = Rank15LocalExport(dir, Rank15LocalExport.Companion::sqliteCount, Rank15LocalExport.Companion::sqliteSnapshot)
        fun clean() = check(dir.list().orEmpty().none { it.startsWith(Rank15LocalExport.STAGE) })
        val before = source.readBytes()
        val picked = File(dir, "picked.db")
        check(export.rows() == 2L)
        open(source, false).use { writer ->
            writer.beginTransactionNonExclusive()
            try {
                writer.execSQL("DELETE FROM local_rank15_observation") // never committed, so the copy must not see it
                check(export.save(picked) { it.outputStream() } == Rank15LocalExport.Result.Saved(2))
            } finally { writer.endTransaction() }
        }
        clean()
        check(before.contentEquals(source.readBytes()))
        open(picked, true).use { db ->
            check(Rank15LocalCandidateSchema.ready(db))
            check(count(db,"SELECT count(*) FROM local_rank15_observation")==2)
        }
        check(export.save(picked) { throw java.io.IOException() } ==
            Rank15LocalExport.Result.Failed(Rank15LocalExport.Problem.WRITE_FAILED))
        clean()
        // A damaged file is refused and kept: Android's default handler would delete it.
        val broken = File(dir, "broken").also { check(it.mkdir()) }
        val damaged = File(broken, Rank15LocalCandidateSchema.DB_NAME).also { it.writeBytes(ByteArray(8192) { 7 }) }
        val refused = Rank15LocalExport(broken, Rank15LocalExport.Companion::sqliteCount, Rank15LocalExport.Companion::sqliteSnapshot)
        check(refused.save(picked) { it.outputStream() } ==
            Rank15LocalExport.Result.Failed(Rank15LocalExport.Problem.COPY_FAILED))
        check(damaged.length() == 8192L)
        println("PASS: owner export copies one committed state on Android SQLite, keeps the source, leaves no private copy")
    }

    private fun open(f: File, readOnly: Boolean) = SQLiteDatabase.openDatabase(f.path,null,
        (if(readOnly) SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE) or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    private fun count(db: SQLiteDatabase, sql: String): Int = db.rawQuery(sql,null).use{c->check(c.moveToFirst());c.getInt(0)}
    private fun waitFor(test: () -> Boolean) {
        val until=SystemClock.elapsedRealtime()+10_000
        while(SystemClock.elapsedRealtime()<until){if(test())return;SystemClock.sleep(20)}
        error("local Rank15 storage proof timed out")
    }
    private val v1Ddl = listOf(
        """CREATE TABLE local_rank15_observation (
    obs_id        INTEGER PRIMARY KEY AUTOINCREMENT,
    label_cp      INTEGER NOT NULL CHECK(label_cp BETWEEN 44032 AND 55203), -- Hangul syllable codepoint (join key)
    mode          INTEGER NOT NULL CHECK(mode IN (0, 1)),                    -- 0 normal / 1 whisper (never cross-mode)
    rate_bucket   TEXT    NOT NULL CHECK(rate_bucket IN ('1','1.5','2','3','4')),
    codes_hash    BLOB    NOT NULL CHECK(length(codes_hash) = 32),            -- sha256 of canonical u16le codes
    codes         BLOB    NOT NULL CHECK(length(codes) BETWEEN 2 AND 256 AND length(codes) % 2 = 0),
    source        TEXT    NOT NULL DEFAULT 'local' CHECK(source = 'local'),
    confidence    REAL    NOT NULL DEFAULT 1.0 CHECK(confidence BETWEEN 0.0 AND 1.0),
    obs_count     INTEGER NOT NULL DEFAULT 1 CHECK(obs_count >= 1),
    session_key   TEXT,                                                       -- opaque local transcript session ref (nullable)
    confirmed     INTEGER NOT NULL DEFAULT 0 CHECK(confirmed IN (0, 1)),     -- owner confirmed/corrected this pick
    created_at    INTEGER NOT NULL,                                           -- epoch ms
    updated_at    INTEGER NOT NULL,                                           -- epoch ms
    UNIQUE(label_cp, mode, rate_bucket, codes_hash)
)""",
        """CREATE INDEX idx_local_rank15_obs_lookup
    ON local_rank15_observation(mode, label_cp, rate_bucket)""",
        """CREATE TABLE local_label_stats (
    label_cp          INTEGER NOT NULL CHECK(label_cp BETWEEN 44032 AND 55203),
    mode              INTEGER NOT NULL CHECK(mode IN (0, 1)),
    confirmed_count   INTEGER NOT NULL DEFAULT 0 CHECK(confirmed_count >= 0),
    seen_count        INTEGER NOT NULL DEFAULT 0 CHECK(seen_count >= 0),
    last_confirmed_at INTEGER,
    updated_at        INTEGER NOT NULL,
    PRIMARY KEY(label_cp, mode)
)""",
        """CREATE TABLE public_rank15_gallery (
    label_cp   INTEGER NOT NULL,
    mode       INTEGER NOT NULL CHECK(mode IN (0, 1)),
    rate_bucket TEXT   NOT NULL CHECK(rate_bucket IN ('1','1.5','2','3','4')),
    codes_hash BLOB    NOT NULL CHECK(length(codes_hash) = 32),
    codes      BLOB    NOT NULL,
    source     TEXT    NOT NULL DEFAULT 'public' CHECK(source = 'public'),
    PRIMARY KEY(label_cp, mode, rate_bucket, codes_hash)
)""",
        """CREATE VIEW v_rank15_gallery_join AS
    SELECT source, label_cp, mode, rate_bucket, codes_hash, codes,
           1.0 AS confidence, 1 AS obs_count, 0 AS updated_at
      FROM public_rank15_gallery
    UNION ALL
    SELECT source, label_cp, mode, rate_bucket, codes_hash, codes,
           confidence, obs_count, updated_at
      FROM local_rank15_observation
     WHERE obs_count >= 1"""
    )
}
