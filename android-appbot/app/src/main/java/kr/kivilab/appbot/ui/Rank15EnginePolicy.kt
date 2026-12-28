package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.recognizerdata.Kind
import kr.kivilab.appbot.ui.recognizerdata.Manifest
import kr.kivilab.appbot.ui.recognizerdata.expectedDataOrNull
import kr.kivilab.appbot.ui.recognizerdata.sha256
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * The signed, data-only tuning policy for the Rank15 dictation engine
 * (mode split, coarse sketch size, fine resample/feature/distance/band, softmin tau,
 * equivalence classes, local collected DB join weights and the dynamic label ceiling).
 *
 * It arrives only inside a signed [Manifest] entry ([Kind.RANK15_POLICY]) and is never
 * executable: a closed JSON schema (the required base key sets plus the declared optional
 * round-4 keys `fine.huberDelta`, `fine.setrankWeight` and `cascade`), strict JSON types and
 * bounded ranges. A bundle with a policy that does not parse fails closed; bundles without one
 * keep the APK-built-in defaults, and a policy without the optional keys keeps the round-3
 * behaviour. The local collected DB is never named, written or deleted here:
 * [compatibleWithLocalDb] only tells the caller whether its own local DB schema can still be
 * joined against this policy version.
 */
internal data class Rank15EnginePolicy(
    val policyVersion: Int,
    val modeSplit: Boolean,
    /** Dynamic label ceiling that replaces the built-in MAX_LABELS=897 constant (897..11,172). */
    val maxLabels: Int,
    val coarseBits: Int,
    val coarseTopK: Int,
    val coarseCap: Int,
    val fineResample: Int,
    val fineFeature: String,
    val fineDistance: String,
    val fineBand: Int,
    val fineSlope: String,
    val softminTau: Double,
    val equivalenceClasses: List<IntArray>,
    val localJoinEnabled: Boolean,
    val localPersonalWeight: Double,
    val localPublicFallback: Boolean,
    val localMinObservations: Int,
    val localDbSchemaMin: Int,
    val localDbSchemaMax: Int,
    val smokeSequence: IntArray,
    val smokeExpect: Char,
    /**
     * Round-4 optional fine-stage fields. Absent keys keep the round-3 defaults (Huber delta 1.0,
     * no set+rank hybrid, no cascade), so an older WK15ENGINE1 policy parses exactly as before.
     */
    val fineHuberDelta: Double = 1.0,
    val fineSetrankWeight: Double = 0.0,
    /** Optional cheap stage-1 prefix: rank the shortlist with [resample]/[band] L2, rerank the best [topM]. */
    val cascade: Cascade? = null,
) {
    /** Round-4 cascade parameters (stage 1 = same feature, L2, [resample] points, +/-[band] DTW band). */
    data class Cascade(val resample: Int, val band: Int, val topM: Int)

    /** Read-only compatibility check for the phone's own local collected DB schema; never mutates it. */
    fun compatibleWithLocalDb(schemaVersion: Int): Boolean = schemaVersion in localDbSchemaMin..localDbSchemaMax

    /** One deterministic sample query against the loaded bundle: the signed policy names the expected top label. */
    fun smokePasses(bundle: Rank15PublicCandidateBundle): Boolean {
        val result = bundle.reviewAlignedSequence(smokeSequence.copyOf())
        return result.status == Rank15CandidateSearch.Status.CANDIDATE_ONLY &&
            result.candidates.isNotEmpty() && result.candidates[0].label.spelling == smokeExpect
    }

    companion object {
        const val SCHEMA = "WK15ENGINE1"
        const val FILE_CAP = 128_000
        /** Smallest ceiling that still covers the APK-built-in baseline (897); largest is every modern Hangul syllable. */
        const val MIN_MAX_LABELS = 897
        const val MAX_MAX_LABELS = 11_172
        private const val MAX_EQUIVALENCE_GROUPS = 2_048
        private const val MAX_EQUIVALENCE_GROUP_SIZE = 64
        private val TOP_KEYS = setOf("schema", "policyVersion", "modeSplit", "maxLabels", "coarse", "fine", "aggregate",
            "equivalenceClasses", "localJoin", "localDbSchemaMin", "localDbSchemaMax", "smoke")
        private val TOP_OPTIONAL_KEYS = setOf("cascade")
        private val COARSE_KEYS = setOf("bits", "topK", "cap")
        private val FINE_KEYS = setOf("resample", "feature", "distance", "band", "slope")
        private val FINE_OPTIONAL_KEYS = setOf("huberDelta", "setrankWeight")
        private val CASCADE_KEYS = setOf("resample", "band", "topM")
        private val AGGREGATE_KEYS = setOf("softminTau")
        private val LOCAL_JOIN_KEYS = setOf("enabled", "personalWeight", "publicFallback", "minObservations")
        private val SMOKE_KEYS = setOf("sequence", "expect")
        private val FEATURES = setOf("hamming24", "band_rank", "band_rank_cmvn")
        private val DISTANCES = setOf("l1", "l2", "huber")
        private val SLOPES = setOf("none", "p1")
        private val RESAMPLES = setOf(16, 24, 32, 48, 64)

        /** Strict parse: any unknown key, wrong JSON type or out-of-range value returns null. */
        fun parse(bytes: ByteArray): Rank15EnginePolicy? = try {
            if (bytes.isEmpty() || bytes.size > FILE_CAP) null
            else parseRoot(JSONObject(bytes.toString(Charsets.UTF_8)))
        } catch (_: Exception) {
            null
        }

        private fun parseRoot(root: JSONObject): Rank15EnginePolicy? {
            keysIn(root, TOP_KEYS, TOP_OPTIONAL_KEYS)
            if (string(root, "schema") != SCHEMA) return null
            val coarse = obj(root, "coarse").also { exactKeys(it, COARSE_KEYS) }
            val fine = obj(root, "fine").also { keysIn(it, FINE_KEYS, FINE_OPTIONAL_KEYS) }
            val aggregate = obj(root, "aggregate").also { exactKeys(it, AGGREGATE_KEYS) }
            val localJoin = obj(root, "localJoin").also { exactKeys(it, LOCAL_JOIN_KEYS) }
            val smoke = obj(root, "smoke").also { exactKeys(it, SMOKE_KEYS) }
            val bits = int(coarse, "bits", 8, 256)
            val topK = int(coarse, "topK", 4, 1_024)
            val cap = int(coarse, "cap", topK, 2_048)
            val resample = int(fine, "resample", 1, 64)
            require(resample in RESAMPLES)
            val feature = string(fine, "feature")
            require(feature in FEATURES)
            val distance = string(fine, "distance")
            require(distance in DISTANCES)
            val slope = string(fine, "slope")
            require(slope in SLOPES)
            // Round-4 optional fields: absent = the original round-3 behaviour.
            val huberDelta = if (fine.has("huberDelta")) {
                require(distance == "huber")
                decimal(fine, "huberDelta", 0.25, 8.0)
            } else 1.0
            val setrankWeight = if (fine.has("setrankWeight")) decimal(fine, "setrankWeight", 0.0, 4.0) else 0.0
            val cascade = if (root.has("cascade")) {
                val c = obj(root, "cascade").also { exactKeys(it, CASCADE_KEYS) }
                val cascadeResample = int(c, "resample", 1, 64)
                require(cascadeResample in RESAMPLES)
                Cascade(resample = cascadeResample, band = int(c, "band", 1, 24), topM = int(c, "topM", 1, topK))
            } else null
            val schemaMin = int(root, "localDbSchemaMin", 1, 100_000)
            val schemaMax = int(root, "localDbSchemaMax", schemaMin, 100_000)
            val groups = equivalenceClasses(root.get("equivalenceClasses"))
            val policy = Rank15EnginePolicy(
                policyVersion = int(root, "policyVersion", 1, 1_000_000),
                modeSplit = bool(root, "modeSplit"),
                maxLabels = int(root, "maxLabels", MIN_MAX_LABELS, MAX_MAX_LABELS),
                coarseBits = bits, coarseTopK = topK, coarseCap = cap,
                fineResample = resample, fineFeature = feature, fineDistance = distance,
                fineBand = int(fine, "band", 1, 24), fineSlope = slope,
                softminTau = decimal(aggregate, "softminTau", 0.25, 4_096.0),
                equivalenceClasses = groups,
                localJoinEnabled = bool(localJoin, "enabled"),
                localPersonalWeight = decimal(localJoin, "personalWeight", 0.0, 16.0),
                localPublicFallback = bool(localJoin, "publicFallback"),
                localMinObservations = int(localJoin, "minObservations", 0, 1_000),
                localDbSchemaMin = schemaMin, localDbSchemaMax = schemaMax,
                smokeSequence = smokeSequence(smoke.get("sequence")),
                smokeExpect = smokeExpect(smoke.get("expect")),
                fineHuberDelta = huberDelta, fineSetrankWeight = setrankWeight, cascade = cascade,
            )
            return policy
        }

        private fun equivalenceClasses(value: Any?): List<IntArray> {
            require(value is JSONArray && value.length() <= MAX_EQUIVALENCE_GROUPS)
            val seen = HashSet<Int>()
            val out = ArrayList<IntArray>(value.length())
            for (g in 0 until value.length()) {
                val group = value.get(g)
                require(group is JSONArray && group.length() in 2..MAX_EQUIVALENCE_GROUP_SIZE)
                val ids = IntArray(group.length()) { i ->
                    val id = strictInt(group.get(i), 1, MAX_MAX_LABELS)
                    require(seen.add(id))
                    id
                }
                out.add(ids)
            }
            return out
        }

        private fun smokeSequence(value: Any?): IntArray {
            require(value is JSONArray && value.length() in 1..128)
            return IntArray(value.length()) { i -> rank15Code(strictInt(value.get(i), 0, 32_767)) }
        }

        private fun smokeExpect(value: Any?): Char {
            require(value is String && value.length == 1)
            val c = value[0]
            require(c in '\uAC00'..'\uD7A3')
            return c
        }

        /** A Rank15 code carries five distinct 3-bit bands (same rule as the candidate engine). */
        private fun rank15Code(code: Int): Int {
            require(code in 0..32_767)
            val bands = (0..12 step 3).map { (code shr it) and 7 }.toSet()
            require(bands.size == 5)
            return code
        }

        private fun exactKeys(o: JSONObject, expected: Set<String>) {
            val actual = o.keys().asSequence().toSet()
            require(actual == expected) { "unexpected keys: $actual" }
        }

        /** Closed key set with declared optional round-4 keys: required keys must be present, nothing else allowed. */
        private fun keysIn(o: JSONObject, required: Set<String>, optional: Set<String>) {
            val actual = o.keys().asSequence().toSet()
            require(actual.containsAll(required) && (required + optional).containsAll(actual)) { "unexpected keys: $actual" }
        }

        private fun obj(o: JSONObject, key: String): JSONObject {
            val v = o.get(key)
            require(v is JSONObject)
            return v
        }

        private fun string(o: JSONObject, key: String): String {
            val v = o.get(key)
            require(v is String && v.length <= 64)
            return v
        }

        private fun bool(o: JSONObject, key: String): Boolean {
            val v = o.get(key)
            require(v is Boolean)
            return v
        }

        private fun int(o: JSONObject, key: String, min: Int, max: Int): Int = strictInt(o.get(key), min, max)

        private fun strictInt(v: Any?, min: Int, max: Int): Int {
            require(v is Int || v is Long || v is Short || v is Byte)
            val n = (v as Number).toLong()
            require(n in min.toLong()..max.toLong())
            return n.toInt()
        }

        private fun decimal(o: JSONObject, key: String, min: Double, max: Double): Double {
            val v = o.get(key)
            require(v is Number)
            val d = v.toDouble()
            require(d.isFinite() && d in min..max)
            return d
        }

        /** Bundle-level check of a signed manifest directory: a declared policy must be exact and parseable. */
        fun validates(manifest: Manifest, directory: Path): Boolean = expectedDataOrNull {
            val declared = manifest.entries.filter { it.kind == Kind.RANK15_POLICY }
            if (declared.isEmpty()) return true
            require(declared.size == 1)
            val entry = declared.single()
            val path = directory.resolve(entry.kind.filename)
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == entry.size)
            val bytes = Files.readAllBytes(path)
            require(bytes.size <= FILE_CAP && sha256(bytes) == entry.sha256)
            require(parse(bytes) != null)
            // ManifestTrust already requires the rank pair beside a policy; this is defense in depth.
            require(manifest.entries.any { it.kind == Kind.RANK15_BANK } && manifest.entries.any { it.kind == Kind.RANK15_INDEX })
            true
        } ?: false
    }
}
