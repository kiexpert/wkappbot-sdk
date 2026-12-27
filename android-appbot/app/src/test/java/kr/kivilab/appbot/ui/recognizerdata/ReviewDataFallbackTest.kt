package kr.kivilab.appbot.ui.recognizerdata

import kr.kivilab.appbot.ui.Rank15PublicCandidateBundle
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException

class ReviewDataFallbackTest {
    private fun legacy() = Rank15PublicCandidateBundle.load(Files.newInputStream(PublicRankTestAssets.bank()))
    @Test fun defaultNeverTouchesOverlayAndUsesActualBundledParser() {
        val result = ReviewDataFallback.load(false,{error("overlay must not open")},::legacy)!!
        assertEquals(619,result.labelCount);assertEquals(4770,result.observationCount)
    }
    @Test fun unavailableKeyOrDeniedDeviceOrInvalidFormatFallsBackToLegacy() {
        for (bad in listOf<() -> Rank15PublicCandidateBundle?>(
            { RecognizerDataTrustRoot.fromPackagedAsset { null }; null },
            { throw SecurityException("synthetic storage denied") },
            { throw IOException("synthetic read failure") },
            { throw UnsupportedOperationException("synthetic filesystem unsupported") },
            { throw IllegalStateException("synthetic corrupt state") },
            { throw IllegalArgumentException("synthetic incompatible format") }
        )) {
            val r = ReviewDataFallback.load(true,bad,::legacy)!!
            assertEquals(619,r.labelCount);assertEquals(4770,r.observationCount)
        }
    }
    @Test fun unavailableLegacyReturnsNullButCancellationIsNotSwallowed() {
        assertNull(ReviewDataFallback.load<Rank15PublicCandidateBundle>(true,{null},{throw SecurityException()}))
        assertTrue(runCatching { ReviewDataFallback.load(true,{throw CancellationException()},::legacy) }.exceptionOrNull() is CancellationException)
    }
    @Test fun trustAndOverlayNeverSwallowCancellationOrVmErrors() {
        for (failure in listOf(CancellationException("cancel"), AssertionError("fatal"))) {
            val root = runCatching { RecognizerDataTrustRoot.fromPackagedAsset { throw failure } }.exceptionOrNull()
            assertSame(failure,root)
            val overlay = runCatching { ReviewDataFallback.load(true,{throw failure},::legacy) }.exceptionOrNull()
            assertSame(failure,overlay)
            val storeBoundary = runCatching { expectedDataOrNull<Int> { throw failure } }.exceptionOrNull()
            assertSame(failure,storeBoundary)
        }
        assertNull(RecognizerDataTrustRoot.fromPackagedAsset { throw IOException("missing") })
        assertNull(RecognizerDataTrustRoot.fromPackagedAsset { throw SecurityException("denied") })
    }

    @Test fun cancellationInActualRankParserDoesNotFallback() {
        val cancelled = CancellationException("cancelled")
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw cancelled
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw cancelled
        }
        assertSame(cancelled,runCatching { Rank15PublicCandidateBundle.load(input) }.exceptionOrNull())
        for (interruption in listOf(java.nio.channels.ClosedByInterruptException(),
            java.nio.channels.FileLockInterruptionException(), java.io.InterruptedIOException("synthetic interrupt"))) {
            assertSame(interruption,runCatching { expectedDataOrNull<Int> { throw interruption } }.exceptionOrNull())
            assertSame(interruption,runCatching { RecognizerDataTrustRoot.fromPackagedAsset { throw interruption } }.exceptionOrNull())
            assertSame(interruption,runCatching { ReviewDataFallback.load(true,{throw interruption},::legacy) }.exceptionOrNull())
            val interruptedInput = object : java.io.InputStream() {
                override fun read(): Int = throw interruption
                override fun read(b: ByteArray, off: Int, len: Int): Int = throw interruption
            }
            assertSame(interruption,runCatching { Rank15PublicCandidateBundle.load(interruptedInput) }.exceptionOrNull())
        }
    }

}
