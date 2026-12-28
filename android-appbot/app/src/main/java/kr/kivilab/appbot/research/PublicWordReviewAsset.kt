package kr.kivilab.appbot.research

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import java.io.File
import org.json.JSONObject

/** Explicit opt-in research review loader. No caller is installed, no recognition default changes. */
object PublicWordReviewAsset {
    private const val ASSET = "dictation-candidates/public-word-review-v1.sqlite"
    private const val MANIFEST = "dictation-candidates/public-word-review-v1.json"
    private const val RAW_SHA = "42538c98fe7e70a29bdaee5b7f403b8f3913ee81d551b07f341e97ba64322923"
    private const val GZIP_SHA = "1d3f1e8b725f6e878dc8cff69e61c08d6552e847c6b06406d6dfe05131d96d37"
    private const val RAW_BYTES = 7_159_808
    private const val GZIP_BYTES = 3_463_680
    data class VariantSummary(val label: String,val slice: String,val source: String,val mode: String,val rate: String,val rankSha: String,val riseSha: String,val spectralSha: String,val autoAccept: Boolean = false)
    class Loaded internal constructor(private val mean: DoubleArray,private val scale: DoubleArray,private val refs: List<PublicWordReviewScore.Reference>,val variants: List<VariantSummary>) {
        /** Input must be exact documented 324-D spectral landmark, not rank or rise tokens. */
        fun rankApprovedForExplicitReview(query: DoubleArray): List<PublicWordReviewScore.Candidate> = PublicWordReviewScore.rank(query,mean,scale,refs)
    }
    /** Blocking bounded IO; call only from explicit review worker, never capture/IME/main thread. */
    fun openForExplicitReview(context: Context): Loaded {
        check(Looper.myLooper() != Looper.getMainLooper())
        val manifest = context.assets.open(MANIFEST).bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        check(manifest.getString("schema") == "public-word-review-v1" && manifest.getString("asset_sha256") == RAW_SHA && manifest.getInt("asset_bytes") == RAW_BYTES)
        check(manifest.getString("runtime_asset_expected_path") == "assets/$ASSET")
        check(manifest.getInt("auto_accept") == 0 && manifest.getInt("holdout_rows") == 0 && manifest.getInt("raw_audio_rows") == 0 && manifest.getInt("canonical_user_data_rows") == 0)
        val gzip = manifest.getJSONObject("lossless_transport_variants").getJSONObject("gzip")
        check(gzip.getString("sha256") == GZIP_SHA && gzip.getString("decompress_sha256") == RAW_SHA && gzip.getInt("bytes") == GZIP_BYTES)
        val temp = File.createTempFile("explicit-public-word-review-", ".sqlite", context.cacheDir)
        try {
            // AAPT2 already inflated the gzip source at APK packaging. Never inflate again.
            VerifiedReviewGzip.materializeRaw(context.assets.open(ASSET),temp,RAW_BYTES,RAW_SHA)
            val db = SQLiteDatabase.openDatabase(temp.absolutePath,null,SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            db.use { d ->
                check(d.isReadOnly)
                d.rawQuery("PRAGMA user_version",null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
                d.rawQuery("SELECT value FROM metadata WHERE key='auto_accept'",null).use { check(it.moveToFirst() && it.getString(0)=="0") }
                d.rawQuery("SELECT count(*),sum(auto_accept),sum(human_confirmed) FROM reference",null).use { check(it.moveToFirst() && it.getInt(0)==1352 && it.getInt(1)==0 && it.getInt(2)==0) }
                val norm = d.rawQuery("SELECT dimension,mean_le_f64,scale_le_f64 FROM normalizer WHERE id=?", arrayOf("approved-prior-extended-690")).use { check(it.moveToFirst() && it.getInt(0)==324); Pair(PublicWordReviewScore.decodeLE(it.getBlob(1)),PublicWordReviewScore.decodeLE(it.getBlob(2))) }
                val refs = mutableListOf<PublicWordReviewScore.Reference>()
                d.rawQuery("SELECT text,landmark_le_f64 FROM approved_trend16_review ORDER BY id",null).use { while(it.moveToNext()) refs.add(PublicWordReviewScore.Reference(it.getString(0),PublicWordReviewScore.decodeLE(it.getBlob(1)))) }
                check(refs.size==96 && refs.map{it.label}.toSet().size==16)
                val variants = mutableListOf<VariantSummary>()
                d.rawQuery("SELECT text,slice_id,source_id,variant_mode,rate,rank_sha256,rise_sha256,spectral_sha256,auto_accept FROM experimental_word_review ORDER BY id",null).use { while(it.moveToNext()) { check(it.getInt(8)==0);variants.add(VariantSummary(it.getString(0),it.getString(1),it.getString(2),it.getString(3),it.getString(4),it.getString(5),it.getString(6),it.getString(7))) } }
                check(variants.size==1352)
                return Loaded(norm.first,norm.second,refs.toList(),variants.toList())
            }
        } finally { temp.delete() }
    }
}
