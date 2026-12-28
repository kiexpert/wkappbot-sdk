package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.recognizerdata.PublicRankTestAssets
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * Kotlin <-> Python parity for the round-4 policy engine against the reference outputs of
 * `experiments/rank15-expansion/rank15_round4.py` (cmvn48_huber_hyb_setrank0.5_b8 stage 2,
 * res24_cmvn_b4 top-16 cascade, hamm32 top-96 cap-192 shortlist). Tolerances: |delta| < 1e-4.
 */
class Rank15PolicySearchTest {
    private val smokeSequence = intArrayOf(1260, 1260, 1372, 1372, 1372, 1260, 1253, 1305, 675, 4378, 4381,
        797, 797, 797, 797, 741, 797, 797, 797, 797, 797, 797, 797, 797, 741, 741)

    private data class Row(val cp: Int, val mode: Int, val rate: Int, val codes: IntArray)

    private val repoRoot: File by lazy {
        var d: File? = File("").absoluteFile
        while (d != null) {
            if (File(d, "experiments/rank15-expansion").isDirectory) return@lazy d
            d = d.parentFile
        }
        error("repository root not found from ${File("").absolutePath}")
    }

    private fun bankBytes(): ByteArray = PublicRankTestAssets.bank().toFile().readBytes()

    private fun fixture(): JSONObject {
        val f = File(repoRoot, "android-appbot/app/src/test/resources/rank15-round4-parity.json")
        check(f.isFile) { "parity fixture missing: ${f.path}" }
        return JSONObject(f.readText())
    }

    private fun parseCan2(bytes: ByteArray): List<Row> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also { b.get(it) }
        assertEquals("WK15CAN2", String(magic, Charsets.US_ASCII))
        assertEquals(619, b.short.toInt() and 0xFFFF)
        val count = b.short.toInt() and 0xFFFF
        val rows = ArrayList<Row>(count)
        repeat(count) {
            b.short // canonical id
            val cp = b.short.toInt() and 0xFFFF
            val mode = b.get().toInt() and 0xFF
            val rate = b.get().toInt() and 0xFF
            val n = b.get().toInt() and 0xFF
            b.get() // source
            rows.add(Row(cp, mode, rate, IntArray(n) { b.short.toInt() and 0xFFFF }))
        }
        assertFalse(b.hasRemaining())
        return rows
    }

    private fun parseObs2(bytes: ByteArray): List<Row> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also { b.get(it) }
        assertEquals("WK15OBS2", String(magic, Charsets.US_ASCII))
        val objectCount = b.short.toInt() and 0xFFFF
        val rowCount = b.short.toInt() and 0xFFFF
        val objects = Array(objectCount) {
            val n = b.get().toInt() and 0xFF
            IntArray(n) { b.short.toInt() and 0xFFFF }
        }
        val rows = ArrayList<Row>(rowCount)
        repeat(rowCount) {
            b.int // ordinal
            val cp = b.short.toInt() and 0xFFFF
            b.short // canonical id (0 in WK15OBS2)
            val obj = b.short.toInt() and 0xFFFF
            val mode = b.get().toInt() and 0xFF
            val rate = b.get().toInt() and 0xFF
            b.get(); b.get() // outcome, reserved
            b.double; b.double // requested, observed rate
            b.position(b.position() + 32) // pcm sha256
            rows.add(Row(cp, mode, rate, objects[obj]))
        }
        assertFalse(b.hasRemaining())
        return rows
    }

    /** G1 gallery: combined WK15CAN2 + WK15OBS2 rate-1 observations, 3,256 labels per mode. */
    private fun g1Observations(): List<Rank15CandidateSearch.Observation> {
        val rows = parseCan2(bankBytes()) + parseObs2(File(repoRoot, "experiments/rank15-expansion/rank15-observations-exp-v2.bin").readBytes())
        val out = ArrayList<Rank15CandidateSearch.Observation>(6512)
        for (mode in 0..1) {
            val gal = rows.filter { it.mode == mode && it.rate == 0 }.sortedBy { it.cp }
            assertEquals(3256, gal.size)
            assertEquals(3256, gal.map { it.cp }.toSet().size)
            gal.forEachIndexed { i, r -> out.add(Rank15CandidateSearch.Observation(i + 1, r.codes, mode, 0)) }
        }
        return out
    }

    /** Bundled WK15CAN2 observations with the bundle's first-appearance label ordinals (1..619). */
    private fun bankObservations(rows: List<Row> = parseCan2(bankBytes())): List<Rank15CandidateSearch.Observation> {
        val ordinal = LinkedHashMap<Int, Int>()
        for (r in rows) if (!ordinal.containsKey(r.cp)) ordinal[r.cp] = ordinal.size + 1
        assertEquals(619, ordinal.size)
        return rows.map { Rank15CandidateSearch.Observation(ordinal.getValue(it.cp), it.codes, it.mode, it.rate) }
    }

    private fun bankOrdinalToSpelling(): Map<Int, Char> {
        val ordinal = LinkedHashMap<Int, Int>()
        for (r in parseCan2(bankBytes())) if (!ordinal.containsKey(r.cp)) ordinal[r.cp] = ordinal.size + 1
        return ordinal.entries.associate { it.value to it.key.toChar() }
    }

    private fun round4PolicyObject(maxLabels: Int = 897): JSONObject = JSONObject(
        """{"schema":"WK15ENGINE1","policyVersion":4,"modeSplit":true,"maxLabels":$maxLabels,
        "coarse":{"bits":32,"topK":96,"cap":192},
        "fine":{"resample":48,"feature":"band_rank_cmvn","distance":"huber","band":8,"slope":"none","huberDelta":1.0,"setrankWeight":0.5},
        "cascade":{"resample":24,"band":4,"topM":16},
        "aggregate":{"softminTau":32},
        "equivalenceClasses":[[634,635],[797,741]],
        "localJoin":{"enabled":false,"personalWeight":0.0,"publicFallback":true,"minObservations":0},
        "localDbSchemaMin":1,"localDbSchemaMax":1,
        "smoke":{"sequence":[${smokeSequence.joinToString(",")}],"expect":"나"}}"""
    )

    private fun legacyPolicyObject(): JSONObject = JSONObject(
        """{"schema":"WK15ENGINE1","policyVersion":1,"modeSplit":true,"maxLabels":897,
        "coarse":{"bits":32,"topK":96,"cap":192},
        "fine":{"resample":48,"feature":"band_rank_cmvn","distance":"l2","band":8,"slope":"none"},
        "aggregate":{"softminTau":32},
        "equivalenceClasses":[[634,635],[797,741]],
        "localJoin":{"enabled":true,"personalWeight":1.0,"publicFallback":true,"minObservations":1},
        "localDbSchemaMin":1,"localDbSchemaMax":1,
        "smoke":{"sequence":[${smokeSequence.joinToString(",")}],"expect":"나"}}"""
    )

    private fun parsePolicy(o: JSONObject): Rank15EnginePolicy =
        requireNotNull(Rank15EnginePolicy.parse(o.toString().toByteArray(Charsets.UTF_8)))

    private fun JSONArray.ints(): List<Int> = (0 until length()).map { getInt(it) }
    private fun JSONArray.doubles(): List<Double> = (0 until length()).map { getDouble(it) }

    /** Compare one cascade reference case; returns the maximum absolute score difference. */
    private fun assertCascadeCase(engine: Rank15PolicySearch, c: JSONObject) {
        val codes = c.getJSONArray("codes").ints().toIntArray()
        val mode = c.getInt("mode")
        val res = engine.query(codes, mode)
        assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY, res.status)

        val shortlist = c.getJSONArray("shortlistIds").ints()
        val stage1Scores = c.getJSONArray("stage1Scores").doubles()
        assertEquals("shortlist size", shortlist.size, res.stage1.size)
        var maxStage1 = 0.0
        for (i in shortlist.indices) {
            assertEquals("shortlist id $i", shortlist[i], res.stage1[i].canonicalSyllableId)
            maxStage1 = max(maxStage1, abs(res.stage1[i].distance - stage1Scores[i]))
        }
        assertTrue("stage1 score parity max diff $maxStage1", maxStage1 < 1e-4)

        val stage1Top = c.getJSONArray("stage1Top").ints()
        assertEquals("stage1 top-16 set", stage1Top.toSet(), res.scored.map { it.canonicalSyllableId }.toSet())

        val cascadeIds = c.getJSONArray("stage2CascadeIds").ints()
        val cascadeScores = c.getJSONArray("stage2CascadeScores").doubles()
        val byId = res.scored.associateBy { it.canonicalSyllableId }
        var maxStage2 = 0.0
        for (i in cascadeIds.indices) {
            val got = byId[cascadeIds[i]]
            assertNotNull("cascade candidate ${cascadeIds[i]} missing", got)
            maxStage2 = max(maxStage2, abs(got!!.distance - cascadeScores[i]))
        }
        assertTrue("stage2 cascade score parity max diff $maxStage2", maxStage2 < 1e-4)

        assertEquals(c.getInt("expectedTop1"), res.scored[0].canonicalSyllableId)
        assertEquals(c.getJSONArray("expectedTop5").ints(), res.scored.take(5).map { it.canonicalSyllableId })
        // Boundary-tie inclusion matches the legacy top-5 contract.
        val cutoff5 = res.scored[minOf(4, res.scored.lastIndex)].distance
        assertEquals(res.scored.filter { it.distance <= cutoff5 }, res.candidates)
        assertEquals(res.scored.size >= 2 && res.scored[0].distance == res.scored[1].distance, res.topTied)
        println("cascade mode=$mode top1=${res.scored[0].canonicalSyllableId} maxStage1=$maxStage1 maxStage2=$maxStage2")
    }

    /** Compare the same query with cascade disabled against the full-shortlist reference scores. */
    private fun assertFullCase(full: Rank15PolicySearch, c: JSONObject) {
        val codes = c.getJSONArray("codes").ints().toIntArray()
        val mode = c.getInt("mode")
        val res = full.query(codes, mode)
        assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY, res.status)

        val shortlist = c.getJSONArray("shortlistIds").ints()
        val fullScores = c.getJSONArray("stage2FullScores").doubles()
        val fullOrder = c.getJSONArray("stage2FullOrder").ints()
        val expectedIds = fullOrder.map { shortlist[it] }
        assertEquals("full stage-2 order", expectedIds, res.scored.map { it.canonicalSyllableId })
        var maxDiff = 0.0
        for (k in expectedIds.indices) {
            maxDiff = max(maxDiff, abs(res.scored[k].distance - fullScores[fullOrder[k]]))
        }
        assertTrue("full stage2 score parity max diff $maxDiff", maxDiff < 1e-4)
        assertEquals(c.getInt("fullTop1"), res.scored[0].canonicalSyllableId)
        assertEquals(c.getJSONArray("fullTop5").ints(), res.scored.take(5).map { it.canonicalSyllableId })
        assertTrue("no stage-1 list without cascade", res.stage1.isEmpty())
        println("full mode=$mode top1=${res.scored[0].canonicalSyllableId} maxDiff=$maxDiff")
    }

    @Test fun g1Round4ParityMatchesPythonReference() {
        val policy = parsePolicy(round4PolicyObject(3256))
        assertEquals("huber", policy.fineDistance)
        assertEquals(1.0, policy.fineHuberDelta, 0.0)
        assertEquals(0.5, policy.fineSetrankWeight, 0.0)
        assertEquals(Rank15EnginePolicy.Cascade(24, 4, 16), policy.cascade)

        val engine = requireNotNull(Rank15PolicySearch.build(g1Observations(), policy))
        val full = requireNotNull(Rank15PolicySearch.build(g1Observations(), policy.copy(cascade = null)))
        val g1 = fixture().getJSONObject("g1")
        var cases = 0
        for (m in 0 until 2) {
            val md = g1.getJSONArray("modes").getJSONObject(m)
            assertEquals(3256, md.getInt("labelCount"))
            val arr = md.getJSONArray("cases")
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                assertEquals(m, c.getInt("mode"))
                assertCascadeCase(engine, c)
                assertFullCase(full, c)
                cases++
            }
        }
        assertEquals(16, cases)
    }

    @Test fun bundledBankPolicyParityAndBundleEntryPoint() {
        val policy = parsePolicy(round4PolicyObject(897))
        val observations = bankObservations()
        val engine = requireNotNull(Rank15PolicySearch.build(observations, policy))
        val bundle = requireNotNull(Rank15PublicCandidateBundle.load(bankBytes().inputStream()))
        val names = bankOrdinalToSpelling()
        val bank = fixture().getJSONObject("bank")
        var cases = 0
        for (m in 0 until 2) {
            val md = bank.getJSONArray("modes").getJSONObject(m)
            assertEquals(619, md.getInt("labelCount"))
            val arr = md.getJSONArray("cases")
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                assertCascadeCase(engine, c)
                // The bundle's own opt-in entry point returns the same top-1 spelling and score.
                val codes = c.getJSONArray("codes").ints().toIntArray()
                val review = requireNotNull(bundle.policyReviewAlignedSequence(codes, policy, c.getInt("mode")))
                assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY, review.status)
                val top = review.candidates[0]
                assertEquals(names.getValue(c.getInt("expectedTop1")), top.label.spelling)
                assertEquals(engine.query(codes, c.getInt("mode")).scored[0].distance, top.distance, 0.0)
                cases++
            }
        }
        assertEquals(12, cases)
        // The legacy default path is untouched (default probe answers with integer distances).
        val legacy = bundle.reviewAlignedSequence(smokeSequence.copyOf())
        assertEquals(Rank15CandidateSearch.Status.CANDIDATE_ONLY, legacy.status)
        assertTrue(legacy.candidates.isNotEmpty())
        // A policy whose label ceiling is below the bundle's labels is refused by the engine (fail closed).
        assertNull(bundle.policySearch(policy.copy(maxLabels = 600)))
    }

    @Test fun modeSplitSeparatesGalleriesAndMergedUsesSoftmin() {
        val policy = parsePolicy(round4PolicyObject(897))
        val bank = fixture().getJSONObject("bank")
        val obs = bankObservations()
        val split = requireNotNull(Rank15PolicySearch.build(obs, policy))
        val merged = requireNotNull(Rank15PolicySearch.build(obs, policy.copy(modeSplit = false)))

        // Mode split: a mode-1 query reranked on the mode-0 gallery picks a different top-1
        // (verified against the Python reference), so the two galleries cannot be mixed.
        val md0 = bank.getJSONArray("modes").getJSONObject(0)
        val c0 = md0.getJSONArray("cases").getJSONObject(2) // cross-mode top-1 differs here
        val q0 = c0.getJSONArray("codes").ints().toIntArray()
        val own = split.query(q0, 0)
        val other = split.query(q0, 1)
        assertEquals(c0.getInt("expectedTop1"), own.scored[0].canonicalSyllableId)
        assertTrue("mode-0 and mode-1 galleries must differ", own.scored[0].canonicalSyllableId != other.scored[0].canonicalSyllableId)

        // A mode with no rate-1 observations in the gallery is EMPTY_BANK, not the other mode.
        val onlyMode0 = obs.filter { it.mode == 0 }
        val splitOnly0 = requireNotNull(Rank15PolicySearch.build(onlyMode0, policy))
        assertEquals(Rank15PolicySearch.Status.EMPTY_BANK, splitOnly0.query(q0, 1).status)
        assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY, splitOnly0.query(q0, 0).status)

        // modeSplit=false joins both modes' rate-1 observations and aggregates them with softminTau=32.
        val mergedCases = bank.getJSONArray("mergedCases")
        for (i in 0 until mergedCases.length()) {
            val c = mergedCases.getJSONObject(i)
            val codes = c.getJSONArray("codes").ints().toIntArray()
            val res = merged.query(codes, c.getInt("mode"))
            assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY, res.status)
            val shortlist = c.getJSONArray("shortlistIds").ints()
            val s1 = c.getJSONArray("stage1Scores").doubles()
            assertEquals(shortlist, res.stage1.map { it.canonicalSyllableId })
            var maxS1 = 0.0
            for (k in s1.indices) maxS1 = max(maxS1, abs(res.stage1[k].distance - s1[k]))
            assertTrue("merged stage1 parity max diff $maxS1", maxS1 < 1e-4)
            assertEquals(c.getJSONArray("stage1Top").ints().toSet(), res.scored.map { it.canonicalSyllableId }.toSet())
            val ids = c.getJSONArray("stage2CascadeIds").ints()
            val sc = c.getJSONArray("stage2CascadeScores").doubles()
            val byId = res.scored.associateBy { it.canonicalSyllableId }
            var maxS2 = 0.0
            for (k in ids.indices) maxS2 = max(maxS2, abs(byId.getValue(ids[k]).distance - sc[k]))
            assertTrue("merged stage2 parity max diff $maxS2", maxS2 < 1e-4)
            assertEquals(c.getInt("expectedTop1"), res.scored[0].canonicalSyllableId)
            assertEquals(c.getJSONArray("expectedTop5").ints(), res.scored.take(5).map { it.canonicalSyllableId })
            // Merged aggregation (softmin over both modes' rate-1 observations) is distinct from the
            // mode-split gallery scores for the same query.
            assertTrue(split.query(codes, c.getInt("mode")).stage1.map { it.distance } != res.stage1.map { it.distance })
            println("merged mode=${c.getInt("mode")} maxS1=$maxS1 maxS2=$maxS2")
        }
    }

    @Test fun policyExtensionParsingAndClosedSchema() {
        val p = parsePolicy(round4PolicyObject(3256))
        assertEquals("huber", p.fineDistance)
        assertEquals(1.0, p.fineHuberDelta, 0.0)
        assertEquals(0.5, p.fineSetrankWeight, 0.0)
        assertEquals(24, p.cascade!!.resample)
        assertEquals(4, p.cascade!!.band)
        assertEquals(16, p.cascade!!.topM)
        assertEquals(3256, p.maxLabels)

        // A policy without the round-4 optional keys parses with the legacy defaults.
        val legacy = parsePolicy(legacyPolicyObject())
        assertEquals("l2", legacy.fineDistance)
        assertEquals(1.0, legacy.fineHuberDelta, 0.0)
        assertEquals(0.0, legacy.fineSetrankWeight, 0.0)
        assertNull(legacy.cascade)

        fun refused(block: (JSONObject) -> Unit) {
            val o = round4PolicyObject()
            block(o)
            assertNull("must be refused: $o", Rank15EnginePolicy.parse(o.toString().toByteArray(Charsets.UTF_8)))
        }
        refused { it.getJSONObject("fine").put("huberDelta", 0.1) }
        refused { it.getJSONObject("fine").put("huberDelta", 9.0) }
        refused { it.getJSONObject("fine").put("huberDelta", "1.0") }
        refused { it.getJSONObject("fine").put("setrankWeight", -0.1) }
        refused { it.getJSONObject("fine").put("setrankWeight", 4.1) }
        refused { it.getJSONObject("fine").put("setrankWeight", "0.5") }
        refused { it.getJSONObject("fine").put("distance", "l2") } // huberDelta needs distance=huber
        refused { it.getJSONObject("fine").put("extra", 1) }
        refused { it.getJSONObject("cascade").put("extra", 1) }
        refused { it.getJSONObject("cascade").put("topM", 0) }
        refused { it.getJSONObject("cascade").put("topM", 97) }
        refused { it.getJSONObject("cascade").put("resample", 50) }
        refused { it.getJSONObject("cascade").put("band", 25) }
        refused { it.getJSONObject("cascade").remove("topM") }
        refused { it.getJSONObject("cascade").put("resample", "24") }
        refused { it.put("cascade", JSONArray()) }
        // Valid boundaries still parse.
        assertNotNull(Rank15EnginePolicy.parse(JSONObject(round4PolicyObject().toString())
            .also { it.getJSONObject("cascade").put("topM", 96) }.toString().toByteArray(Charsets.UTF_8)))
        assertNotNull(Rank15EnginePolicy.parse(JSONObject(round4PolicyObject().toString())
            .also { it.getJSONObject("fine").put("huberDelta", 0.25).put("setrankWeight", 0.0) }
            .toString().toByteArray(Charsets.UTF_8)))
        assertNotNull(Rank15EnginePolicy.parse(JSONObject(round4PolicyObject().toString())
            .also { it.getJSONObject("fine").put("huberDelta", 8.0).put("setrankWeight", 4.0) }
            .toString().toByteArray(Charsets.UTF_8)))
        assertNotNull(Rank15EnginePolicy.parse(JSONObject(legacyPolicyObject().toString())
            .also { it.remove("cascade") }.toString().toByteArray(Charsets.UTF_8)))
    }

    @Test fun unsupportedPoliciesBoundsAndResultStates() {
        val policy = parsePolicy(round4PolicyObject(897))
        val obs = bankObservations()
        assertNotNull(Rank15PolicySearch.build(obs, policy))
        // Unsupported scoring combinations are refused (caller keeps the legacy path).
        assertNull(Rank15PolicySearch.build(obs, policy.copy(fineSlope = "p1")))
        assertNull(Rank15PolicySearch.build(obs, policy.copy(fineFeature = "hamming24")))
        assertNull(Rank15PolicySearch.build(obs, policy.copy(fineDistance = "cosine")))
        assertNull(Rank15PolicySearch.build(obs, policy.copy(cascade = Rank15EnginePolicy.Cascade(24, 4, 0))))
        // An observation id above the policy ceiling is refused.
        assertNull(Rank15PolicySearch.build(listOf(Rank15CandidateSearch.Observation(898, intArrayOf(1260, 1260))), policy))
        assertNull(Rank15PolicySearch.build(listOf(Rank15CandidateSearch.Observation(1, intArrayOf(0))), policy))

        val engine = Rank15PolicySearch.build(obs, policy)!!
        val probe = intArrayOf(1260, 1260, 1372, 1372, 1372, 1260, 1253, 1305, 675, 4378, 4381,
            797, 797, 797, 797, 741, 797, 797, 797, 797, 797, 797, 797, 797, 741, 741)
        // A legacy policy without the round-4 optional keys still runs the round-3 style engine.
        val legacyEngine = requireNotNull(Rank15PolicySearch.build(obs, parsePolicy(legacyPolicyObject())))
        assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY, legacyEngine.query(probe, 0).status)
        assertTrue(legacyEngine.query(probe, 0).stage1.isEmpty())
        assertEquals(Rank15PolicySearch.Status.INVALID_SEQUENCE, engine.query(intArrayOf(0)).status)
        assertEquals(Rank15PolicySearch.Status.INVALID_MODE, engine.query(probe, 2).status)
        assertEquals(Rank15PolicySearch.Status.EMPTY_BANK,
            Rank15PolicySearch.build(emptyList(), policy)!!.query(probe, 0).status)

        // Policy-shaped equivalence groups are exposed as metadata (index lookup).
        val eq = Rank15PolicySearch.build(obs, policy.copy(equivalenceClasses = listOf(intArrayOf(1, 2), intArrayOf(7, 9))))!!
        assertEquals(0, eq.equivalenceGroup(2))
        assertEquals(1, eq.equivalenceGroup(7))
        assertEquals(-1, eq.equivalenceGroup(3))

        // Synthetic overflow: 10 identical labels with topK=4 and cap=4 -> SHORTLIST_OVERFLOW.
        val same = intArrayOf(1260, 1260, 1372, 1372, 1372, 1260, 1253, 1305, 675, 4378, 4381,
            797, 797, 797, 797, 741, 797, 797, 797, 797, 797, 797, 797, 797, 741, 741)
        val ten = (1..10).map { Rank15CandidateSearch.Observation(it, same.copyOf(), 0, 0) }
        val tiny = policy.copy(coarseTopK = 4, coarseCap = 4, cascade = null)
        assertEquals(Rank15PolicySearch.Status.SHORTLIST_OVERFLOW,
            Rank15PolicySearch.build(ten, tiny)!!.query(same, 0).status)

        // Synthetic exact match: the identical gallery label is top-1 with distance 0.
        val other = IntArray(same.size) { same[(it + 1) % same.size] }
        val reversed = same.reversedArray()
        val three = listOf(
            Rank15CandidateSearch.Observation(1, other, 0, 0),
            Rank15CandidateSearch.Observation(2, same.copyOf(), 0, 0),
            Rank15CandidateSearch.Observation(3, reversed, 0, 0),
        )
        val small = Rank15PolicySearch.build(three, policy)!!.query(same, 0)
        assertEquals(Rank15PolicySearch.Status.CANDIDATE_ONLY, small.status)
        assertEquals(2, small.scored[0].canonicalSyllableId)
        assertEquals(0.0, small.scored[0].distance, 0.0)
        assertFalse(small.topTied)
    }
}
