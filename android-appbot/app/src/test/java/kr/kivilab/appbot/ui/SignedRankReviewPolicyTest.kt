package kr.kivilab.appbot.ui
import kr.kivilab.appbot.ui.recognizerdata.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature

class SignedRankReviewPolicyTest {
    @Test fun signedNewBankHashNextLeaseRollbackOldMappingAndNoAutoAccept() {
        val old = Files.readAllBytes(PublicRankTestAssets.bank())
        val oldIndex = Files.readAllBytes(PublicRankTestAssets.index())
        val changed = old.copyOf()
        val code = (changed[20].toInt() and 255) or ((changed[21].toInt() and 255) shl 8)
        val a = code and 7; val b = (code ushr 3) and 7
        assertNotEquals(a,b)
        val next = (code and 63.inv()) or (a shl 3) or b
        changed[20] = next.toByte(); changed[21]=(next ushr 8).toByte()
        val original = Entry(Kind.RANK15_BANK,old.size.toLong(),sha256(old))
        val revised = Entry(Kind.RANK15_BANK,changed.size.toLong(),sha256(changed))
        assertNotEquals(original.sha256,revised.sha256)
        val idx1 = Entry(Kind.RANK15_INDEX,oldIndex.size.toLong(),sha256(oldIndex))
        val newIndex = SignedRankReviewPolicy.expectedIndex(revised)
        fun index(bytes: ByteArray) = Entry(Kind.RANK15_INDEX,bytes.size.toLong(),sha256(bytes))
        val m1=Manifest(1,1,1,listOf(original,idx1));val m2=Manifest(2,1,1,listOf(revised,index(newIndex)))
        val key = KeyPairGenerator.getInstance("EC").apply{initialize(256)}.generateKeyPair()
        fun sign(m:Manifest)=Signature.getInstance("SHA256withECDSA").run{initSign(key.private);update(m.canonical());sign()}
        val s1=sign(m1);val s2=sign(m2)
        val policy = SignedRankReviewPolicy { Rank15PublicCandidateBundle.load(old.inputStream()) }
        val formats = ApprovedRecognizerFormats(m1.entries.associateBy { it.kind },{false},{false}, true)
        val root = Files.createTempDirectory("rank-signed-revision")
        try {
            RecognizerDataStore(root,ManifestTrust(key.public,1,1,formats.allowed(),2_000_000),
                formats::validates,4_000_000,0,validateBundle=policy::validates).use { store ->
                assertCommitted(store.stage(m1,s1){if(it==Kind.RANK15_BANK)old.inputStream()else oldIndex.inputStream()})
                assertCommitted(store.activate(m1,s1))
                store.acquire().use { lease ->
                    assertEquals(original,lease.descriptor(Kind.RANK15_BANK))
                    assertCommitted(store.stage(m2,s2){if(it==Kind.RANK15_BANK)changed.inputStream()else newIndex.inputStream()})
                    assertRejected(store.activate(m2,s2))
                    assertArrayEquals(old,Files.readAllBytes(lease.file(Kind.RANK15_BANK)!!))
                }
                assertCommitted(store.activate(m2,s2))
                store.acquire().use { lease ->
                    assertEquals(revised,lease.descriptor(Kind.RANK15_BANK))
                    assertArrayEquals(changed,Files.readAllBytes(lease.file(Kind.RANK15_BANK)!!))
                    val loaded=policy.load(revised,lease.file(Kind.RANK15_BANK)!!)!!
                    assertEquals(619,loaded.labelCount);assertEquals(4770,loaded.observationCount)
                    assertTrue(loaded.reviewAlignedSequence(intArrayOf(next)).status.name in setOf("CANDIDATE_ONLY","SHORTLIST_OVERFLOW"))
                }
                val unsafe = newIndex.toString(Charsets.US_ASCII).replace("auto_accept\":0","auto_accept\":1").toByteArray()
                val m3=Manifest(3,1,1,listOf(revised,index(unsafe)))
                assertRejected(store.stage(m3,sign(m3)){if(it==Kind.RANK15_BANK)changed.inputStream()else unsafe.inputStream()})
                val broken=changed.copyOf();broken[14]=0;broken[15]=0
                val bad=Entry(Kind.RANK15_BANK,broken.size.toLong(),sha256(broken))
                val badIndex=SignedRankReviewPolicy.expectedIndex(bad)
                val m4=Manifest(4,1,1,listOf(bad,index(badIndex)))
                assertRejected(store.stage(m4,sign(m4)){if(it==Kind.RANK15_BANK)broken.inputStream()else badIndex.inputStream()})
                assertCommitted(store.rollback(m1,s1))
                store.acquire().use { assertEquals(original,it.descriptor(Kind.RANK15_BANK)) }
            }
        } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
}
