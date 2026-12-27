package kr.kivilab.appbot.ui.recognizerdata

import kr.kivilab.appbot.ui.Rank15PublicCandidateBundle
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature

class ApprovedRecognizerFormatsTest {
    @Test fun noTrustMeansDisabledAndOnlyExactP256Accepted() {
        assertNull(RecognizerDataTrustRoot.fromPackagedAsset { null })
        assertNull(RecognizerDataTrustRoot.fromPackagedAsset { byteArrayOf(1,2,3).inputStream() })
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        assertArrayEquals(key.public.encoded,RecognizerDataTrustRoot.fromPackagedAsset { key.public.encoded.inputStream() }!!.encoded)
        val wrongCurve = KeyPairGenerator.getInstance("EC").apply { initialize(384) }.generateKeyPair()
        assertNull(RecognizerDataTrustRoot.fromPackagedAsset { wrongCurve.public.encoded.inputStream() })
    }
    @Test fun exactExistingRankLoaderWorksFromLeasedOverlayOnly() {
        val bank = PublicRankTestAssets.bank()
        val index = PublicRankTestAssets.index()
        val b = Files.readAllBytes(bank); val i = Files.readAllBytes(index)
        val entries = listOf(Entry(Kind.RANK15_BANK, b.size.toLong(), sha256(b)),
            Entry(Kind.RANK15_INDEX,i.size.toLong(),sha256(i)))
        val formats = ApprovedRecognizerFormats(entries.associateBy { it.kind },
            { Rank15PublicCandidateBundle.load(Files.newInputStream(it)) != null }, { false })
        assertTrue(formats.validates(Kind.RANK15_BANK,bank))
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val m = Manifest(1,1,1,entries)
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private);update(m.canonical());sign() }
        val root = Files.createTempDirectory("recognizer-overlay")
        try {
            RecognizerDataStore(root,ManifestTrust(pair.public,1,1,formats.allowed(),1_000_000),
                formats::validates,2_000_000,0, validateBundle = kr.kivilab.appbot.ui.SignedRankReviewPolicy { Rank15PublicCandidateBundle.load(b.inputStream()) }::validates).use { s ->
                assertCommitted(s.stage(m,sig){ if(it==Kind.RANK15_BANK) b.inputStream() else i.inputStream() })
                assertCommitted(s.activate(m,sig))
                val lease = s.acquire()
                val before = Rank15PublicCandidateBundle.load(Files.newInputStream(bank))!!
                val after = Rank15PublicCandidateBundle.load(Files.newInputStream(lease.file(Kind.RANK15_BANK)!!))!!
                assertEquals(619,after.labelCount)
                assertEquals(4770,after.observationCount)
                assertEquals(before.labelFor('가'),after.labelFor('가'))
                assertRejected(s.rollback(null,null))
                assertNull(lease.file(Kind.ASR))
                lease.close()
                assertTrue(runCatching { lease.file(Kind.RANK15_BANK) }.isFailure)
                assertCommitted(s.rollback(null,null))
                s.acquire().use { assertEquals(0L,it.version);assertNull(it.file(Kind.RANK15_BANK)) }
            }
        } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    @Test fun newSignedButUnapprovedTuningAndBankCannotPassCompatibility() {
        val b = byteArrayOf(1,2,3)
        val entry = Entry(Kind.TUNING,b.size.toLong(),sha256(b))
        val p = Files.createTempFile("unapproved-tune","bin")
        try {
            Files.write(p,b)
            val formats = ApprovedRecognizerFormats(mapOf(Kind.TUNING to entry),{true},{true})
            assertFalse(formats.validates(Kind.TUNING,p))
            assertFalse(formats.validates(Kind.RANK15_BANK,p))
        } finally { Files.deleteIfExists(p) }
    }
}
