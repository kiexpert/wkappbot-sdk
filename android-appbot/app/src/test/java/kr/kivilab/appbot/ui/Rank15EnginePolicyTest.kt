package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.recognizerdata.Entry
import kr.kivilab.appbot.ui.recognizerdata.Kind
import kr.kivilab.appbot.ui.recognizerdata.Manifest
import kr.kivilab.appbot.ui.recognizerdata.ManifestTrust
import kr.kivilab.appbot.ui.recognizerdata.PublicRankTestAssets
import kr.kivilab.appbot.ui.recognizerdata.sha256
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature

class Rank15EnginePolicyTest {
    private val smokeSequence = intArrayOf(1260, 1260, 1372, 1372, 1372, 1260, 1253, 1305, 675, 4378, 4381,
        797, 797, 797, 797, 741, 797, 797, 797, 797, 797, 797, 797, 797, 741, 741)

    private fun validObject(): JSONObject = JSONObject(
        """{"schema":"WK15ENGINE1","policyVersion":1,"modeSplit":true,"maxLabels":897,
        "coarse":{"bits":32,"topK":96,"cap":192},
        "fine":{"resample":48,"feature":"band_rank_cmvn","distance":"l2","band":8,"slope":"none"},
        "aggregate":{"softminTau":32},
        "equivalenceClasses":[[634,635],[797,741]],
        "localJoin":{"enabled":true,"personalWeight":1.0,"publicFallback":true,"minObservations":1},
        "localDbSchemaMin":1,"localDbSchemaMax":1,
        "smoke":{"sequence":[${smokeSequence.joinToString(",")}],"expect":"나"}}"""
    )

    private fun mutated(block: (JSONObject) -> Unit): ByteArray {
        val o = validObject()
        block(o)
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    @Test fun bundledBankSmokeAndLocalDbCompatibility() {
        val bundle = requireNotNull(Rank15PublicCandidateBundle.load(Files.newInputStream(PublicRankTestAssets.bank())))
        val policy = requireNotNull(Rank15EnginePolicy.parse(validObject().toString().toByteArray(Charsets.UTF_8)))
        assertEquals(Rank15EnginePolicy.SCHEMA, Rank15EnginePolicy.SCHEMA)
        assertEquals(1, policy.policyVersion)
        assertTrue(policy.modeSplit)
        assertEquals(897, policy.maxLabels)
        assertEquals(32, policy.coarseBits); assertEquals(96, policy.coarseTopK); assertEquals(192, policy.coarseCap)
        assertEquals(48, policy.fineResample); assertEquals("band_rank_cmvn", policy.fineFeature)
        assertEquals("l2", policy.fineDistance); assertEquals(8, policy.fineBand); assertEquals("none", policy.fineSlope)
        assertEquals(32.0, policy.softminTau, 0.0)
        assertEquals(listOf(listOf(634, 635), listOf(797, 741)), policy.equivalenceClasses.map { it.toList() })
        assertTrue(policy.localJoinEnabled); assertEquals(1.0, policy.localPersonalWeight, 0.0)
        assertTrue(policy.localPublicFallback); assertEquals(1, policy.localMinObservations)
        assertTrue(policy.smokePasses(bundle))
        assertTrue(policy.compatibleWithLocalDb(1))
        assertFalse(policy.compatibleWithLocalDb(0))
        assertFalse(policy.compatibleWithLocalDb(2))
        // A wrong signed expectation fails the smoke query instead of accepting a broken bundle.
        val wrong = requireNotNull(Rank15EnginePolicy.parse(mutated { it.getJSONObject("smoke").put("expect", "가") }))
        assertFalse(wrong.smokePasses(bundle))
    }

    @Test fun closedSchemaRejectsUnknownKeysWrongTypesAndOutOfRange() {
        assertNull(Rank15EnginePolicy.parse(ByteArray(0)))
        assertNull(Rank15EnginePolicy.parse(ByteArray(Rank15EnginePolicy.FILE_CAP + 1) { ' '.code.toByte() }))
        assertNull(Rank15EnginePolicy.parse("not json".toByteArray()))
        val cases = listOf<(JSONObject) -> Unit>(
            { it.put("unexpected", 1) },
            { it.put("schema", "WK15ENGINE9") },
            { it.remove("smoke") },
            { it.put("policyVersion", "1") },
            { it.put("policyVersion", 1.5) },
            { it.put("policyVersion", 0) },
            { it.put("modeSplit", "true") },
            { it.put("maxLabels", 896) },
            { it.put("maxLabels", 11_173) },
            { it.put("maxLabels", "897") },
            { it.getJSONObject("coarse").put("cap", 95) },
            { it.getJSONObject("coarse").put("bits", 300) },
            { it.getJSONObject("coarse").put("extra", 1) },
            { it.getJSONObject("fine").put("resample", 50) },
            { it.getJSONObject("fine").put("feature", "dnn") },
            { it.getJSONObject("fine").put("distance", "cosine") },
            { it.getJSONObject("fine").put("band", 25) },
            { it.getJSONObject("fine").put("slope", "p2") },
            { it.getJSONObject("aggregate").put("softminTau", 0.1) },
            { it.getJSONObject("aggregate").put("softminTau", "32") },
            { it.put("equivalenceClasses", JSONArray().put(JSONArray(listOf(634)))) },
            { it.put("equivalenceClasses", JSONArray().put(JSONArray(listOf(634, 635))).put(JSONArray(listOf(635, 636)))) },
            { it.put("equivalenceClasses", JSONArray().put(JSONArray(listOf(0, 635)))) },
            { it.put("equivalenceClasses", JSONArray().put(JSONArray(listOf(634, 11_173)))) },
            { it.getJSONObject("localJoin").put("personalWeight", -0.1) },
            { it.getJSONObject("localJoin").put("minObservations", 1_001) },
            { it.getJSONObject("localJoin").put("enabled", 1) },
            { it.put("localDbSchemaMin", 2) },
            { it.put("localDbSchemaMax", 100_001) },
            { it.getJSONObject("smoke").put("sequence", JSONArray(listOf(1))) },
            { it.getJSONObject("smoke").put("sequence", JSONArray()) },
            { it.getJSONObject("smoke").put("expect", "나나") },
            { it.getJSONObject("smoke").put("expect", "A") },
            { it.getJSONObject("smoke").put("expect", 1) },
        )
        cases.forEachIndexed { i, block ->
            assertNull("case $i must be refused", Rank15EnginePolicy.parse(mutated(block)))
        }
        // Valid boundary values still parse.
        assertNotNull(Rank15EnginePolicy.parse(mutated { it.put("maxLabels", 11_172) }))
        assertNotNull(Rank15EnginePolicy.parse(mutated { it.put("equivalenceClasses", JSONArray()) }))
        assertNotNull(Rank15EnginePolicy.parse(mutated {
            it.put("localDbSchemaMin", 2); it.put("localDbSchemaMax", 4)
        }))
    }

    @Test fun validatesDirectoryAndManifestTrustRequiresTheRankPairBesidePolicy() {
        val bank = Files.readAllBytes(PublicRankTestAssets.bank())
        val index = Files.readAllBytes(PublicRankTestAssets.index())
        val policyBytes = validObject().toString().toByteArray(Charsets.UTF_8)
        val entries = listOf(
            Entry(Kind.RANK15_BANK, bank.size.toLong(), sha256(bank)),
            Entry(Kind.RANK15_INDEX, index.size.toLong(), sha256(index)),
            Entry(Kind.RANK15_POLICY, policyBytes.size.toLong(), sha256(policyBytes)),
        )
        val manifest = Manifest(1, 1, 1, entries)
        val root = Files.createTempDirectory("rank15-policy-dir")
        try {
            Files.write(root.resolve(Kind.RANK15_POLICY.filename), policyBytes)
            assertTrue(Rank15EnginePolicy.validates(manifest, root))
            // A bundle without a policy entry stays valid (APK-bundled defaults).
            assertTrue(Rank15EnginePolicy.validates(Manifest(1, 1, 1, entries.take(2)), root))
            // Same length, one bit flipped: hash mismatch must fail closed.
            val flipped = policyBytes.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
            Files.write(root.resolve(Kind.RANK15_POLICY.filename), flipped)
            assertFalse(Rank15EnginePolicy.validates(manifest, root))
            // Wrong declared size is refused even when the bytes parse.
            val wrongSize = Manifest(1, 1, 1, entries.take(2) + Entry(Kind.RANK15_POLICY, policyBytes.size - 1L, sha256(policyBytes)))
            Files.write(root.resolve(Kind.RANK15_POLICY.filename), policyBytes)
            assertFalse(Rank15EnginePolicy.validates(wrongSize, root))
        } finally {
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }

        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        fun signature(m: Manifest) = Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private); update(m.canonical()); sign()
        }
        val trust = ManifestTrust(key.public, 1, 1, setOf(Kind.RANK15_BANK, Kind.RANK15_INDEX, Kind.RANK15_POLICY), 2_000_000)
        assertTrue(trust.verify(manifest, signature(manifest)))
        // A policy without its rank pair, or entries out of enum order, are refused by the manifest trust.
        val policyOnly = Manifest(1, 1, 1, listOf(entries[2]))
        assertFalse(trust.verify(policyOnly, signature(policyOnly)))
        val outOfOrder = Manifest(1, 1, 1, listOf(entries[0], entries[2], entries[1]))
        assertFalse(trust.verify(outOfOrder, signature(outOfOrder)))
    }
}
