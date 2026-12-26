package kr.kivilab.appbot.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class FinalsPublicExperimentalBundleTest {
    private fun asset() = File("src/main/assets/" + FinalsPublicExperimentalBundle.ASSET_PATH).readBytes()
    private fun load(b: ByteArray) = FinalsPublicExperimentalBundle.load(ByteArrayInputStream(b))
    @Test fun everyReferenceExactlyReconstructed() {
        val bank = requireNotNull(load(asset()))
        assertEquals(10773, bank.labelCount); assertEquals(64638, bank.referenceCount)
        assertEquals(23750, bank.featureCount); assertEquals(23758, bank.pcmCount)
        val md = MessageDigest.getInstance("SHA-256")
        md.update("WKFinalLinkRowsV1\u0000".toByteArray(Charsets.US_ASCII))
        fun field(x: ByteArray) { md.update(ByteBuffer.allocate(4).putInt(x.size).array()); md.update(x) }
        fun field(x: Int) = field(ByteBuffer.allocate(8).putLong(x.toLong()).array())
        fun field(x: String) = field(x.toByteArray(Charsets.UTF_8))
        var count = 0
        for (cp in 0xac00..0xd7a3) {
            for (mode in FinalsPublicExperimentalBundle.Mode.entries) for (rate in FinalsPublicExperimentalBundle.Rate.entries) {
                val r = bank.referenceFor(cp.toChar(), mode, rate)
                if ((cp-0xac00)%28 == 0) { assertNull(r); continue }
                requireNotNull(r)
                assertFalse(r.autoAccept || r.humanConfirmed); assertTrue(r.experimental)
                field(cp); field(mode.wire); field(rate.wire); field(r.sourceBatch); field(r.basePcmSha256); field(r.pcmSha256)
                field(r.samples); field(r.rank15Bytes); field(r.rank15Sha256); field(r.onsetPacked); field(r.onsetSha256)
                assertTrue(r.rank15().size in 1..128); count++
            }
        }
        assertEquals(bank.referenceCount,count)
        assertEquals(FinalsPublicExperimentalBundle.LOGICAL_ROWS_SHA256, md.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
    }
    @Test fun corruptionTruncationAndOverlongRejected() {
        val bytes = asset(); assertNull(load(bytes.copyOf(bytes.size-1))); assertNull(load(bytes+byteArrayOf(0)))
        bytes[100] = (bytes[100].toInt() xor 1).toByte(); assertNull(load(bytes))
    }
    @Test fun invalidOrNoFinalNotInventedAndReferenceCopyCannotMutateBank() {
        val b = requireNotNull(load(asset())); val m=FinalsPublicExperimentalBundle.Mode.NORMAL; val r=FinalsPublicExperimentalBundle.Rate.NORMAL
        assertNull(b.referenceFor('가',m,r)); assertNull(b.referenceFor('A',m,r))
        val x=requireNotNull(b.referenceFor('각',m,r));val original=x.rank15Bytes.copyOf();x.rank15Bytes.fill(0);x.onsetPacked.fill(0)
        assertArrayEquals(original,requireNotNull(b.referenceFor('각',m,r)).rank15Bytes)
    }
}
