package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.recognizerdata.ApprovedRecognizerFormats
import kr.kivilab.appbot.ui.recognizerdata.Entry
import kr.kivilab.appbot.ui.recognizerdata.Kind
import kr.kivilab.appbot.ui.recognizerdata.Manifest
import kr.kivilab.appbot.ui.recognizerdata.ManifestTrust
import kr.kivilab.appbot.ui.recognizerdata.PublicRankTestAssets
import kr.kivilab.appbot.ui.recognizerdata.RecognizerDataStore
import kr.kivilab.appbot.ui.recognizerdata.assertCommitted
import kr.kivilab.appbot.ui.recognizerdata.sha256
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature

class DictationEngineSwapTest {
    private val key: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val otherKey: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val oldBank = Files.readAllBytes(PublicRankTestAssets.bank())
    private val oldIndex = Files.readAllBytes(PublicRankTestAssets.index())
    private val smokeSequence = intArrayOf(1260, 1260, 1372, 1372, 1372, 1260, 1253, 1305, 675, 4378, 4381,
        797, 797, 797, 797, 741, 797, 797, 797, 797, 797, 797, 797, 797, 741, 741)

    private fun policyBytes(policyVersion: Int = 1, tau: Double = 32.0, maxLabels: Int = 897,
                            eq: String = "[]", expect: String = "나",
                            seq: IntArray = smokeSequence): ByteArray =
        """{"schema":"WK15ENGINE1","policyVersion":$policyVersion,"modeSplit":true,"maxLabels":$maxLabels,
        "coarse":{"bits":32,"topK":96,"cap":192},
        "fine":{"resample":48,"feature":"band_rank_cmvn","distance":"l2","band":8,"slope":"none"},
        "aggregate":{"softminTau":$tau},
        "equivalenceClasses":$eq,
        "localJoin":{"enabled":true,"personalWeight":1.0,"publicFallback":true,"minObservations":1},
        "localDbSchemaMin":1,"localDbSchemaMax":1,
        "smoke":{"sequence":[${seq.joinToString(",")}],"expect":"$expect"}}"""
            .filterNot { it == '\n' }.toByteArray(Charsets.UTF_8)

    private data class Bundle(val manifest: Manifest, val sig: ByteArray, val bytes: Map<Kind, ByteArray>)

    private fun sign(m: Manifest, pair: KeyPair = key): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(pair.private); update(m.canonical()); sign()
    }

    private fun bundle(version: Long, bank: ByteArray = oldBank, index: ByteArray = oldIndex,
                       policy: ByteArray? = policyBytes(), engineApi: Int = 1): Bundle {
        val entries = ArrayList<Entry>()
        entries += Entry(Kind.RANK15_BANK, bank.size.toLong(), sha256(bank))
        entries += Entry(Kind.RANK15_INDEX, index.size.toLong(), sha256(index))
        if (policy != null) entries += Entry(Kind.RANK15_POLICY, policy.size.toLong(), sha256(policy))
        val m = Manifest(version, 1, engineApi, entries)
        val bytes = HashMap<Kind, ByteArray>()
        bytes[Kind.RANK15_BANK] = bank
        bytes[Kind.RANK15_INDEX] = index
        if (policy != null) bytes[Kind.RANK15_POLICY] = policy
        return Bundle(m, sign(m), bytes)
    }

    private fun revisedBank(): Pair<ByteArray, ByteArray> {
        val changed = oldBank.copyOf()
        val code = (changed[20].toInt() and 255) or ((changed[21].toInt() and 255) shl 8)
        val a = code and 7
        val b = (code ushr 3) and 7
        assertNotEquals(a, b)
        val next = (code and 63.inv()) or (a shl 3) or b
        changed[20] = next.toByte()
        changed[21] = (next ushr 8).toByte()
        val revised = Entry(Kind.RANK15_BANK, changed.size.toLong(), sha256(changed))
        return changed to SignedRankReviewPolicy.expectedIndex(revised)
    }

    /** Same wiring as AndroidRecognizerData.formats/open, with a throwaway test key pair. */
    private fun store(root: Path, crash: (String) -> Unit = {}): RecognizerDataStore {
        val entries = listOf(
            Entry(Kind.RANK15_BANK, oldBank.size.toLong(), sha256(oldBank)),
            Entry(Kind.RANK15_INDEX, oldIndex.size.toLong(), sha256(oldIndex)),
        )
        val formats = ApprovedRecognizerFormats(entries.associateBy { it.kind },
            { p -> Rank15PublicCandidateBundle.load(Files.newInputStream(p)) != null },
            { false }, allowSignedRankRevision = true,
            validatePolicy = { p -> Rank15EnginePolicy.parse(Files.readAllBytes(p)) != null },
            extraAllowed = setOf(Kind.RANK15_POLICY))
        val rank = SignedRankReviewPolicy { Rank15PublicCandidateBundle.load(oldBank.inputStream()) }
        return RecognizerDataStore(root, ManifestTrust(key.public, 1, 1, formats.allowed(), 2_000_000),
            formats::validates, 4_000_000, 0, crash,
            validateBundle = { m, dir -> rank.validates(m, dir) && Rank15EnginePolicy.validates(m, dir) })
    }

    private fun open(b: Bundle, overrides: Map<Kind, ByteArray> = emptyMap()): (Long, Kind) -> InputStream =
        { _, kind -> (overrides[kind] ?: b.bytes[kind])?.inputStream() ?: throw java.io.IOException("HTTP 404") }

    private fun temp(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("dictation-engine-ota").toRealPath()
        try {
            block(root)
        } finally {
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test fun signedUpdateSwitchesRollsBackOnBadSmokeAndKeepsHighWater() = temp { root ->
        store(root).use { s ->
            val v1 = bundle(1)
            assertEquals("switched", DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig, openEntry = open(v1)).getString("outcome"))
            assertEquals(RecognizerDataStore.State(1, 0, 1), s.current())
            s.acquire().use { lease ->
                assertEquals(1L, lease.version)
                val policy = requireNotNull(Rank15EnginePolicy.parse(Files.readAllBytes(lease.file(Kind.RANK15_POLICY)!!)))
                assertEquals(1, policy.policyVersion)
                assertEquals(897, policy.maxLabels)
            }

            // Policy-only revision (the coherent bank+index pair is resent unchanged): new tau, ceiling, equivalence classes.
            val v2 = bundle(2, policy = policyBytes(2, tau = 16.0, maxLabels = 2048, eq = "[[634,635],[797,741]]"))
            assertEquals("switched", DictationEngineSwap.apply(s, v2.manifest.canonical(), v2.sig, openEntry = open(v2)).getString("outcome"))
            assertEquals(RecognizerDataStore.State(2, 1, 2), s.current())
            s.acquire().use { lease ->
                assertEquals(2L, lease.version)
                val policy = requireNotNull(Rank15EnginePolicy.parse(Files.readAllBytes(lease.file(Kind.RANK15_POLICY)!!)))
                assertEquals(2, policy.policyVersion)
                assertEquals(16.0, policy.softminTau, 0.0)
                assertEquals(2048, policy.maxLabels)
                assertEquals(listOf(listOf(634, 635), listOf(797, 741)), policy.equivalenceClasses.map { it.toList() })
            }

            // v3 is properly signed and hashed, but its signed smoke expectation is wrong: smoke fails -> automatic rollback.
            val v3 = bundle(3, policy = policyBytes(3, expect = "가"))
            val r3 = DictationEngineSwap.apply(s, v3.manifest.canonical(), v3.sig, openEntry = open(v3))
            assertEquals("rolled_back", r3.getString("outcome"))
            assertEquals(RecognizerDataStore.State(2, 0, 3), s.current())
            s.acquire().use { lease -> assertEquals(2L, lease.version) }
            // High water never decreases: the rolled-back version is not retried and cannot activate again.
            assertEquals("uptodate", DictationEngineSwap.apply(s, v3.manifest.canonical(), v3.sig, openEntry = open(v3)).getString("outcome"))

            // A real bank revision (changed code + new index) moves the store forward again.
            val (changed, newIndex) = revisedBank()
            val v4 = bundle(4, changed, newIndex, policyBytes(4, tau = 24.0, maxLabels = 3256))
            assertEquals("switched", DictationEngineSwap.apply(s, v4.manifest.canonical(), v4.sig, openEntry = open(v4)).getString("outcome"))
            assertEquals(RecognizerDataStore.State(4, 2, 4), s.current())
            s.acquire().use { lease ->
                assertEquals(4L, lease.version)
                assertArrayEquals(changed, Files.readAllBytes(lease.file(Kind.RANK15_BANK)!!))
            }
            // Regression: the prior API could mix the old bank with the newly active policy.
            val stale = requireNotNull(Rank15PublicCandidateBundle.load(oldBank.inputStream()))
            val fresh = requireNotNull(Rank15PublicCandidateBundle.loadSignedReview(changed.inputStream(), changed.size, sha256(changed)))
            val active = requireNotNull(Rank15EnginePolicy.parse(v4.bytes[Kind.RANK15_POLICY]!!))
            assertTrue(stale.policyReviewAlignedSequence(smokeSequence, active) != null)
            assertEquals(null, AndroidRecognizerData.withBoundPolicy<Boolean>(s, stale) { error("stale bank reviewed") })
            assertTrue(AndroidRecognizerData.withBoundPolicy(s, fresh) { policy ->
                assertFalse(s.idle())
                assertEquals(4, policy.policyVersion)
                assertFalse(s.rollbackPrevious().confirmed)
                fresh.policyReviewAlignedSequence(smokeSequence, policy) != null
            } == true)
            assertTrue(s.idle())
            // Roll back to the immediately prior verified bundle, then to the APK-bundled default.
            assertCommitted(s.rollbackPrevious())
            assertEquals(RecognizerDataStore.State(2, 0, 4), s.current())
            s.acquire().use { lease ->
                assertEquals(2L, lease.version)
                assertArrayEquals(oldBank, Files.readAllBytes(lease.file(Kind.RANK15_BANK)!!))
            }
            assertCommitted(s.rollbackPrevious())
            assertEquals(RecognizerDataStore.State(0, 0, 4), s.current())
            s.acquire().use { lease -> assertEquals(0L, lease.version) }
        }
    }

    @Test fun refusesWithoutOpeningPayloadWhenSignatureIsBadAndRejectsTamperedPayload() = temp { root ->
        store(root).use { s ->
            val v1 = bundle(1)
            // Wrong key: refused before any entry is opened.
            val badKey = DictationEngineSwap.apply(s, v1.manifest.canonical(), sign(v1.manifest, otherKey)) { _, _ ->
                error("payload must not be opened")
            }
            assertEquals("refused", badKey.getString("outcome"))
            // Oversized signature is refused before the store.
            val bigSig = DictationEngineSwap.apply(s, v1.manifest.canonical(), ByteArray(145) { 1 }) { _, _ ->
                error("payload must not be opened")
            }
            assertEquals("refused", bigSig.getString("outcome"))
            // Tampered payload: manifest signature is valid, the entry hash is not.
            val tampered = v1.bytes[Kind.RANK15_POLICY]!!.copyOf().also {
                it[it.size - 5] = (it[it.size - 5].toInt() xor 1).toByte()
            }
            val rTamper = DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig,
                openEntry = open(v1, mapOf(Kind.RANK15_POLICY to tampered)))
            assertEquals("refused", rTamper.getString("outcome"))
            // Non-canonical manifest bytes.
            assertEquals("refused", DictationEngineSwap.apply(s, v1.manifest.canonical() + byteArrayOf(0), v1.sig,
                openEntry = open(v1)).getString("outcome"))
            // Correctly signed and hashed policy JSON that breaks the closed schema.
            val badPolicy = JSONObject(policyBytes().toString(Charsets.UTF_8)).put("unexpected", 1)
                .toString().toByteArray(Charsets.UTF_8)
            val vBad = bundle(2, policy = badPolicy)
            assertEquals("refused", DictationEngineSwap.apply(s, vBad.manifest.canonical(), vBad.sig, openEntry = open(vBad)).getString("outcome"))
            // Nothing was activated, and no package or staging directory was left behind.
            assertEquals(RecognizerDataStore.State(), s.current())
            assertFalse(Files.exists(root.resolve("v1")))
            assertFalse(Files.exists(root.resolve("v2")))
            Files.list(root).use { st -> assertFalse(st.anyMatch { it.fileName.toString().startsWith(".stage-") }) }
            s.acquire().use { assertEquals(0L, it.version) }
        }
    }

    @Test fun engineApiGateOlderVersionAndNonRankManifestNeverTouchTheActiveBundle() = temp { root ->
        store(root).use { s ->
            val v1 = bundle(1)
            assertEquals("switched", DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig, openEntry = open(v1)).getString("outcome"))
            // Newer engine API needs an APK reinstall: skipped, nothing opened.
            val tooNew = bundle(2, engineApi = 2)
            val r = DictationEngineSwap.apply(s, tooNew.manifest.canonical(), tooNew.sig) { _, _ -> error("must not open") }
            assertEquals("skipped", r.getString("outcome"))
            assertEquals(RecognizerDataStore.State(1, 0, 1), s.current())
            // Same version again is uptodate and opens nothing.
            assertEquals("uptodate", DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig) { _, _ ->
                error("must not open")
            }.getString("outcome"))
            // A manifest that does not carry the Rank15 pair is refused.
            val policyOnly = Manifest(2, 1, 1, listOf(Entry(Kind.RANK15_POLICY, 1, "0".repeat(64))))
            assertEquals("refused", DictationEngineSwap.apply(s, policyOnly.canonical(), sign(policyOnly)) { _, _ ->
                error("must not open")
            }.getString("outcome"))
            assertEquals(RecognizerDataStore.State(1, 0, 1), s.current())
        }
    }

    @Test fun offlineOrMissingAssetKeepsActiveBundleAndCleansStaging() = temp { root ->
        store(root).use { s ->
            val v1 = bundle(1)
            assertEquals("switched", DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig, openEntry = open(v1)).getString("outcome"))
            val v2 = bundle(2, policy = policyBytes(2))
            val offline = DictationEngineSwap.apply(s, v2.manifest.canonical(), v2.sig) { _, kind ->
                throw java.io.IOException("offline: no route to $kind")
            }
            assertEquals("refused", offline.getString("outcome"))
            assertEquals(RecognizerDataStore.State(1, 0, 1), s.current())
            assertFalse(Files.exists(root.resolve("v2")))
            Files.list(root).use { st -> assertFalse(st.anyMatch { it.fileName.toString().startsWith(".stage-") }) }
            s.acquire().use { lease -> assertEquals(1L, lease.version) }
        }
    }

    @Test fun localCollectedDbIsNeverTouchedBySwapRollbackOrPrune() = temp { root ->
        val localDir = Files.createDirectory(root.resolve("local-collected"))
        val localDb = Files.write(localDir.resolve("local-observations.sqlite"), byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        val localHash = sha256(Files.readAllBytes(localDb))
        val localModified = Files.getLastModifiedTime(localDb)
        val storeRoot = Files.createDirectory(root.resolve("store"))
        store(storeRoot).use { s ->
            val v1 = bundle(1)
            assertEquals("switched", DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig, openEntry = open(v1)).getString("outcome"))
            val v2 = bundle(2, policy = policyBytes(2, maxLabels = 2048))
            assertEquals("switched", DictationEngineSwap.apply(s, v2.manifest.canonical(), v2.sig, openEntry = open(v2)).getString("outcome"))
            assertCommitted(s.rollbackPrevious())
            assertEquals(1, s.pruneObsolete())
            val policy = requireNotNull(Rank15EnginePolicy.parse(policyBytes(2)))
            assertTrue(policy.compatibleWithLocalDb(1))
            assertFalse(policy.compatibleWithLocalDb(2))
        }
        // The local collected DB is outside the OTA store and stays byte-for-byte untouched.
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), Files.readAllBytes(localDb))
        assertEquals(localHash, sha256(Files.readAllBytes(localDb)))
        assertEquals(localModified, Files.getLastModifiedTime(localDb))
        Files.list(localDir).use { st ->
            val names = st.map { it.fileName.toString() }.sorted().toList()
            assertEquals(listOf("local-observations.sqlite"), names)
        }
    }

    @Test fun deferredWhileLeasedAndResumesWhenIdle() = temp { root ->
        store(root).use { s ->
            val v1 = bundle(1)
            assertEquals("switched", DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig, openEntry = open(v1)).getString("outcome"))
            val v2 = bundle(2, policy = policyBytes(2))
            s.acquire().use {
                val deferred = DictationEngineSwap.apply(s, v2.manifest.canonical(), v2.sig) { _, _ ->
                    error("the idle check must run before any download")
                }
                assertEquals("deferred", deferred.getString("outcome"))
                assertEquals(RecognizerDataStore.State(1, 0, 1), s.current())
            }
            assertEquals("switched", DictationEngineSwap.apply(s, v2.manifest.canonical(), v2.sig, openEntry = open(v2)).getString("outcome"))
            assertEquals(RecognizerDataStore.State(2, 1, 2), s.current())
        }
    }

    @Test fun unconfirmedRollbackIsNotReportedAsRolledBack() {
        // The pointer write fails either before the rename (not applied) or after it (durability unknown).
        for (failAt in listOf("before_state_rename", "after_state_rename_before_fsync")) temp { root ->
            var failing = false
            store(root) { point -> if (failing && point == failAt) throw java.io.IOException("injected") }.use { s ->
                val v1 = bundle(1)
                val r = DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig,
                    smoke = { _, _ -> failing = true; false }, openEntry = open(v1))
                assertEquals(failAt, "rollback_unconfirmed", r.getString("outcome"))
            }
        }
    }

    /** Runs the device check path with a counting network: returns the result and the URLs that were asked for. */
    private fun check(openStore: () -> RecognizerDataStore?, b: Bundle, sig: ByteArray = b.sig,
                      served: Map<Kind, ByteArray> = b.bytes): Pair<JSONObject, List<String>> {
        val asked = ArrayList<String>()
        val r = DictationEngineOta.check(openStore,
            fetch = { url, _ -> asked += url; if (url.endsWith("manifest.bin")) b.manifest.canonical() else sig },
            openPayload = { url ->
                asked += url
                served.entries.first { url.endsWith(it.key.filename) }.value.inputStream()
            })
        return r to asked
    }

    @Test fun missingOrEmptyKeyRefusesBeforeAnyDownloadOrWrite() {
        val noKey: List<Pair<String, () -> InputStream?>> = listOf(
            "missing asset" to { throw java.io.FileNotFoundException("no such asset") },
            "null stream" to { null },
            "empty key" to { ByteArray(0).inputStream() },
        )
        for ((label, openKey) in noKey) temp { dir ->
            val root = dir.resolve("recognizer-data-v1")
            var rootAsked = false
            val (r, asked) = check({
                AndroidRecognizerData.openKeyed(openKey, { rootAsked = true; root },
                    { Rank15PublicCandidateBundle.load(oldBank.inputStream()) })
            }, bundle(1))
            assertEquals(label, "unavailable", r.getString("outcome"))
            assertEquals(label, emptyList<String>(), asked)
            assertFalse(label, rootAsked)
            Files.list(dir).use { assertEquals(label, 0L, it.count()) }
        }
    }

    @Test fun packagedKeyOpensTheStore() = temp { dir ->
        val root = dir.resolve("recognizer-data-v1")
        val opened = AndroidRecognizerData.openKeyed({ key.public.encoded.inputStream() }, { root },
            { Rank15PublicCandidateBundle.load(oldBank.inputStream()) })
        requireNotNull(opened).use { assertEquals(RecognizerDataStore.State(), it.current()) }
    }

    @Test fun wrongSignatureChangedBytesAndOlderVersionKeepTheCurrentEngine() = temp { root ->
        val v1 = bundle(1)
        val changedPolicy = v1.bytes + (Kind.RANK15_POLICY to policyBytes(9))
        fun builtInKept(label: String, b: Bundle, sig: ByteArray = b.sig, served: Map<Kind, ByteArray> = b.bytes,
                        payloadMayBeRead: Boolean = false) {
            val (r, asked) = check({ store(root) }, b, sig, served)
            assertEquals(label, "refused", r.getString("outcome"))
            if (!payloadMayBeRead) assertEquals(label, 2, asked.size) // manifest.bin and manifest.sig only
            store(root).use { assertEquals(label, RecognizerDataStore.State(), it.current()) }
            assertFalse(label, Files.exists(root.resolve("v${b.manifest.version}")))
        }
        builtInKept("wrong signature", v1, sign(v1.manifest, otherKey))
        builtInKept("right signature over a changed manifest", v1.copy(manifest = v1.manifest.copy(version = 3)))
        builtInKept("right signature over changed payload bytes", v1, served = changedPolicy, payloadMayBeRead = true)

        val v2 = bundle(2, policy = policyBytes(2))
        assertEquals("switched", check({ store(root) }, v2).first.getString("outcome"))
        val (older, asked) = check({ store(root) }, v1)
        assertEquals("uptodate", older.getString("outcome"))
        assertEquals(2, asked.size)
        store(root).use { assertEquals(RecognizerDataStore.State(2, 0, 2), it.current()) }
    }

    @Test fun lastCheckKeepsOnlyTheErrorKindNeverTheUrl() {
        val r = DictationEngineOta.check({ throw java.io.IOException("HTTP 404 for https://example.invalid/x") },
            { _, _ -> error("unused") }, { error("unused") })
        assertEquals("error", r.getString("outcome"))
        assertEquals("check failed: IOException", r.getString("reason"))
        temp { root ->
            val offline = DictationEngineOta.check({ store(root) },
                { url, _ -> throw java.net.UnknownHostException(url) }, { error("unused") })
            assertEquals("check failed: UnknownHostException", offline.getString("reason"))
            val http = DictationEngineOta.check({ store(root) },
                { url, _ -> throw DictationEngineOta.ChannelHttpException(404) }, { error("unused") })
            assertEquals("check failed: HTTP 404", http.getString("reason"))
        }
    }

    @Test fun legacyBankOnlyManifestStillSwitchesUsingDefaultProbe() = temp { root ->
        store(root).use { s ->
            val v1 = bundle(1, policy = null)
            val r = DictationEngineSwap.apply(s, v1.manifest.canonical(), v1.sig, openEntry = open(v1))
            assertEquals("switched", r.getString("outcome"))
            assertEquals(RecognizerDataStore.State(1, 0, 1), s.current())
        }
    }
}
