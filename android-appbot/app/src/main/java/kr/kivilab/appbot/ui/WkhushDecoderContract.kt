package kr.kivilab.appbot.ui

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Host-owned contract for the pure-token wkhush syllable decoder (`wkhush-decoder-abi/1`).
 *
 * The dictation app reads only wkhush acoustic tokens. This object holds the fixed schema names,
 * limits, closed configuration keys, the UI-text rule and the diagnostic status that
 * `dictation_status` reports. No external ASR / sentence LM / corrector exists on this path, and
 * no switch or toggle is added here: when no decoder package is installed the shipped
 * `wkhush_only` behaviour is unchanged (no text, no final).
 */
internal object WkhushDecoderContract {
    /** Fixed decoder ABI name carried by manifests, release pins and results. */
    const val ABI_SCHEMA = "wkhush-decoder-abi/1"
    const val ABI_VERSION = 1
    const val HOTSWAP_SCHEMA = "wkhush-decoder-hotswap/1"
    const val RELEASE_SCHEMA = "wkhush-decoder-release/1"
    const val STATE_SCHEMA = "wkhush-decoder-hotswap/1"
    const val STATUS_SCHEMA = "wkhush-decoder-status/1"

    /** The only payload shape allowed into the live row / archive body. */
    const val UI_SCHEMA = "wkhush_only_text_v1"
    const val MAX_UI_TEXT_CHARS = 4096

    /** Host API level of this app; a package that needs a newer one is refused. */
    const val HOST_API = 1
    const val MAX_VERSION = 2_000_000_000

    const val MAX_PACKAGE_BYTES = 4 * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 64 * 1024
    const val MAX_DECODER_BYTES = 512 * 1024
    const val MAX_GALLERY_BYTES = 2 * 1024 * 1024
    const val MAX_STATE_BYTES = 64 * 1024
    const val MAX_RELEASE_BYTES = 64 * 1024
    const val MAX_ANNOT_NOTE_BYTES = 64 * 1024

    const val MANIFEST_NAME = "manifest.json"
    const val FILE_DECODER = "decoder/rank15_decoder.py"
    const val FILE_GALLERY = "gallery.bin"
    const val STATE_NAME = "state.json"
    const val PACKAGES_DIR = "packages"

    /** App-private directory (under `noBackupFilesDir`) that holds the decoder install root. */
    const val ROOT_DIR_NAME = "wkhush-decoder"
    /** A release pin + package dropped here is verified and installed at the next capture start. */
    const val INCOMING_DIR = "incoming"
    const val INCOMING_PACKAGE = "package.wkdec"
    const val INCOMING_RELEASE = "release.json"

    /** WK15GAL1 gallery container limits (fixed format version 1). */
    const val GALLERY_MAGIC = "WK15GAL1"
    const val GALLERY_FORMAT_VERSION = 1
    const val GALLERY_HEADER_BYTES = 24
    const val GALLERY_MAX_LABELS = 4096
    const val GALLERY_MAX_REFS = 262_144
    const val GALLERY_MAX_CODES = 128
    const val GALLERY_MAX_LABEL_BYTES = 32
    const val GALLERY_ORTHO_NONE = 0xFFFF
    const val ORTHO_NONE = 0xFF

    /** Fixed ABI v1 integer score / DTW constants (mirror `wk_decoder_score`). */
    const val DTW_POSITIONS = 24
    const val DTW_BAND = 4
    const val DTW_FULL_PATH = 48
    const val DTW_INF = 30000
    const val ORTHO_LAMBDA_BP_DEFAULT = 4000
    const val ORTHO_LAMBDA_BP_MAX = 10000
    const val LENGTH_LAMBDA_BP_MAX = 40_000

    /** Dictation status counters (MCP JSON only, never UI text). */
    const val COUNTER_DECODED_SYLLABLES = "wkhush_decoded_syllables"
    const val COUNTER_BLANK_SPANS = "wkhush_blank_spans"
    const val COUNTER_TIED_SPANS = "wkhush_tied_spans"
    const val COUNTER_EXACT_SPANS = "wkhush_exact_spans"

    private val SHA256 = Regex("^[0-9a-f]{64}$")

    /** Fixed-code refusal. `message` is the code only — it never carries payload text. */
    class Refusal(val code: String) : Exception(code)

    fun refuse(code: String): Nothing = throw Refusal(code)

    fun isSha256(value: Any?): Boolean = value is String && SHA256.matches(value)

    /** True for an exact plain JSON integer (not a float, not a string). */
    fun isJsonInt(value: Any?): Boolean = value is Long

    /** A gallery label / decoded syllable must be exactly one Hangul syllable U+AC00..U+D7A3. */
    fun isHangulSyllable(label: String): Boolean =
        label.length == 1 && label[0].code in 0xAC00..0xD7A3

    /**
     * The UI / live row / archive text rule: plain Hangul syllables only (empty allowed, bounded).
     * Any ASCII, whitespace, control, BiDi or annotation-style text is refused.
     */
    fun isUiText(text: String): Boolean =
        text.length <= MAX_UI_TEXT_CHARS && text.all { it.code in 0xAC00..0xD7A3 }

    /** Returns [text] when it is valid UI text, else null (fail-closed). */
    fun uiTextOrNull(text: String?): String? =
        if (text != null && isUiText(text)) text else null

    /** The only UI payload shape this host hands to the live row / archive. */
    fun uiPayload(text: String): JSONObject {
        if (!isUiText(text)) refuse("ui_text_rejected")
        return JSONObject().put("schema", UI_SCHEMA).put("text", text)
    }

    /** Fixed ordering of the ABI v1 fixed-point score: (score_units ASC, label UTF-8 ASC). */
    fun candidateBefore(aUnits: Int, aLabel: String, bUnits: Int, bLabel: String): Boolean {
        if (aUnits != bUnits) return aUnits < bUnits
        val a = aLabel.toByteArray(Charsets.UTF_8)
        val b = bLabel.toByteArray(Charsets.UTF_8)
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            val ca = a[i].toInt() and 0xFF
            val cb = b[i].toInt() and 0xFF
            if (ca != cb) return ca < cb
        }
        return a.size < b.size
    }

    /** Non-negative integer division rounded half-to-even (Python `round()` parity). */
    fun roundHalfEvenDiv(num: Long, den: Long): Long {
        if (den <= 0 || num <= 0) return 0
        val q = num / den
        val r = num % den
        val twice = r * 2
        if (twice > den) return q + 1
        if (twice < den) return q
        return if (q % 2 == 0L) q else q + 1
    }

    /** Ortho mismatch in half units (0..4): coda 2, hell 1, voice 1; any value > 31 means absent. */
    fun orthoPenaltyHalf(qOrtho: Int, rOrtho: Int): Int {
        if (qOrtho > 31 || rOrtho > 31) return 0
        val c = if (((qOrtho shr 3) and 3) != ((rOrtho shr 3) and 3)) 2 else 0
        val h = if (((qOrtho shr 2) and 1) != ((rOrtho shr 2) and 1)) 1 else 0
        val v = if ((qOrtho and 3) != (rOrtho and 3)) 1 else 0
        return c + h + v
    }

    /** Ortho penalty in 1/48 score units: round_half_even(48 * lambda_bp * pen_half / 20000). */
    fun orthoPenUnits(penHalf: Int, lambdaBp: Int): Int {
        if (penHalf <= 0 || lambdaBp <= 0) return 0
        val lam = lambdaBp.coerceAtMost(ORTHO_LAMBDA_BP_MAX).toLong()
        return roundHalfEvenDiv(48L * lam * penHalf.toLong(), 20000L).toInt()
    }

    /** Parses a 5-char `"cc h vv"` ortho string to its 0..31 word, or null when absent. */
    fun parseOrtho(bits: String?): Int? {
        if (bits == null) return null
        if (bits.length != 5) refuse("bad_ortho")
        var value = 0
        for (ch in bits) {
            if (ch != '0' && ch != '1') refuse("bad_ortho")
            value = (value shl 1) or (ch - '0')
        }
        return value
    }

    private val CONFIG_KEYS = setOf(
        "codec", "ortho_lambda_bp", "length_lambda_bp", "top_k", "shortlist", "shortlist_cap",
        "tie_policy", "exact", "exact_only", "reject_distance_norm", "max_span_frames",
        "orphan_policy", "min_orphan_frames",
    )

    /** Closed ABI v1 decoder configuration. Defaults equal the ABI reference decoder. */
    data class Config(
        val codec: String = "drop7",
        val orthoLambdaBp: Int = ORTHO_LAMBDA_BP_DEFAULT,
        val lengthLambdaBp: Int = 0,
        val topK: Int = 5,
        val shortlist: Int = 24,
        val shortlistCap: Int = 192,
        val tiePolicy: String = "blank",
        val exact: Boolean = true,
        val exactOnly: Boolean = false,
        val rejectDistanceNorm: Double? = null,
        val maxSpanFrames: Int = 128,
        val orphanPolicy: String = "drop",
        val minOrphanFrames: Int = 2,
    )

    /** Validates the closed manifest `config` object into a [Config] (unknown key/type → refusal). */
    fun parseConfig(map: Map<String, Any?>): Config {
        if (map.keys.any { it !in CONFIG_KEYS }) refuse("manifest_invalid")
        var cfg = Config()
        if ("codec" in map) {
            val v = map["codec"] as? String
            if (v != "base15" && v != "drop7") refuse("manifest_invalid")
            cfg = cfg.copy(codec = v!!)
        }
        if ("ortho_lambda_bp" in map) {
            val v = map["ortho_lambda_bp"]
            if (v !is Long || v < 0 || v > ORTHO_LAMBDA_BP_MAX.toLong()) refuse("manifest_invalid")
            cfg = cfg.copy(orthoLambdaBp = (v as Long).toInt())
        }
        if ("length_lambda_bp" in map) {
            val v = map["length_lambda_bp"]
            if (v !is Long || v < 0 || v > LENGTH_LAMBDA_BP_MAX.toLong()) refuse("manifest_invalid")
            cfg = cfg.copy(lengthLambdaBp = (v as Long).toInt())
        }
        fun intIn(key: String, lo: Int, hi: Int): Int? {
            if (key !in map) return null
            val v = map[key]
            if (v !is Long || v < lo.toLong() || v > hi.toLong()) refuse("manifest_invalid")
            return (v as Long).toInt()
        }
        intIn("top_k", 1, 64)?.let { cfg = cfg.copy(topK = it) }
        intIn("shortlist", 1, 256)?.let { cfg = cfg.copy(shortlist = it) }
        intIn("shortlist_cap", 1, 4096)?.let { cfg = cfg.copy(shortlistCap = it) }
        intIn("max_span_frames", 1, 128)?.let { cfg = cfg.copy(maxSpanFrames = it) }
        intIn("min_orphan_frames", 1, 64)?.let { cfg = cfg.copy(minOrphanFrames = it) }
        if ("tie_policy" in map) {
            val v = map["tie_policy"] as? String
            if (v != "blank" && v != "first") refuse("manifest_invalid")
            cfg = cfg.copy(tiePolicy = v!!)
        }
        if ("exact" in map) {
            val v = map["exact"]
            if (v !is Boolean) refuse("manifest_invalid")
            cfg = cfg.copy(exact = v as Boolean)
        }
        if ("exact_only" in map) {
            val v = map["exact_only"]
            if (v !is Boolean) refuse("manifest_invalid")
            cfg = cfg.copy(exactOnly = v as Boolean)
        }
        if ("orphan_policy" in map) {
            val v = map["orphan_policy"] as? String
            if (v != "drop" && v != "span") refuse("manifest_invalid")
            cfg = cfg.copy(orphanPolicy = v!!)
        }
        if ("reject_distance_norm" in map) {
            val v = map["reject_distance_norm"]
            if (v == null) cfg = cfg.copy(rejectDistanceNorm = null)
            else {
                val d = when (v) {
                    is Long -> v.toDouble()
                    is Double -> v
                    else -> refuse("manifest_invalid")
                }
                if (d.isNaN() || d.isInfinite() || d < 0.0 || d > 100.0) refuse("manifest_invalid")
                cfg = cfg.copy(rejectDistanceNorm = d)
            }
        }
        return cfg
    }
}

/** Published decoder diagnostics for `dictation_status` (MCP JSON only, never shown in UI). */
internal object WkhushDecoderStatus {
    data class Snapshot(
        val state: String = "not_started",
        val packageVersion: Int? = null,
        val fallback: Boolean = false,
        val fallbackReason: String? = null,
        val labels: Int = 0,
        val refs: Int = 0,
        val codec: String? = null,
        val orthoLambdaBp: Int? = null,
        val lengthLambdaBp: Int? = null,
        val lastError: String? = null,
    )

    private val snapshot = AtomicReference(Snapshot())
    private val decodedSyllables = AtomicLong()
    private val blankSpans = AtomicLong()
    private val tiedSpans = AtomicLong()
    private val exactSpans = AtomicLong()

    fun current(): Snapshot = snapshot.get()
    fun publish(next: Snapshot) { snapshot.set(next) }
    /** Not used in production; lets tests isolate the process-wide status. */
    fun reset() {
        snapshot.set(Snapshot())
        decodedSyllables.set(0); blankSpans.set(0); tiedSpans.set(0); exactSpans.set(0)
    }

    fun recordSpan(decoded: Int, blank: Int, tied: Int, exact: Int) {
        if (decoded > 0) decodedSyllables.addAndGet(decoded.toLong())
        if (blank > 0) blankSpans.addAndGet(blank.toLong())
        if (tied > 0) tiedSpans.addAndGet(tied.toLong())
        if (exact > 0) exactSpans.addAndGet(exact.toLong())
    }

    fun json(): JSONObject {
        val s = snapshot.get()
        return JSONObject()
            .put("schema", WkhushDecoderContract.STATUS_SCHEMA)
            .put("state", s.state)
            .put("package_version", s.packageVersion ?: JSONObject.NULL)
            .put("fallback", s.fallback)
            .put("fallback_reason", s.fallbackReason ?: JSONObject.NULL)
            .put("labels", s.labels)
            .put("refs", s.refs)
            .put("codec", s.codec ?: JSONObject.NULL)
            .put("ortho_lambda_bp", s.orthoLambdaBp ?: JSONObject.NULL)
            .put("length_lambda_bp", s.lengthLambdaBp ?: JSONObject.NULL)
            .put("last_error", s.lastError ?: JSONObject.NULL)
            .put("counters", JSONObject()
                .put(WkhushDecoderContract.COUNTER_DECODED_SYLLABLES, decodedSyllables.get())
                .put(WkhushDecoderContract.COUNTER_BLANK_SPANS, blankSpans.get())
                .put(WkhushDecoderContract.COUNTER_TIED_SPANS, tiedSpans.get())
                .put(WkhushDecoderContract.COUNTER_EXACT_SPANS, exactSpans.get()))
    }
}
