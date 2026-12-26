package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.OfflineDictationPipeline.Observation
import kr.kivilab.appbot.ui.OfflineDictationPipeline.Outcome
import kr.kivilab.appbot.ui.OfflineDictationResults.Evidence.*
import org.junit.Assert.*
import org.junit.Test

class OfflineDictationPipelineTest {
    private val rows = mutableListOf<Pair<String, Boolean>>()
    private var failures = 0
    private val results = OfflineDictationResults(sink = { _, _, _, text, eligible ->
        if (failures > 0) {
            failures--
            OfflineDictationResults.Write.TEMPORARILY_UNAVAILABLE
        } else {
            rows.add(text to eligible)
            OfflineDictationResults.Write.INSERTED
        }
    })
    private val lifecycle = DictationCaptureLifecycle(results)
    private var active = true
    private var frames = 1
    private var resets = 0
    private var allowed = true
    private var duringDecode: () -> Unit = {}
    private var next: Observation = Observation.None
    private val timing = DictationWorkerTiming()
    private val worker = OfflineDictationPipeline(
        results, lifecycle, lifecycle.start(true, true, true, true)!!,
        object : LocalPcmCapture.Source {
            override fun read(buffer: ShortArray): Int { buffer[0] = 1200; return frames }
            override fun activeDeviceId(): Int? = if (active) 9 else null
            override fun close() = Unit
        },
        { allowed },
        object : OfflineDictationPipeline.Recognizer {
            override fun acceptPcm16(pcm: ShortArray, length: Int): Observation {
                assertEquals(1200, pcm[0].toInt())
                assertEquals(1, length)
                duringDecode()
                return next
            }
            override fun reset() { resets++; next = Observation.None }
        },
        workerTiming = timing,
    )

    @Test fun partialsAndUnsupportedGuessDoNotWriteButFinalsPreserveEligibility() {
        next = Observation.Partial("이번 정류장은")
        assertEquals(Outcome.PREVIEW, worker.advance())
        assertNotNull(worker.currentPreview())
        next = Observation.Endpoint("예측 정류장", UNVERIFIED)
        assertEquals(Outcome.QUIET, worker.advance())
        assertNull(worker.currentPreview())
        assertTrue(rows.isEmpty())
        assertEquals(0L, timing.snapshot().archive.count)
        next = Observation.Endpoint("이번 정류장은 별빛공원입니다.", CONFIRMED_CAPTION)
        assertEquals(Outcome.ARCHIVED, worker.advance())
        next = Observation.Endpoint("다음 정류장은 잘 안 들림", CONFIRMED_REVIEW)
        assertEquals(Outcome.ARCHIVED, worker.advance())
        assertEquals(listOf("이번 정류장은 별빛공원입니다." to true, "다음 정류장은 잘 안 들림" to false), rows)
    }

    @Test fun zeroLengthKeepsContextButMutedInputAndStopClearIt() {
        next = Observation.Partial("이번 정류장은")
        assertEquals(Outcome.PREVIEW, worker.advance())
        frames = 0
        assertEquals(Outcome.QUIET, worker.advance())
        assertNotNull(worker.currentPreview())
        assertEquals(0, resets)
        active = false
        assertEquals(Outcome.QUIET, worker.advance())
        assertNull(worker.currentPreview())
        assertEquals(1, resets)
        active = true
        frames = 1
        assertEquals(Outcome.QUIET, worker.advance()) // old endpoint/partial does not reappear.
        allowed = false
        assertEquals(Outcome.CLOSED, worker.advance())
        assertEquals(2, resets)
        assertTrue(rows.isEmpty())
    }

    @Test fun revocationWhileDecodingDropsTheFinal() {
        duringDecode = { allowed = false }
        next = Observation.Endpoint("저장하면 안 됨", CONFIRMED_CAPTION)
        assertEquals(Outcome.CLOSED, worker.advance())
        assertTrue(rows.isEmpty())
        assertEquals(0L, timing.snapshot().archive.count)
        assertNull(worker.currentPreview())
    }

    @Test fun sameFinalRetriesOnlyOnceAndPersistentlyBusyStorageIsNotReportedAsSaved() {
        failures = 1
        next = Observation.Endpoint("이번 정류장은 별빛공원입니다.", CONFIRMED_CAPTION)
        assertEquals(Outcome.ARCHIVED, worker.advance())
        assertEquals(1, rows.size)
        failures = 3
        assertEquals(Outcome.FINAL_NOT_SAVED, worker.advance())
        assertEquals(1, failures)
        assertEquals(1, rows.size)
        assertEquals(4L, timing.snapshot().archive.count)
        assertEquals(0L, timing.snapshot().archive.totalAudioMs)
        assertNull(worker.currentPreview())
    }
    @Test fun realEndpointSavesOnceThenObservedQuietSettlesWithoutRetryOrDuplicateSave() {
        val entries = mutableListOf<String>()
        val actualResults = OfflineDictationResults(sink = { _,_,_,text,eligible ->
            assertFalse("ordinary local Bounded decode remains review-only",eligible); entries += text; OfflineDictationResults.Write.INSERTED
        })
        val gate = DictationCaptureLifecycle(actualResults)
        var speech = false
        var reads = true
        var decoded = 0
        var permitted = true
        val detector = object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = frame[0] != 0.toShort()
            override fun reset() = Unit
        }
        val recognizer = BoundedOfflineUtterance(detector, decode = { _,_ ->
            Observation.Endpoint("문장 ${++decoded}", CONFIRMED_CAPTION)
        }, probe = null)
        val graph = OfflineDictationPipeline(actualResults,gate,gate.start(true,true,true,true)!!,
            object : LocalPcmCapture.Source {
                override fun read(buffer: ShortArray): Int {
                    buffer.fill(if(speech) 1200.toShort() else 0.toShort())
                    return if(reads) 320 else 0
                }
                override fun activeDeviceId(): Int? = 9
                override fun close() = Unit
            }, { permitted },recognizer)
        graph.use {
            fun say() {
                speech = true;repeat(8){ graph.advance() }
                speech = false;repeat(32){ graph.advance() }
            }
            say()
            assertEquals(listOf("문장 1"),entries)
            assertNotNull(graph.waitingRouteForPresentation())
            reads=false;repeat(200){ graph.advance() };reads=true
            assertNotNull("missing samples do not establish quiet",graph.waitingRouteForPresentation())
            repeat(124){ graph.advance() }
            assertNotNull(graph.waitingRouteForPresentation())
            graph.advance()
            assertNull(graph.waitingRouteForPresentation())
            assertEquals(listOf("문장 1"),entries)
            say()
            assertEquals(listOf("문장 1","문장 2"),entries)
            assertNotNull(graph.waitingRouteForPresentation())
            permitted = false;graph.advance()
            assertNull(graph.waitingRouteForPresentation())
            assertEquals(2,entries.size)
        }
    }
}
