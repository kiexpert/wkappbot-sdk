package kr.kivilab.appbot.ui

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Explicitly loaded synthetic-only review archive. No capture, recognition, or accepted answers. */
internal class Rank15ObservationArchive private constructor(
    private val rows: List<Row>, private val keys: List<String>, private val review: Map<String, List<Char>>,
) {
    enum class Role { REFERENCE, GALLERY, CALIBRATION, HELDOUT, DIAGNOSTIC, SEQUENCE }
    enum class Outcome { REFERENCE_CANDIDATE, CORRECT_ON_RECORDED_TEST, WRONG_OR_UNKNOWN, WRONG_CANDIDATE, TIED, OVERFLOW }
    data class Row(val ordinal: Int, val spelling: Char, val publicCanonicalId: Int?, val source: Int,
        val role: Role, val machineWhisper: Boolean, val outcome: Outcome, val requestedRate: Double,
        val observedRate: Double, internal val codeIndex: Int)
    val observationCount get() = rows.size
    val labelCount get() = rows.map { it.spelling }.distinct().size
    val codeObjectCount get() = keys.size
    val exactReviewKeyCount get() = review.size
    fun observations(): List<Row> = rows.toList()
    fun sequence(row: Row): IntArray? {
        if (rows.getOrNull(row.ordinal - 1) != row) return null
        val b = ByteBuffer.wrap(keys[row.codeIndex].toByteArray(Charsets.ISO_8859_1)).order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(b.remaining() / 2) { b.short.toInt() and 65535 }
    }
    /** All exact reference label possibilities; no nearest guess or automatic acceptance. */
    fun reviewExact(rank15: IntArray): List<Char> {
        if (!valid(rank15)) return emptyList()
        val b=ByteBuffer.allocate(rank15.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        rank15.forEach { b.putShort(it.toShort()) }
        return review[String(b.array(), Charsets.ISO_8859_1)]?.toList() ?: emptyList()
    }
    companion object {
        const val ASSET_PATH = "dictation-candidates/rank15-observations-v1.bin"
        private const val SIZE = 117034
        private const val SHA = "a9c7ceaa93fdc41cd54cd5f8de9fdbaa7deb31669374e15f121894ab7c14803f"
        private const val OBJECTS = 894
        private const val ROWS = 962
        private fun valid(a: IntArray): Boolean = a.size in 1..128 && a.all { code ->
            code in 0..32767 && (0..12 step 3).map { (code shr it) and 7 }.distinct().size == 5
        }
        fun load(input: InputStream, original: Rank15PublicCandidateBundle): Rank15ObservationArchive? = try {
            input.use {
                val bytes=ByteArray(SIZE)
                var off=0
                while(off<SIZE) { val n=it.read(bytes,off,SIZE-off); if(n<=0) return null; off+=n }
                if(it.read()!=-1) return null
                if(!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(bytes),
                    SHA.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray())) return null
                parse(bytes,original)
            }
        } catch (_: Exception) { null }
        private fun parse(bytes: ByteArray, original: Rank15PublicCandidateBundle): Rank15ObservationArchive? {
            val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            fun u8()=b.get().toInt() and 255
            fun u16()=b.short.toInt() and 65535
            val header=ByteArray(8); b.get(header)
            if(!header.contentEquals("WK15OBS1".toByteArray(Charsets.US_ASCII)) || u16()!=OBJECTS || u16()!=ROWS) return null
            val keys=ArrayList<String>(OBJECTS);val seen=HashSet<String>()
            repeat(OBJECTS) {
                val n=u8();if(n !in 1..128) return null
                val data=ByteArray(n*2);b.get(data)
                val p=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                if(!valid(IntArray(n){p.short.toInt() and 65535})) return null
                val key=String(data,Charsets.ISO_8859_1)
                if(!seen.add(key)) return null
                keys.add(key)
            }
            val rows=ArrayList<Row>(ROWS);val grouped=mutableMapOf<String,MutableSet<Char>>()
            val used=BooleanArray(OBJECTS);val counts=IntArray(6)
            repeat(ROWS){i->
                val ordinal=b.int;val cp=u16().toChar();val cid=u16();val key=u16()
                val source=u8();val role=u8();val mode=u8();val status=u8()
                val req=b.double;val actual=b.double;val hash=ByteArray(32);b.get(hash)
                val label=original.labelFor(cp) ?: return null
                if(ordinal!=i+1 || cid!=(label.publicCanonicalId?:0) || key !in keys.indices ||
                    source != 0 || role !in Role.entries.indices || mode !in 0..1 ||
                    status !in 0..2 || !req.isFinite() || req<=0 || !actual.isFinite() ||
                    actual<=0 || hash.all { it==0.toByte() }) return null
                if(role !in listOf(0,2,3,5)) return null
                if((role==0)!=(status==0)) return null
                val row=Row(ordinal,cp,label.publicCanonicalId,source,Role.entries[role],mode==1,
                    Outcome.entries[status],req,actual,key)
                rows.add(row);used[key]=true;counts[role]++
                if(role==0) grouped.getOrPut(keys[key]){sortedSetOf()}.add(cp)
            }
            if(b.hasRemaining() || !used.all{it} || !counts.contentEquals(intArrayOf(798,0,34,102,0,28)) ||
                rows.map{it.spelling}.distinct().size!=399 || grouped.size!=752) return null
            return Rank15ObservationArchive(rows,keys,grouped.mapValues{it.value.toList()})
        }
    }
}
