package kr.kivilab.appbot.ui

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Read-only, I/O-worker review seam for exact local codes. Unknown occurrences
 * are not independent correctness evidence. Empty/ambiguous matches never invent
 * labels or modify text. No current production caller or display contract. */
internal class Rank15LocalRecurrence private constructor(private val db: SQLiteDatabase) : AutoCloseable {
    data class Evidence(val unclassified: Int, val weakVad: Int, val gainRecovered: Int,
        val confirmedExactCandidates: List<Int>, val candidateOverflow: Boolean,
        val historyWindow: Int = HISTORY)
    fun exact(codes: IntArray, mode: Int?, rateBucket: String?, allowed: () -> Boolean): Evidence? {
        if (!allowed() || codes.size !in 1..128 || codes.any { !Rank15LocalCandidateWriter.validCode(it) }) return null
        if ((mode == null) != (rateBucket == null) ||
            (mode != null && (mode !in 0..1 || rateBucket !in RATES))) return null
        val bytes = ByteBuffer.allocate(codes.size*2).order(ByteOrder.LITTLE_ENDIAN)
        codes.forEach { bytes.putShort(it.toShort()) }
        val input = bytes.array()
        val hash = MessageDigest.getInstance("SHA-256").digest(input)
        return try {
            // Only generated fixed-length hex literals; no owner text/SQL input.
            val query = QUERY.replace("HASH_HEX",hex(hash)).replace("CODE_HEX",hex(input))
            var unknown=0; var weak=0; var gain=0; var overflow=false
            val candidates=sortedSetOf<Int>()
            db.rawQuery(query,null).use { c ->
                while (c.moveToNext()) {
                    if (!allowed()) return null
                    val n=c.getInt(4)
                    if(n !in 1..HISTORY) return null
                    when(c.getString(0)) {
                        "UNCLASSIFIED_CAPTURE" -> unknown += n
                        "WEAK_VAD_CAPTURE" -> weak += n
                        "GAIN_RECOVERED_CAPTURE" -> gain += n
                        "LEGACY_LABELED" -> if (mode != null && !c.isNull(1) && !c.isNull(2) &&
                            c.getInt(2)==mode && c.getString(3)==rateBucket) {
                            val label=c.getInt(1)
                            if(label !in 44032..55203) return null
                            if(candidates.size < MAX_CANDIDATES || label in candidates) candidates.add(label)
                            else overflow=true
                        }
                        else -> return null
                    }
                }
            }
            if (!allowed() || unknown+weak+gain>HISTORY) null
            else Evidence(unknown,weak,gain,if(overflow) emptyList() else candidates.toList(),overflow)
        } catch (_: RuntimeException) { null }
        finally { input.fill(0); hash.fill(0) }
    }
    override fun close()=db.close()
    companion object {
        private const val HISTORY=4096
        private const val MAX_CANDIDATES=20
        private val RATES=setOf("1","1.5","2","3","4")
        // LIMIT occurs before any matching: bounded recent window, not entire
        // history or a global frequency. Full code bytes are compared too.
        internal val QUERY = """
SELECT evidence_kind,label_cp,mode,rate_bucket,count(*)
FROM (
 SELECT evidence_kind,label_cp,mode,rate_bucket,codes_hash,codes,confirmed,obs_count
 FROM local_rank15_observation ORDER BY obs_id DESC LIMIT 4096
)
WHERE codes_hash=X'HASH_HEX' AND codes=X'CODE_HEX'
AND ((evidence_kind!='LEGACY_LABELED' AND confirmed=0 AND obs_count=1 AND label_cp IS NULL)
 OR (evidence_kind='LEGACY_LABELED' AND confirmed=1 AND obs_count>=1 AND label_cp IS NOT NULL))
GROUP BY evidence_kind,label_cp,mode,rate_bucket
"""
        private fun hex(a:ByteArray)=a.joinToString(""){"%02x".format(it.toInt() and 255)}
        fun open(context:Context, allowed:()->Boolean):Rank15LocalRecurrence? {
            if (!allowed()) return null
            var db:SQLiteDatabase?=null
            return try {
                val file=File(context.noBackupFilesDir.canonicalFile,Rank15LocalCandidateSchema.DB_NAME)
                if(!file.isFile || file.canonicalFile!=file) return null
                val opened=SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READONLY)
                db=opened
                if(!Rank15LocalCandidateSchema.ready(opened)||!allowed()) return null
                Rank15LocalRecurrence(opened).also { db=null }
            } catch (_:java.io.IOException){null} catch (_:RuntimeException){null}
            finally { db?.close() }
        }
    }
}
