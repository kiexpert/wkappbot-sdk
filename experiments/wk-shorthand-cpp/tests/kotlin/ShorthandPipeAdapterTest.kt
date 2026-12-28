package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Host JVM (JUnit 4) contract tests for [ShorthandPipeAdapter] against the real
 * AppBot live-row contract sources compiled unchanged for this test:
 *   LocalCaptionPreview.kt, DictationLiveRows.kt, DictationFeedOrder.kt,
 *   DictationStatusTimeline.kt, CompactAcousticDisplayCodec.kt, LiveWordStream.kt,
 *   StreamRecognitionDiagnostics.kt, LiveLevelLift.kt
 * plus tests/kotlin/ContractStubs.kt for the two worker-graph types.
 *
 * Fixtures are the NDJSON rows emitted by the C++ pipe for the synthetic PCM
 * samples (lattice5_echo_on):
 *   pipe_train_clean.ndjson (25 rows), pipe_vowel_a170.ndjson (13 rows),
 *   pipe_train_tau140.ndjson (44 rows).
 */
class ShorthandPipeAdapterTest {

    private fun fixturesDir(): File {
        val dir = System.getProperty("wk.pipe.fixtures") ?: "experiments/wk-shorthand-cpp/tests/fixtures"
        return File(dir)
    }

    private fun fixture(name: String): List<String> {
        val f = File(fixturesDir(), name)
        assertTrue("fixture missing: ${f.absolutePath}", f.isFile)
        return f.readLines().filter { it.isNotBlank() }
    }

    private fun kindCounts(lines: List<String>): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (l in lines) {
            val r = ShorthandPipeAdapter.parse(l)
            assertNotNull("fixture line must parse: $l", r)
            val k = "${r!!.kind.wire}/${r.status.wire}"
            counts[k] = (counts[k] ?: 0) + 1
        }
        return counts
    }

    @Test fun trainCleanMapsEveryAcceptedSyllableToOneLiveRowAndEndsIt() {
        val lines = fixture("pipe_train_clean.ndjson")
        assertEquals(mapOf("syllable/active" to 24, "syllable/ended" to 1), kindCounts(lines))

        val adapter = ShorthandPipeAdapter()
        val applied = lines.dropLast(1).mapNotNull { adapter.accept(it) }
        assertEquals(24, applied.size)
        assertEquals(24, adapter.applied)
        assertEquals(0, adapter.ignored)
        assertEquals(0, adapter.dropped)

        val snap = adapter.snapshot()
        val rows = snap.displayRows()
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals("wk-shorthand", row.streamId)
        assertEquals("live:source:wk-shorthand", row.key)
        assertEquals(DictationLiveRows.SourceState.ACTIVE, row.sourceState)
        assertEquals("wk:syl:23", row.trackId)
        assertFalse(row.hasText)
        assertTrue(row.showProgress())
        assertEquals("", row.view.stable)
        assertEquals("", row.view.tentative)
        assertTrue(row.view.words.isEmpty())

        val progress = row.progress!!
        assertEquals(DictationLiveProgress.Stage.COLLECTING, progress.stage)
        assertEquals(8180 / 100, progress.tenths) // ts_ms 8180 -> tenths 81
        assertEquals("", progress.shorthand)
        val est = progress.estimatedSyllableFrames
        assertNotNull("measured interval must give a rhythm estimate", est)
        assertTrue(est!! in 5..23)
        assertEquals("추정 박자 ${est * 20}ms", DictationChatPresentation.rhythmLabel(progress))

        // The terminal row retires the live row through the contract's own projection.
        val ended = adapter.accept(lines.last())
        assertNotNull(ended)
        assertEquals(DictationLiveRows.SourceState.ENDED, ended!!.sourceState)
        assertTrue(ended.finished)
        assertEquals("wk:syl:23", ended.trackId)
        assertTrue(adapter.rows().isEmpty())
        assertTrue(adapter.snapshot().displayRows().isEmpty())
        assertTrue(adapter.snapshot().renderRows().isEmpty()) // no phantom progress slot
    }

    @Test fun vowelGhostRejectionsNeverChangeTheSingleLiveRow() {
        val lines = fixture("pipe_vowel_a170.ndjson")
        assertEquals(mapOf("syllable/active" to 1, "rejected/ignored" to 11, "syllable/ended" to 1), kindCounts(lines))

        val adapter = ShorthandPipeAdapter()
        val first = adapter.accept(lines.first())!!
        assertEquals("wk:syl:0", first.trackId)
        // One long vowel: there is no second syllable, so no measured interval -> no fake rhythm.
        assertNull(first.progress!!.estimatedSyllableFrames)
        assertNull(DictationChatPresentation.rhythmLabel(first.progress))

        // Every rejected ghost candidate (kind "rejected", status "ignored") leaves the row untouched.
        for (line in lines.drop(1).dropLast(1)) {
            assertNull(adapter.accept(line))
            assertEquals(listOf(first), adapter.rows())
        }
        assertEquals(11, adapter.ignored)
        assertEquals(0, adapter.dropped)
        assertEquals(1, adapter.applied)

        assertNotNull(adapter.accept(lines.last()))
        assertTrue(adapter.rows().isEmpty())
    }

    @Test fun tau140EchoSuppressedRowsNeverOpenOrStealARow() {
        val lines = fixture("pipe_train_tau140.ndjson")
        assertEquals(mapOf("syllable/active" to 24, "echo_suppressed/ignored" to 17,
            "tempo_hint/active" to 2, "syllable/ended" to 1), kindCounts(lines))

        val adapter = ShorthandPipeAdapter()
        for (line in lines) {
            val parsed = ShorthandPipeAdapter.parse(line)!!
            val before = adapter.rows()
            val result = adapter.accept(line)
            if (parsed.kind == ShorthandPipeAdapter.Kind.ECHO_SUPPRESSED) {
                assertTrue(parsed.echoSuppressed)
                assertEquals(ShorthandPipeAdapter.Status.IGNORED, parsed.status)
                assertNull(result)
                assertEquals("echo must not change the live row", before, adapter.rows())
            }
            if (parsed.kind == ShorthandPipeAdapter.Kind.REJECTED) fail("no rejected rows in this fixture")
        }
        assertEquals(17, adapter.ignored) // exactly the 17 echo-suppressed rows
        assertEquals(27, adapter.applied)  // 24 accepted + 2 tempo hints + 1 ended
        assertEquals(0, adapter.dropped)
        assertEquals(0, adapter.rows().size)
    }

    @Test fun tempoHintsRefreshTheRhythmEstimateInsideTheDisplayRange() {
        val lines = fixture("pipe_train_tau140.ndjson")
        val adapter = ShorthandPipeAdapter()
        val hints = lines.filter { ShorthandPipeAdapter.parse(it)!!.kind == ShorthandPipeAdapter.Kind.TEMPO_HINT }
            .map { ShorthandPipeAdapter.parse(it)!! }
        assertEquals(listOf(0.700, -0.375), hints.map { it.tempoDelta })

        var firstHintRow: DictationLiveRows.Row? = null
        var secondHintRow: DictationLiveRows.Row? = null
        for (line in lines) {
            val r = ShorthandPipeAdapter.parse(line)!!
            val out = adapter.accept(line)
            if (r.seq == hints[0].seq) {
                firstHintRow = out
                // 320 ms measured interval (16 frames) / 1.7 = 9 frames -> displayed by rhythmLabel.
                assertEquals(9, out?.progress?.estimatedSyllableFrames)
                assertEquals("추정 박자 180ms", DictationChatPresentation.rhythmLabel(out!!.progress))
            }
            if (r.seq == hints[1].seq) {
                secondHintRow = out
                // 16 frames / 0.625 = 26 frames leaves the 5..23 display range -> null, not a fake label.
                assertNotNull(out)
                assertNull(out!!.progress!!.estimatedSyllableFrames)
                assertNull(DictationChatPresentation.rhythmLabel(out.progress))
            }
            val est = adapter.rows().firstOrNull()?.progress?.estimatedSyllableFrames
            if (est != null) assertTrue("estimate must stay in 5..23, was $est", est in 5..23)
        }
        assertNotNull(firstHintRow)
        assertNotNull(secondHintRow)
    }

    @Test fun staleDuplicateAndOutOfOrderRowsAreDropped() {
        val lines = fixture("pipe_train_clean.ndjson")
        val adapter = ShorthandPipeAdapter()
        assertNotNull(adapter.accept(lines[0]))
        assertNotNull(adapter.accept(lines[1]))
        val snapshotBefore = adapter.rows()
        // Same seq again (replay) and an older seq: both stale.
        assertNull(adapter.accept(lines[1]))
        assertNull(adapter.accept(lines[0]))
        assertEquals(2, adapter.dropped)
        assertEquals(snapshotBefore, adapter.rows())
        assertEquals(1L, adapter.lastSeqOf("wk-shorthand"))
        // A newer row is still accepted after the stale ones were dropped.
        assertNotNull(adapter.accept(lines[2]))
        assertEquals(2L, adapter.lastSeqOf("wk-shorthand"))
    }

    @Test fun malformedOrOutOfContractLinesAreDroppedWithoutBreakingTheStream() {
        val good = "{\"seq\":0,\"ts_ms\":340,\"source\":\"wk-shorthand\",\"kind\":\"syllable\"," +
            "\"track_id\":\"wk:syl:0\",\"echo_suppressed\":false,\"tempo_delta\":0.000,\"status\":\"active\"}"
        val adapter = ShorthandPipeAdapter()
        val junk = listOf(
            "",
            "not json",
            "{}",
            "[1,2,3]",
            // missing a key
            good.replace(",\"status\":\"active\"", ""),
            // extra key
            good.replace("}", ",\"pcm\":\"AAAA\"}"),
            // wrong echo flag for a syllable
            good.replace("\"echo_suppressed\":false", "\"echo_suppressed\":true"),
            // unknown kind / status
            good.replace("\"kind\":\"syllable\"", "\"kind\":\"word\""),
            good.replace("\"status\":\"active\"", "\"status\":\"live\""),
            // syllable without track id
            good.replace("\"track_id\":\"wk:syl:0\"", "\"track_id\":null"),
            // syllable carrying a tempo delta
            good.replace("\"tempo_delta\":0.000", "\"tempo_delta\":0.250"),
            // tempo hint that claims a track id / zero delta
            "{\"seq\":0,\"ts_ms\":100,\"source\":\"wk-shorthand\",\"kind\":\"tempo_hint\"," +
                "\"track_id\":\"wk:syl:0\",\"echo_suppressed\":false,\"tempo_delta\":0.500,\"status\":\"active\"}",
            "{\"seq\":0,\"ts_ms\":100,\"source\":\"wk-shorthand\",\"kind\":\"tempo_hint\"," +
                "\"track_id\":null,\"echo_suppressed\":false,\"tempo_delta\":0.000,\"status\":\"active\"}",
            // rejected row that is not ignored
            "{\"seq\":0,\"ts_ms\":100,\"source\":\"wk-shorthand\",\"kind\":\"rejected\"," +
                "\"track_id\":\"wk:syl:1\",\"echo_suppressed\":false,\"tempo_delta\":0.000,\"status\":\"active\"}",
            // source with a space / control character is not a producer id
            good.replace("\"source\":\"wk-shorthand\"", "\"source\":\"kim ki il\""),
            // negative time / non-numeric seq
            good.replace("\"ts_ms\":340", "\"ts_ms\":-1"),
            good.replace("\"seq\":0", "\"seq\":\"zero\""),
            // nested value
            "{\"seq\":0,\"ts_ms\":340,\"source\":\"wk-shorthand\",\"kind\":\"syllable\"," +
                "\"track_id\":{\"id\":0},\"echo_suppressed\":false,\"tempo_delta\":0.000,\"status\":\"active\"}",
            // NaN is not a JSON number
            good.replace("\"tempo_delta\":0.000", "\"tempo_delta\":NaN")
        )
        for (j in junk) assertNull("must drop: $j", adapter.accept(j))
        assertEquals(junk.size, adapter.dropped)
        assertEquals(0, adapter.applied)
        assertTrue(adapter.rows().isEmpty())
        // The stream is still healthy afterwards.
        assertNotNull(adapter.accept(good))
        assertEquals(1, adapter.rows().size)
    }

    @Test fun tempoHintScalesTheMeasuredIntervalForTheNextEstimate() {
        val adapter = ShorthandPipeAdapter()
        fun syl(seq: Long, ts: Long) = "{\"seq\":$seq,\"ts_ms\":$ts,\"source\":\"wk-shorthand\"," +
            "\"kind\":\"syllable\",\"track_id\":\"wk:syl:$seq\",\"echo_suppressed\":false," +
            "\"tempo_delta\":0.000,\"status\":\"active\"}"
        fun hint(seq: Long, ts: Long, delta: String) = "{\"seq\":$seq,\"ts_ms\":$ts,\"source\":\"wk-shorthand\"," +
            "\"kind\":\"tempo_hint\",\"track_id\":null,\"echo_suppressed\":false," +
            "\"tempo_delta\":$delta,\"status\":\"active\"}"
        adapter.accept(syl(0, 0))
        assertNull(adapter.rows().single().progress!!.estimatedSyllableFrames) // first syllable: no interval yet
        adapter.accept(syl(1, 400)) // 400 ms / 20 = 20 frames
        assertEquals(20, adapter.rows().single().progress!!.estimatedSyllableFrames)
        // Faster by 50%: 20 / 1.5 = 13 frames.
        val hinted = adapter.accept(hint(2, 420, "0.500"))
        assertEquals(13, hinted!!.progress!!.estimatedSyllableFrames)
        assertEquals("추정 박자 260ms", DictationChatPresentation.rhythmLabel(hinted.progress))
        // The next accepted syllable's own measured interval replaces the hint (260 ms -> 13 frames).
        adapter.accept(syl(3, 660))
        assertEquals(13, adapter.rows().single().progress!!.estimatedSyllableFrames)
        // A hint without an active row is ignored, never opens a row.
        val empty = ShorthandPipeAdapter()
        assertNull(empty.accept(hint(10, 100, "0.500")))
        assertTrue(empty.rows().isEmpty())
        assertEquals(1, empty.ignored)
    }

    @Test fun twoGenuineSourcesKeepSeparateKeyedRowsInInsertionOrder() {
        val adapter = ShorthandPipeAdapter()
        val a = "{\"seq\":0,\"ts_ms\":200,\"source\":\"wk-shorthand-a\",\"kind\":\"syllable\"," +
            "\"track_id\":\"wk:syl:10\",\"echo_suppressed\":false,\"tempo_delta\":0.000,\"status\":\"active\"}"
        val b = "{\"seq\":0,\"ts_ms\":260,\"source\":\"wk-shorthand-b\",\"kind\":\"syllable\"," +
            "\"track_id\":\"wk:syl:20\",\"echo_suppressed\":false,\"tempo_delta\":0.000,\"status\":\"active\"}"
        val a2 = "{\"seq\":1,\"ts_ms\":520,\"source\":\"wk-shorthand-a\",\"kind\":\"syllable\"," +
            "\"track_id\":\"wk:syl:11\",\"echo_suppressed\":false,\"tempo_delta\":0.000,\"status\":\"active\"}"
        assertNotNull(adapter.accept(a))
        assertNotNull(adapter.accept(b))
        assertNotNull(adapter.accept(a2))
        val rows = adapter.snapshot().displayRows()
        assertEquals(2, rows.size)
        assertEquals(listOf("live:source:wk-shorthand-a", "live:source:wk-shorthand-b"), rows.map { it.key })
        assertEquals("wk:syl:11", rows[0].trackId)
        assertEquals("wk:syl:20", rows[1].trackId)
        assertEquals("wk-shorthand-a", rows[0].streamId)
        assertEquals("wk-shorthand-b", rows[1].streamId)
    }

    @Test fun snapshotIsTheExistingImmutableProviderSeam() {
        val lines = fixture("pipe_train_clean.ndjson")
        val adapter = ShorthandPipeAdapter()
        for (i in 0 until 5) adapter.accept(lines[i])
        val snap = adapter.snapshot()
        assertEquals(1, snap.displayRows().size)
        assertNull(snap.displayProgress())
        assertFalse(snap.showProgressSlot())
        val row = adapter.rows().single()
        assertTrue(snap.displayRows().contains(row))
        // Session-local display alias comes from the contract's own UnknownAliases projection.
        val aliased = DictationLiveRows.UnknownAliases().project(snap)
        assertEquals(1, aliased.single().unknownOrdinal)
        assertNotNull(aliased.single().displayProgress()) // progress carries ts_ms -> tenths, no text
        assertTrue(aliased.single().showProgress())
        // attachedAcoustic stays null: this pipe has no glyph shorthand and never invents one.
        assertNull(DictationChatPresentation.attachedAcoustic(aliased.single()))
        // The display alias keeps the provider row identity untouched.
        assertEquals("wk:syl:4", aliased.single().trackId)
        assertEquals("live:source:wk-shorthand", aliased.single().key)
    }

    @Test fun parseRoundTripsEveryFixtureRowAndKeepsTheEightKeys() {
        var total = 0
        for (name in listOf("pipe_train_clean.ndjson", "pipe_vowel_a170.ndjson", "pipe_train_tau140.ndjson")) {
            for (line in fixture(name)) {
                val r = ShorthandPipeAdapter.parse(line)!!
                assertEquals("wk-shorthand", r.source)
                assertEquals(r.echoSuppressed, r.kind == ShorthandPipeAdapter.Kind.ECHO_SUPPRESSED)
                if (r.kind == ShorthandPipeAdapter.Kind.TEMPO_HINT) assertEquals(ShorthandPipeAdapter.Status.ACTIVE, r.status)
                ++total
            }
        }
        assertEquals(82, total)
    }

    @Test fun resetClearsTheStreamState() {
        val lines = fixture("pipe_train_clean.ndjson")
        val adapter = ShorthandPipeAdapter()
        for (i in 0 until 4) adapter.accept(lines[i])
        assertEquals(1, adapter.rows().size)
        adapter.reset()
        assertEquals(-1L, adapter.lastSeqOf("wk-shorthand"))
        assertEquals(0, adapter.applied)
        assertTrue(adapter.rows().isEmpty())
        // seq restarts at 0 for a new stream, just like the C++ pipe reset.
        assertNotNull(adapter.accept(lines[0]))
        assertEquals(1, adapter.rows().size)
    }

    private fun fail(message: String): Nothing {
        org.junit.Assert.fail(message)
        throw AssertionError(message)
    }
}
