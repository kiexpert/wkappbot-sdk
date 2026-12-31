package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteDatabase
import java.security.MessageDigest

/** Explicit owner-approved I/O-worker migration; only exact prototype v1 is supported.
 * Fresh schema may initialize only the private unpublished temporary file. No export, raw PCM, or arbitrary SQL. Fail closed on schema drift. */
internal object Rank15LocalCandidateSchema {
    const val DB_NAME = "dictation-rank15-local-v1.db"
    private const val V1 = "fd1edb65cd667587420b94f48106741958e92de5d049cd039c8a6c39a4aee945"
    private const val V2 = "af58c328a2d990783b170b62ed5f1d66649ea107e929335dd8a1362d4d99fb7e"
    private const val COLS = "obs_id,label_cp,mode,rate_bucket,codes_hash,codes,source,confidence,obs_count,session_key,confirmed,created_at,updated_at"
    private val schema = """

CREATE TABLE local_rank15_observation_v2 (
 obs_id INTEGER PRIMARY KEY AUTOINCREMENT,
 label_cp INTEGER CHECK(label_cp IS NULL OR label_cp BETWEEN 44032 AND 55203),
 mode INTEGER CHECK(mode IS NULL OR mode IN(0,1)),
 rate_bucket TEXT CHECK(rate_bucket IS NULL OR rate_bucket IN('1','1.5','2','3','4')),
 codes_hash BLOB NOT NULL CHECK(length(codes_hash)=32),
 codes BLOB NOT NULL CHECK(length(codes) BETWEEN 2 AND 256 AND length(codes)%2=0),
 source TEXT NOT NULL DEFAULT 'local' CHECK(source='local'),
 confidence REAL CHECK(confidence IS NULL OR confidence BETWEEN 0 AND 1),
 obs_count INTEGER NOT NULL CHECK(obs_count>=1),
 session_key TEXT,
 confirmed INTEGER NOT NULL CHECK(confirmed IN(0,1)),
 created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL,
 evidence_kind TEXT NOT NULL CHECK(evidence_kind IN('LEGACY_LABELED','UNCLASSIFIED_CAPTURE','WEAK_VAD_CAPTURE','GAIN_RECOVERED_CAPTURE')),
 noise_condition TEXT NOT NULL CHECK(noise_condition IN('UNKNOWN','UNMEASURED')),
 evidence_key BLOB UNIQUE CHECK(evidence_key IS NULL OR length(evidence_key)=32),
 span_samples INTEGER CHECK(span_samples IS NULL OR span_samples BETWEEN 512 AND 288000),
 correct_hit_count INTEGER CHECK(correct_hit_count IS NULL OR correct_hit_count>=0),
 gain_db REAL CHECK(gain_db IS NULL OR gain_db BETWEEN 0 AND 24),
 CHECK((evidence_kind='LEGACY_LABELED' AND label_cp IS NOT NULL AND mode IS NOT NULL AND rate_bucket IS NOT NULL AND confidence IS NOT NULL AND evidence_key IS NULL AND gain_db IS NULL)
 OR (evidence_kind!='LEGACY_LABELED' AND label_cp IS NULL AND mode IS NULL AND rate_bucket IS NULL AND confidence IS NULL AND confirmed=0 AND obs_count=1 AND session_key IS NULL AND evidence_key IS NOT NULL AND span_samples IS NOT NULL AND correct_hit_count=0 AND gain_db IS NOT NULL AND ((evidence_kind='GAIN_RECOVERED_CAPTURE' AND gain_db>0) OR (evidence_kind!='GAIN_RECOVERED_CAPTURE' AND gain_db=0)))),
 UNIQUE(label_cp,mode,rate_bucket,codes_hash)
)
"""
    private val view = """
CREATE VIEW v_rank15_gallery_join AS
 SELECT source,label_cp,mode,rate_bucket,codes_hash,codes,1.0 AS confidence,1 AS obs_count,0 AS updated_at FROM public_rank15_gallery
 UNION ALL SELECT source,label_cp,mode,rate_bucket,codes_hash,codes,confidence,obs_count,updated_at
 FROM local_rank15_observation WHERE obs_count>=1 AND confirmed=1 AND evidence_kind='LEGACY_LABELED'
"""

    private val statsSchema = """
CREATE TABLE local_label_stats (
    label_cp          INTEGER NOT NULL CHECK(label_cp BETWEEN 44032 AND 55203),
    mode              INTEGER NOT NULL CHECK(mode IN (0, 1)),
    confirmed_count   INTEGER NOT NULL DEFAULT 0 CHECK(confirmed_count >= 0),
    seen_count        INTEGER NOT NULL DEFAULT 0 CHECK(seen_count >= 0),
    last_confirmed_at INTEGER,
    updated_at        INTEGER NOT NULL,
    PRIMARY KEY(label_cp, mode)
)
"""
    private val publicSchema = """
CREATE TABLE public_rank15_gallery (
    label_cp   INTEGER NOT NULL,
    mode       INTEGER NOT NULL CHECK(mode IN (0, 1)),
    rate_bucket TEXT   NOT NULL CHECK(rate_bucket IN ('1','1.5','2','3','4')),
    codes_hash BLOB    NOT NULL CHECK(length(codes_hash) = 32),
    codes      BLOB    NOT NULL,
    source     TEXT    NOT NULL DEFAULT 'public' CHECK(source = 'public'),
    PRIMARY KEY(label_cp, mode, rate_bucket, codes_hash)
)
"""
    private fun fingerprint(db: SQLiteDatabase): String {
        val lines = ArrayList<String>()
        db.rawQuery("SELECT type,name,coalesce(sql,'') FROM sqlite_master ORDER BY type,name", null).use { c ->
            while (c.moveToNext()) {
                val type = c.getString(0)
                val name = c.getString(1)
                val sql = c.getString(2).replace(Regex("\\s+"), " ").trim()
                // Android locale bookkeeping is not the observation schema. Reject altered forms.
                if (type == "table" && name == "android_metadata" &&
                    sql == "CREATE TABLE android_metadata (locale TEXT)") continue
                lines.add("$type\t$name\t$sql")
            }
        }
        return MessageDigest.getInstance("SHA-256").digest(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun count(db: SQLiteDatabase, sql: String): Long =
        db.rawQuery(sql, null).use { c -> check(c.moveToFirst()); c.getLong(0) }
    fun ready(db: SQLiteDatabase): Boolean = db.version == 2 && fingerprint(db) == V2

    /** Initialize only a new private temporary file, never the published filename. */
    fun initializeFresh(db: SQLiteDatabase, allowed: () -> Boolean): Boolean =
        initializeFresh(db, allowed) {}

    fun initializeFresh(db: SQLiteDatabase, allowed: () -> Boolean,
                        observe: (Rank15LocalCandidateBootstrap.Stage) -> Unit): Boolean {
        if (!allowed()) return false
        db.beginTransaction()
        try {
            observe(Rank15LocalCandidateBootstrap.Stage.FRESH_PRECHECK)
            if (db.version != 0 || count(db, "SELECT count(*) FROM sqlite_master") != 0L || !allowed()) return false
            observe(Rank15LocalCandidateBootstrap.Stage.FRESH_DDL)
            db.execSQL(schema)
            db.execSQL("ALTER TABLE local_rank15_observation_v2 RENAME TO local_rank15_observation")
            db.execSQL("CREATE INDEX idx_local_rank15_obs_lookup ON local_rank15_observation(mode,label_cp,rate_bucket)")
            db.execSQL(statsSchema)
            db.execSQL(publicSchema)
            db.execSQL(view)
            db.version = 2
            observe(Rank15LocalCandidateBootstrap.Stage.FRESH_VERIFY)
            if (!ready(db) || !allowed()) return false
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    fun migrateExisting(db: SQLiteDatabase, allowed: () -> Boolean): Boolean {
        if (!allowed()) return false
        db.beginTransactionNonExclusive()
        try {
            if (!allowed()) return false
            if (ready(db)) { db.setTransactionSuccessful(); return true }
            if (db.version != 1 || fingerprint(db) != V1) return false
            val oldSeq = count(db, "SELECT COALESCE(MAX(seq),0) FROM sqlite_sequence WHERE name='local_rank15_observation'")
            db.execSQL(schema)
            db.execSQL("INSERT INTO local_rank15_observation_v2($COLS,evidence_kind,noise_condition) SELECT $COLS,'LEGACY_LABELED','UNMEASURED' FROM local_rank15_observation")
            if (count(db, "SELECT count(*) FROM (SELECT $COLS FROM local_rank15_observation EXCEPT SELECT $COLS FROM local_rank15_observation_v2)") != 0L ||
                count(db, "SELECT count(*) FROM (SELECT $COLS FROM local_rank15_observation_v2 EXCEPT SELECT $COLS FROM local_rank15_observation)") != 0L ||
                !allowed()) return false
            db.execSQL("DROP VIEW v_rank15_gallery_join")
            db.execSQL("DROP TABLE local_rank15_observation")
            db.execSQL("ALTER TABLE local_rank15_observation_v2 RENAME TO local_rank15_observation")
            db.execSQL("UPDATE sqlite_sequence SET seq=max(seq,?) WHERE name='local_rank15_observation'", arrayOf(oldSeq))
            db.execSQL("INSERT INTO sqlite_sequence(name,seq) SELECT 'local_rank15_observation',? WHERE NOT EXISTS(SELECT 1 FROM sqlite_sequence WHERE name='local_rank15_observation')", arrayOf(oldSeq))
            db.execSQL("CREATE INDEX idx_local_rank15_obs_lookup ON local_rank15_observation(mode,label_cp,rate_bucket)")
            db.execSQL(view)
            db.version = 2
            if (!ready(db) || !allowed()) return false
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }
}

