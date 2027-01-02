package kr.kivilab.appbot.ui

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Host-owned contract of the pure-token wkhush syllable decoder (`wkhush-decoder-abi/1`).
 *
 * This object holds only what the phone host needs to *install, verify, call and report* the
 * decoder: fixed schema names, package limits, the closed configuration keys, the UI text
 * rule (Hangul syllables only) and the `dictation_status` diagnostic. The gate score / DTW / gallery
 * reading itself is not here: it lives in the private core library (`wk_shorthand_jni`), reached
 * through [WkhushDecoderEngine]. No external ASR / sentence LM / corrector exists on this path,
 * and no switch or toggle is added: with no decoder package installed the shipped `wkhush_only`
 * behaviour is unchanged (no text, no final).
 */
internal object WkhushDecoderContract {
    /** Fixed decoder ABI name carried by manifests and release pins. */
    const val ABI_SCHEMA = "wkhush-decoder-abi/1"
    const val ABI_VERSION = 1
    const val HOTSWAP_SCHEMA = "wkhush-decoder-hotswap/1"
    const val RELEASE_SCHEMA = "wkhush-decoder-release/1"
    const val STATE_SCHEMA = "wkhush-decoder-hotswap/1"
    const val STATUS_SCHEMA = "wkhush-decoder-status/1"

    /** The only UI payload shape allowed into the live row / archive body. */
    const val UI_SCHEMA = "wkhush_only_text_v1"
    const val MAX_UI_TEXT_CHARS = 4096

    /** Host API level of this app; a package that needs a newer one is refused. */
    const val HOST_API = 1
    const val MAX_VERSION = 2_000_000_000

    const val MAX_PACKAGE_BYTES = 10 * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 64 * 1024
    const val MAX_DECODER_BYTES = 512 * 1024
    const val MAX_GALLERY_BYTES = 8 * 1024 * 1024
    const val MAX_STATE_BYTES = 64 * 1024
    const val MAX_RELEASE_BYTES = 64 * 1024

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

    /** Gallery container limits the manifest may declare (the native core reads the gallery).
     * Same bounds as the native core engine (4,096 labels / 262,144 references). */
    const val GALLERY_MAX_LABELS = 4096
    const val GALLERY_MAX_REFS = 262_144

    /** Fixed ABI v1 configuration domains (closed keys). */
    const val ORTHO_LAMBDA_BP_DEFAULT = 4000
    const val ORTHO_LAMBDA_BP_MAX = 10_000
    const val LENGTH_LAMBDA_BP_MAX = 40_000
    /** Additive top-m aggregation keys (defaults keep the original 13-key behaviour). */
    const val NN_TOPM_DEFAULT = 1
    const val NN_TOPM_MAX = 64
    const val NN_PAD_UNITS_DEFAULT = 288.0
    const val NN_PAD_UNITS_MAX = 4800.0
    /** Additive band-0 / misses / CSLS keys of the C++ core (`wk_gallery_io.hpp` 18-key line). */
    const val BAND0_POLICY_DEFAULT = "keep"
    const val MISS_PENALTY_DEFAULT = 0
    const val MISS_PENALTY_MAX = 4800
    const val CSLS_BETA_DEFAULT = 0.0
    const val CSLS_BETA_MAX = 10.0

    /** Final (archived) decode counters, published in `decoder_status.counters`. */
    const val COUNTER_DECODED_SYLLABLES = "wkhush_decoded_syllables"
    const val COUNTER_BLANK_SPANS = "wkhush_blank_spans"
    const val COUNTER_TIED_SPANS = "wkhush_tied_spans"
    const val COUNTER_EXACT_SPANS = "wkhush_exact_spans"
    /** Live-preview decode counter, kept apart so a sentence's syllables are not counted twice. */
    const val COUNTER_PREVIEW_SYLLABLES = "preview_decoded_syllables"

    private val SHA256 = Regex("^[0-9a-f]{64}$")

    /** Fixed-code refusal. `message` is the code only — it never carries payload text. */
    class Refusal(val code: String) : Exception(code)

    fun refuse(code: String): Nothing = throw Refusal(code)

    fun isSha256(value: Any?): Boolean = value is String && SHA256.matches(value)

    /** A decoded syllable / label must be exactly one Hangul syllable U+AC00..U+D7A3. */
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

    /** A 5-char `"cc h vv"` ortho string (the native core interprets it). */
    fun isOrthoWord(value: String): Boolean =
        value.length == 5 && value.all { it == '0' || it == '1' }

    private val CONFIG_KEYS = setOf(
        "codec", "ortho_lambda_bp", "length_lambda_bp", "top_k", "shortlist", "shortlist_cap",
        "tie_policy", "exact", "exact_only", "reject_distance_norm", "max_span_frames",
        "orphan_policy", "min_orphan_frames", "nn_topm", "nn_pad_units",
        "band0_policy", "miss_penalty", "csls_beta",
    )

    /**
     * Closed ABI v1 decoder configuration, parsed and validated by the host; the native core
     * receives it as [canonicalLine]. Defaults equal the ABI reference decoder (`decoder_abi.py`),
     * and the line is the legacy 13-key line unless an additive key is non-default:
     * `nn_topm`/`nn_pad_units` (the 15-key pair), then `band0_policy=drop`, `miss_penalty`,
     * `csls_beta` when set — the same order the C++ manifest line emits.
     */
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
        val nnTopm: Int = NN_TOPM_DEFAULT,
        val nnPadUnits: Double = NN_PAD_UNITS_DEFAULT,
        val band0Policy: String = BAND0_POLICY_DEFAULT,
        val missPenalty: Int = MISS_PENALTY_DEFAULT,
        val cslsBeta: Double = CSLS_BETA_DEFAULT,
    ) {
        /**
         * Stable single-line form handed to `WkhushDecoderNative.create` (fixed key order).
         * Identical to the reference `decoder_abi.canonical_config_line()`: the original 13 keys
         * always, then `nn_topm`/`nn_pad_units` appended only when either is non-default.
         */
        fun canonicalLine(): String {
            val parts = ArrayList<String>(15)
            parts.add("codec=$codec")
            parts.add("ortho_lambda_bp=$orthoLambdaBp")
            parts.add("length_lambda_bp=$lengthLambdaBp")
            parts.add("top_k=$topK")
            parts.add("shortlist=$shortlist")
            parts.add("shortlist_cap=$shortlistCap")
            parts.add("tie_policy=$tiePolicy")
            parts.add("exact=${if (exact) 1 else 0}")
            parts.add("exact_only=${if (exactOnly) 1 else 0}")
            parts.add("reject_distance_norm=${rejectDistanceNorm?.let { WkhushStrictJson.formatDouble(it) } ?: "none"}")
            parts.add("max_span_frames=$maxSpanFrames")
            parts.add("orphan_policy=$orphanPolicy")
            parts.add("min_orphan_frames=$minOrphanFrames")
            if (nnTopm != NN_TOPM_DEFAULT || nnPadUnits != NN_PAD_UNITS_DEFAULT) {
                parts.add("nn_topm=$nnTopm")
                parts.add("nn_pad_units=${WkhushStrictJson.formatDouble(nnPadUnits)}")
            }
            // Additive #440/#441 keys: emitted only when non-default, in the C++ order, so a
            // manifest without them keeps the byte-identical 13-key / 15-key line.
            if (band0Policy == "drop") parts.add("band0_policy=drop")
            if (missPenalty > 0) parts.add("miss_penalty=$missPenalty")
            if (cslsBeta != 0.0) parts.add("csls_beta=${WkhushStrictJson.formatDouble(cslsBeta)}")
            return parts.joinToString(";")
        }
    }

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
        intIn("nn_topm", NN_TOPM_DEFAULT, NN_TOPM_MAX)?.let { cfg = cfg.copy(nnTopm = it) }
        if ("nn_pad_units" in map) {
            val v = map["nn_pad_units"]
            val d = when (v) {
                is Long -> v.toDouble()
                is Double -> v
                else -> refuse("manifest_invalid")
            }
            if (d.isNaN() || d.isInfinite() || d < 0.0 || d > NN_PAD_UNITS_MAX) refuse("manifest_invalid")
            // Normalize -0.0 so the canonical line never carries a sign.
            cfg = cfg.copy(nnPadUnits = if (d == 0.0) 0.0 else d)
        }
        if ("band0_policy" in map) {
            val v = map["band0_policy"] as? String
            if (v != "keep" && v != "drop") refuse("manifest_invalid")
            cfg = cfg.copy(band0Policy = v!!)
        }
        intIn("miss_penalty", MISS_PENALTY_DEFAULT, MISS_PENALTY_MAX)?.let { cfg = cfg.copy(missPenalty = it) }
        if ("csls_beta" in map) {
            val v = map["csls_beta"]
            val d = when (v) {
                is Long -> v.toDouble()
                is Double -> v
                else -> refuse("manifest_invalid")
            }
            if (d.isNaN() || d.isInfinite() || d < 0.0 || d > CSLS_BETA_MAX) refuse("manifest_invalid")
            cfg = cfg.copy(cslsBeta = if (d == 0.0) 0.0 else d)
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
        val lastError: String? = null,
    )

    private val snapshot = AtomicReference(Snapshot())
    private val decodedSyllables = AtomicLong()
    private val blankSpans = AtomicLong()
    private val tiedSpans = AtomicLong()
    private val exactSpans = AtomicLong()
    private val previewSyllables = AtomicLong()

    fun current(): Snapshot = snapshot.get()
    fun publish(next: Snapshot) { snapshot.set(next) }

    /** Not used in production; lets tests isolate the process-wide status. */
    fun reset() {
        snapshot.set(Snapshot())
        decodedSyllables.set(0); blankSpans.set(0); tiedSpans.set(0); exactSpans.set(0); previewSyllables.set(0)
    }

    /** Counters for the final (archived) decode of an utterance. */
    fun recordFinal(decoded: Int, blank: Int, tied: Int, exact: Int) {
        if (decoded > 0) decodedSyllables.addAndGet(decoded.toLong())
        if (blank > 0) blankSpans.addAndGet(blank.toLong())
        if (tied > 0) tiedSpans.addAndGet(tied.toLong())
        if (exact > 0) exactSpans.addAndGet(exact.toLong())
    }

    /** Live-preview decodes are counted apart: a preview re-reads the same audio from the start. */
    fun recordPreview(decoded: Int) {
        if (decoded > 0) previewSyllables.addAndGet(decoded.toLong())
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
            .put("last_error", s.lastError ?: JSONObject.NULL)
            .put("counters", JSONObject()
                .put(WkhushDecoderContract.COUNTER_DECODED_SYLLABLES, decodedSyllables.get())
                .put(WkhushDecoderContract.COUNTER_BLANK_SPANS, blankSpans.get())
                .put(WkhushDecoderContract.COUNTER_TIED_SPANS, tiedSpans.get())
                .put(WkhushDecoderContract.COUNTER_EXACT_SPANS, exactSpans.get())
                .put(WkhushDecoderContract.COUNTER_PREVIEW_SYLLABLES, previewSyllables.get()))
    }
}
