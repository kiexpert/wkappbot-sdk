package kr.kivilab.appbot.ui

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest

/** Reads the round-4 v1 local observation schema only, from app-private no-backup storage.
 * Selects at most 20 highest-confidence confirmed templates per label/mode/rate, without
 * deleting or pruning any stored row. The signed minimum still applies to actual validated
 * distinct templates: a minimum greater than 20 cannot activate this bounded join.
 * An invalid selected row fails closed rather than being silently counted as evidence.
 * Never creates, migrates, deletes, snapshots, uploads or logs rows. Open and query on I/O worker. */
internal class Rank15LocalDb private constructor(private val db: SQLiteDatabase,
    private val mode: Int, private val rateBucket: String, private val schemaVersion: Int) :
    Rank15LocalJoin.Observations, AutoCloseable {
    override fun forLabel(labelCp: Int): List<Rank15LocalJoin.Observation>? {
        if (labelCp !in 44032..55203) return null
        return try {
            val rows = ArrayList<Rank15LocalJoin.Observation>()
            db.rawQuery(
                """SELECT CASE WHEN length(codes) BETWEEN 2 AND 256 THEN codes END,
                   CASE WHEN length(codes_hash)=32 THEN codes_hash END,confidence FROM local_rank15_observation
                   WHERE mode=? AND label_cp=? AND rate_bucket=? AND source='local'
                   AND confirmed=1 AND obs_count>=1 ${if (schemaVersion == 2) "AND evidence_kind='LEGACY_LABELED'" else ""}
                   ORDER BY confidence DESC, obs_count DESC, updated_at DESC, codes_hash ASC LIMIT 20""",
                arrayOf(mode.toString(), labelCp.toString(), rateBucket)).use { c ->
                while (c.moveToNext()) {
                    if (rows.size == 20) return null
                    if (c.isNull(0) || c.isNull(1) || c.isNull(2)) return null
                    val bytes = c.getBlob(0)
                    val hash = c.getBlob(1)
                    val confidence = c.getDouble(2)
                    if (bytes.size !in 2..256 || bytes.size % 2 != 0 || hash.size != 32 ||
                        !MessageDigest.isEqual(hash, MessageDigest.getInstance("SHA-256").digest(bytes)) ||
                        confidence !in 0.0..1.0) return null
                    val codes = IntArray(bytes.size / 2) { i ->
                        (bytes[2*i].toInt() and 255) or ((bytes[2*i+1].toInt() and 255) shl 8)
                    }
                    rows.add(Rank15LocalJoin.Observation(labelCp, mode, codes, confidence))
                }
            }
            rows
        } catch (_: RuntimeException) { null }
    }
    override fun close() = db.close()
    companion object {
        private const val DB_NAME = Rank15LocalCandidateSchema.DB_NAME
        fun open(context: Context, policy: Rank15EnginePolicy, mode: Int, rateBucket: String): Rank15LocalDb? {
            if (!policy.localJoinEnabled || !policy.modeSplit || mode !in 0..1 ||
                rateBucket !in setOf("1","1.5","2","3","4")) return null
            var db: SQLiteDatabase? = null
            try {
                val file = File(context.noBackupFilesDir.canonicalFile, DB_NAME)
                if (!file.isFile || file.canonicalFile != file) return null
                val opened = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
                db = opened
                if (opened.version !in 1..2 || !policy.compatibleWithLocalDb(opened.version)) return null
                return Rank15LocalDb(opened, mode, rateBucket, opened.version).also { db = null }
            } catch (_: java.io.IOException) { return null }
            catch (_: RuntimeException) { return null }
            finally { db?.close() }
        }
    }
}

