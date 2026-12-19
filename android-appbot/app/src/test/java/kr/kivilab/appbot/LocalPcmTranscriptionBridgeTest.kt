package kr.kivilab.appbot

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocalPcmTranscriptionBridgeTest {
    private class Reader(private val read: (ShortArray) -> Int) : LocalPcmTranscriptionBridge.Reader {
        var closeCount = 0
        var cancelCount = 0
        var onCancel: () -> Unit = {}
        var onClose: () -> Unit = {}
        override fun readInto(samples: ShortArray) = read(samples)
        override fun cancelRead() { cancelCount++; onCancel() }
        override fun close() { closeCount++; onClose() }
    }

    private class Decoder(
        private val consume: (ShortArray, Int, Int) -> LocalPcmTranscriptionBridge.Segment?,
    ) : LocalPcmTranscriptionBridge.Decoder {
        var closeCount = 0
        override fun accept(samples: ShortArray, sampleCount: Int, sampleRateHz: Int) =
            consume(samples, sampleCount, sampleRateHz)
        override fun close() { closeCount++ }
    }

    @Test fun oneFixedFrameIsReusedAndWipedBeforeEachReadAndAtShutdown() {
        val flow = mutableListOf<String>()
        lateinit var borrowed: ShortArray
        var calls = 0
        val reader = Reader { frame ->
            assertEquals(320, frame.size)
            assertTrue(frame.all { it == 0.toShort() })
            if (calls > 0) assertSame(borrowed, frame)
            borrowed = frame
            flow += "read"
            if (calls++ < 2) { frame[0] = 9; 1 } else -1
        }
        val emitted = mutableListOf<LocalPcmTranscriptionBridge.Segment>()
        val decoder = Decoder { samples, count, hz ->
            flow += "decode"
            assertSame(borrowed, samples)
            assertEquals(16_000, hz)
            assertEquals(1, count)
            assertEquals(9, samples[0].toInt())
            LocalPcmTranscriptionBridge.Segment(0, "synthetic", calls == 2)
        }
        val bridge = LocalPcmTranscriptionBridge(reader, decoder, {
            assertTrue(borrowed.all { sample -> sample == 0.toShort() })
            flow += "publish"
            emitted += it
        }, 100) { 0 }
        assertEquals(LocalPcmTranscriptionBridge.End.END_OF_INPUT, bridge.run().end)
        assertEquals(listOf("read", "decode", "publish", "read", "decode", "publish", "read"), flow)
        assertEquals(listOf(false, true), emitted.map { it.isFinal })
        assertFalse(emitted.toString().contains("synthetic"))
        assertTrue(borrowed.all { it == 0.toShort() })
        assertEquals(1, reader.closeCount)
        assertEquals(1, decoder.closeCount)
        assertThrows(IllegalStateException::class.java) { bridge.run() }
    }

    @Test fun stopBeforeStartNeitherReadsNorPublishesAndReleasesBoth() {
        val reader = Reader { error("should not read") }
        val decoder = Decoder { _, _, _ -> error("should not decode") }
        val bridge = LocalPcmTranscriptionBridge(reader, decoder, { error("should not publish") }, 100)
        bridge.requestStop()
        bridge.requestStop()
        assertEquals(LocalPcmTranscriptionBridge.Result(LocalPcmTranscriptionBridge.End.STOPPED, true), bridge.run())
        assertEquals(1, reader.cancelCount)
        assertEquals(1, reader.closeCount)
        assertEquals(1, decoder.closeCount)
    }

    @Test fun stopUnblocksCaptureAndWipesEvenAnAbortedRead() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        lateinit var borrowed: ShortArray
        val reader = Reader { frame ->
            borrowed = frame
            frame[0] = 123
            entered.countDown()
            check(cancelled.await(2, TimeUnit.SECONDS))
            1
        }.apply { onCancel = { cancelled.countDown() } }
        val decoder = Decoder { _, _, _ -> error("stop must not decode") }
        val bridge = LocalPcmTranscriptionBridge(reader, decoder, { error("stop must not publish") }, 100)
        val thread = Executors.newSingleThreadExecutor()
        try {
            val outcome = thread.submit<LocalPcmTranscriptionBridge.Result> { bridge.run() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            bridge.requestStop()
            assertEquals(LocalPcmTranscriptionBridge.Result(LocalPcmTranscriptionBridge.End.STOPPED, true),
                outcome.get(2, TimeUnit.SECONDS))
            assertTrue(borrowed.all { it == 0.toShort() })
        } finally { thread.shutdownNow() }
    }

    @Test fun stopDuringInferenceDoesNotPublishItsDelayedResult() {
        val entered = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val reader = Reader { it[0] = 1; 1 }
        val decoder = Decoder { _, _, _ ->
            entered.countDown()
            check(returned.await(2, TimeUnit.SECONDS))
            LocalPcmTranscriptionBridge.Segment(0, "late synthetic result", true)
        }
        val bridge = LocalPcmTranscriptionBridge(reader, decoder, { error("late publish") }, 100) { 0 }
        val thread = Executors.newSingleThreadExecutor()
        try {
            val outcome = thread.submit<LocalPcmTranscriptionBridge.Result> { bridge.run() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            bridge.requestStop()
            returned.countDown()
            assertEquals(LocalPcmTranscriptionBridge.End.STOPPED, outcome.get(2, TimeUnit.SECONDS).end)
        } finally { thread.shutdownNow() }
    }

    @Test fun overslowDecoderStopsInsteadOfBufferingNewPcmOrSilentlyDroppingIt() {
        var reads = 0
        var nanos = 0L
        val reader = Reader { reads++; 1 }
        val decoder = Decoder { _, _, _ ->
            nanos = 101
            LocalPcmTranscriptionBridge.Segment(0, "out of budget", true)
        }
        val bridge = LocalPcmTranscriptionBridge(reader, decoder, { error("late publish") }, 100) { nanos }
        assertEquals(LocalPcmTranscriptionBridge.End.SLOW_DECODER, bridge.run().end)
        assertEquals(1, reads)
        assertEquals(1, decoder.closeCount)
    }

    @Test fun typedErrorsAreNonPrivateAndEitherResourceIsReleasedWhenOtherCloseFails() {
        val reader = Reader { 0 }.apply { onClose = { throw IOException("private fixture") } }
        val unused = Decoder { _, _, _ -> error("invalid sample count") }
        val unsupported = LocalPcmTranscriptionBridge(reader, unused, {}, 100) { 0 }.run()
        assertEquals(LocalPcmTranscriptionBridge.Result(LocalPcmTranscriptionBridge.End.CAPTURE_FAILED, false), unsupported)
        assertEquals(1, unused.closeCount)
        val decoderFails = LocalPcmTranscriptionBridge(Reader { 1 },
            Decoder { _, _, _ -> throw IOException("private fixture") }, {}, 100) { 0 }.run()
        assertEquals(LocalPcmTranscriptionBridge.End.DECODER_FAILED, decoderFails.end)
        assertFalse(decoderFails.toString().contains("private fixture"))
        val outputFails = LocalPcmTranscriptionBridge(Reader { 1 }, Decoder { _, _, _ ->
            LocalPcmTranscriptionBridge.Segment(0, "test", true)
        }, { throw IOException("private fixture") }, 100) { 0 }.run()
        assertEquals(LocalPcmTranscriptionBridge.End.OUTPUT_FAILED, outputFails.end)
    }
}
