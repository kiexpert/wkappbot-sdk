package kr.kivilab.appbot.ui

/**
 * Pure-token utterance → Hangul syllables for the shipped `wkhush_only` dictation path.
 *
 * The decoder takes the utterance PCM the recognizer already holds, finds the syllable span
 * onsets with the same native WkHush tracker the capture path uses, extracts each span's 15-bit
 * Rank15 codes with the same extractor (`WkHushRank15Capture.extract`), and asks the loaded
 * decoder engine ([WkhushDecoderEngine], the private core library) for one syllable per span.
 * No external ASR, sentence LM, dictionary or corrector is called; a span without a decoded
 * label contributes nothing. The returned text is Hangul syllables only.
 */
internal class WkhushUtteranceDecoder(
    private val engine: WkhushDecoderEngine,
    private val extractor: SpanExtractor,
) : AutoCloseable {
    /** Ordered Rank15 span codes of the PCM prefix `[0, count)`. */
    interface SpanExtractor : AutoCloseable {
        fun extractSpans(pcm: ShortArray, count: Int): List<IntArray>
        override fun close() = Unit
    }

    /**
     * Decodes the utterance prefix into Hangul syllables. Returns an empty string when no span
     * produced a syllable; never throws for a decode refusal (the span is dropped and counted).
     * [final] true is the archived sentence decode and moves the final counters; false is a live
     * preview and only moves the separate preview counter (a preview re-reads the same audio).
     */
    fun decodeUtterance(pcm: ShortArray, count: Int, final: Boolean = true): String {
        val length = minOf(count, pcm.size)
        if (length < MIN_SAMPLES) return ""
        val spans = try {
            extractor.extractSpans(pcm, length)
        } catch (_: RuntimeException) {
            return ""
        } catch (_: LinkageError) {
            return ""
        }
        if (spans.isEmpty()) return ""
        val text = StringBuilder()
        var decoded = 0
        var blank = 0
        var tied = 0
        var exact = 0
        for (codes in spans) {
            val result = try {
                engine.decodeSpan(codes)
            } catch (_: WkhushDecoderContract.Refusal) {
                continue
            }
            val label = result.label
            if (label != null) { text.append(label); decoded++ } else blank++
            if (result.topTied) tied++
            if (result.exact) exact++
        }
        if (final) WkhushDecoderStatus.recordFinal(decoded, blank, tied, exact)
        else WkhushDecoderStatus.recordPreview(decoded)
        if (text.isEmpty()) return ""
        return WkhushDecoderContract.uiTextOrNull(text.toString()) ?: ""
    }

    override fun close() {
        runCatching { extractor.close() }
    }

    /**
     * Production extractor: one reusable native tracker handle on the decoder worker thread.
     * Returns no spans when the native tracker library is unavailable (no crash, no fallback).
     */
    internal class NativeExtractor : SpanExtractor {
        private var tracker: WkHushCaptureTracker? = null
        private var closed = false
        private val frame = ShortArray(FRAME)
        private val records = LongArray(10)

        override fun extractSpans(pcm: ShortArray, count: Int): List<IntArray> {
            if (closed || count < MIN_SAMPLES) return emptyList()
            // One reopen retry: if the native tracker closed itself (reset/feed failure), the
            // utterance is retried once on a fresh handle instead of being dropped blank.
            var onsets: List<Long> = emptyList()
            for (attempt in 0 until 2) {
                val t = tracker ?: (WkHushCaptureTracker.open(null)?.also { tracker = it } ?: return emptyList())
                t.reset()
                val found = ArrayList<Long>()
                var failed = false
                var lastId = -1L
                var lastSpawned = -1L
                var offset = 0
                while (offset < count) {
                    val n = minOf(FRAME, count - offset)
                    val buf: ShortArray
                    if (offset == 0 && n == count) buf = pcm
                    else {
                        java.lang.System.arraycopy(pcm, offset, frame, 0, n)
                        buf = frame
                    }
                    val counts = t.feed(buf, n)
                    if (counts == null) {
                        // The native tracker closed itself on a failure; drop the handle and retry once.
                        tracker = null
                        t.close()
                        failed = true
                        break
                    }
                    if (counts.spawned != lastSpawned) {
                        val got = t.newestCandidates(records)
                        if (got < 0) {
                            tracker = null
                            t.close()
                            failed = true
                            break
                        }
                        for (i in 0 until got) {
                            val id = records[5 * i]
                            val born = records[5 * i + 1]
                            if (id <= lastId) continue
                            lastId = id
                            if (born >= 0 && born <= Long.MAX_VALUE / 16) found.add(born)
                        }
                        lastSpawned = counts.spawned
                    }
                    offset += n
                }
                if (!failed) { onsets = found; break }
                if (attempt == 1) return emptyList()
            }
            if (onsets.isEmpty()) return emptyList()
            val ordered = onsets.sorted()
            val spans = ArrayList<IntArray>(ordered.size)
            for (i in ordered.indices) {
                // Each span ends at the next onset (the learned syllable end); the last one
                // runs to the 128-frame ceiling or the utterance end.
                val next = if (i + 1 < ordered.size) ordered[i + 1] else -1L
                val codes = WkHushRank15Capture.extractSpan(pcm, count, ordered[i], next)
                if (codes.isNotEmpty()) spans.add(codes)
            }
            return spans
        }

        override fun close() {
            if (closed) return
            closed = true
            tracker?.close()
            tracker = null
        }

        private companion object {
            const val FRAME = 320
        }
    }

    private companion object {
        /** One 512-sample sketch frame (32 ms): shorter audio cannot carry a span code. */
        const val MIN_SAMPLES = 512
    }
}
