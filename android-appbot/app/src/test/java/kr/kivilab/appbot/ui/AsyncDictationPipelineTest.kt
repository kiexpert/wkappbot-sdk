package kr.kivilab.appbot.ui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Test

class AsyncDictationPipelineTest {
    private class Source : LocalPcmCapture.Source {
        val frames = ConcurrentLinkedQueue<Short>()
        val device = AtomicReference<Int?>(1)
        /** How often the reader has been told the device is 2. */
        val secondDeviceSeen = AtomicInteger()
        val reads = AtomicInteger()
        val closes = AtomicInteger()
        val reader = AtomicReference<Thread?>()
        val restartRequest = AtomicBoolean(false)
        val beforeRead = AtomicReference<(() -> Unit)?>(null)
        var onRestart: () -> Unit = {}
        override var needsRestart = false
            private set
        override fun restartAfterDiscontinuity(): Boolean {
            check(needsRestart);onRestart();needsRestart=false;return true
        }
        override fun activeDeviceId() = device.get().also { if (it == 2) secondDeviceSeen.incrementAndGet() }
        override fun read(buffer: ShortArray): Int {
            val current = Thread.currentThread()
            reader.compareAndSet(null, current)
            check(reader.get() === current)
            beforeRead.get()?.invoke()
            if (restartRequest.getAndSet(false)) { needsRestart=true; return 0 }
            val sample = frames.poll() ?: return 0
            buffer.fill(sample)
            reads.incrementAndGet()
            return buffer.size
        }
        override fun close() {
            check(reader.get() == null || reader.get() === Thread.currentThread())
            check(closes.incrementAndGet() == 1)
        }
    }
    private class Fixture(capacity: Int = 8, probe: Boolean = false) : AutoCloseable {
        val rows = mutableListOf<String>()
        val writes = mutableListOf<Long>()
        val results = OfflineDictationResults({ _, _, timestamp, text, _ ->
            rows.add(text); writes.add(timestamp); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val allowed = AtomicBoolean(true)
        val source = Source()
        val loss = AtomicBoolean(false)
        var runDecode: () -> Unit = {}
        var resets = 0
        var partial = false
        var borrowed: ShortArray? = null
        val canary = if (probe) DeferredReviewCanary(true, allowed::get, .55, retainRetryPcm = false) else null
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, allowed::get,
            object : OfflineDictationPipeline.Recognizer {
                override fun acceptPcm16(pcm: ShortArray, length: Int): OfflineDictationPipeline.Observation {
                    borrowed = pcm; val value = pcm[0]
                    runDecode()
                    return if (partial) OfflineDictationPipeline.Observation.Partial("partial-$value")
                        else OfflineDictationPipeline.Observation.Endpoint("text-$value", OfflineDictationResults.Evidence.CONFIRMED_CAPTION)
                }
                override fun acceptPcm16(pcm: ShortArray, length: Int,
                    onProbe: ((ShortArray, Int, OfflineWhisperSession.LexicalProbe) -> Unit)?): OfflineDictationPipeline.Observation {
                    borrowed = pcm; val value = pcm[0]
                    runDecode()
                    onProbe?.invoke(pcm, length, OfflineWhisperSession.LexicalProbe("probe-$value", null))
                    return OfflineDictationPipeline.Observation.None
                }
                override fun reset() { resets++ }
            }, canary, asynchronousCapture = true,
            onBacklog = { if (it == DictationBacklogMonitor.Level.LOST) loss.set(true) },
            capacityFrames = capacity)
        fun add(value: Int) { source.frames.add(value.toShort()) }
        fun awaitBuffered() = until { graph.backlogged }
        override fun close() { graph.close(); check(source.closes.get() == 1); check(borrowed?.all { it == 0.toShort() } != false) }
    }
    companion object {
        private fun until(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition()) { check(System.nanoTime() < deadline); Thread.sleep(1) }
        }
        private fun await(latch: CountDownLatch) = check(latch.await(5, TimeUnit.SECONDS))
    }
    @Test fun captureContinuesWhileActualDecoderCallbackIsBlockedAndUsesProductionTime() = Fixture().use { f ->
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val before = System.currentTimeMillis()
        f.add(1); f.awaitBuffered()
        val helper = thread {
            try {
                await(entered)
                repeat(6) { f.add(it + 2) }
                until { f.source.reads.get() == 7 }
                Thread.sleep(30)
            } catch (t: Throwable) { failure.set(t) } finally { release.countDown() }
        }
        f.runDecode = { entered.countDown(); await(release) }
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.ARCHIVED)
        helper.join(); failure.get()?.let { throw it }
        f.runDecode = {}
        repeat(6) { f.awaitBuffered(); check(f.graph.advance() == OfflineDictationPipeline.Outcome.ARCHIVED) }
        check(f.rows == (1..7).map { "text-$it" })
        check(f.writes.first() >= before && f.writes.last() < System.currentTimeMillis())
        check(f.writes.zipWithNext().all { (a,b) -> a <= b })
        check(!f.loss.get())
    }
    @Test fun captureAcousticPreviewAdvancesWhileDecoderBlockedWithoutTextSideEffects() = Fixture(capacity = 12).use { f ->
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        f.add(1400); f.awaitBuffered()
        val helper = thread {
            try {
                await(entered)
                repeat(4) { f.add(1400) }
                until { f.graph.captureLiveProgress()?.shorthand == "▃" }
                check(f.graph.captureLiveProgress()?.stage == DictationLiveProgress.Stage.UNCLASSIFIED)
                check(f.graph.currentPreview() == null)
                repeat(5) { f.add(0) }
                until { f.source.reads.get() == 10 }
                until { f.graph.captureLiveProgress() == null }
            } catch (t: Throwable) { failure.set(t) } finally { release.countDown() }
        }
        f.runDecode = { entered.countDown(); await(release) }
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.ARCHIVED)
        helper.join(); failure.get()?.let { throw it }
        f.runDecode = {}
        repeat(9) { f.awaitBuffered(); check(f.graph.advance() == OfflineDictationPipeline.Outcome.ARCHIVED) }
        check(f.rows == List(5) { "text-1400" } + List(5) { "text-0" })
        check(f.graph.queueSnapshot()?.droppedSamples == 0L)
        f.graph.requestStop()
        check(f.graph.captureLiveProgress() == null)
    }

    @Test fun captureAcousticPreviewNeverCrossesRouteOrStop() = Fixture(capacity = 12).use { f ->
        repeat(5) { f.add(1400) }
        until { f.source.reads.get() == 5 && f.graph.captureLiveProgress()?.shorthand == "▃" }
        f.source.device.set(null)
        until { f.lifecycle.state == DictationCaptureLifecycle.State.INTERRUPTED }
        check(f.graph.captureLiveProgress() == null)
        f.source.device.set(2)
        // Revocation can happen before the old null-route read finishes.
        // Observe a stable new route before enqueueing its five-frame window.
        until { f.source.secondDeviceSeen.get() >= 4 }
        repeat(5) { f.add(80) }
        until { f.graph.captureLiveProgress()?.shorthand == "▁" }
        check(f.graph.currentPreview() == null && f.rows.isEmpty())
        f.graph.requestStop()
        check(f.graph.captureLiveProgress() == null)
    }

    @Test fun captureAcousticPreviewClearsOnFifoLoss() = Fixture(capacity = 5).use { f ->
        repeat(5) { f.add(1400) }
        until { f.graph.captureLiveProgress()?.shorthand == "▃" }
        f.add(1400)
        until { (f.graph.queueSnapshot()?.droppedFrames ?: 0) > 0 }
        until { f.graph.captureLiveProgress() == null }
        check(f.graph.currentPreview() == null && f.rows.isEmpty())
    }

    @Test fun stereoFallbackInvalidatesFifoBeforeSameDeviceReopen() = Fixture(capacity = 12).use { f ->
        repeat(4) { f.add(1400) }
        until { f.graph.queueSnapshot()?.pendingSamples == 1280 }
        val reopened = CountDownLatch(1)
        f.source.onRestart = {
            check(f.lifecycle.state == DictationCaptureLifecycle.State.INTERRUPTED)
            check(f.graph.queueSnapshot()?.pendingSamples == 0)
            check(f.graph.captureLiveProgress() == null)
            reopened.countDown()
        }
        f.source.restartRequest.set(true)
        await(reopened)
        f.add(80)
        f.awaitBuffered()
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.ARCHIVED)
        check(f.rows == listOf("text-80"))
        check((f.graph.queueSnapshot()?.routeDiscardedSamples ?: 0) >= 1280)
    }

    @Test fun overflowIsReportedAndResetBeforeNextAdmittedFrame() = Fixture(capacity = 2).use { f ->
        listOf(1,2,3,4).forEach(f::add)
        // Read count advances before the producer offers to the ring. Wait for actual drops.
        until { f.graph.queueSnapshot()?.droppedFrames == 2L && f.loss.get() }
        repeat(2) { f.awaitBuffered(); f.graph.advance() }
        f.add(5); f.awaitBuffered(); f.graph.advance()
        check(f.rows == listOf("text-1", "text-2", "text-5"))
        check(f.resets == 1 && f.graph.backlogLevel == DictationBacklogMonitor.Level.LOST)
        until { f.graph.queueSnapshot()?.currentPressure == DictationBacklogMonitor.Level.KEEPING_UP }
        val queue = checkNotNull(f.graph.queueSnapshot())
        check(queue.queuedMillis == 0L && queue.peakMillis == 40L && queue.capacityFrames == 2)
        check(queue.droppedFrames == 2L && queue.droppedSamples == 640L && queue.historicalLoss)
    }
    @Test fun currentPressureHasThreeSecondWarningDebounceAndHalfSecondRecovery() {
        val p = DictationQueuePressure()
        val first = p.observe(16_001, false, 0)
        check(first.level == DictationBacklogMonitor.Level.BEHIND && !first.sustained)
        check(!p.observe(20_000, false, 2_000_000_000L).sustained)
        // Ordinary 1–2 second endpoint pause clears before creating a visible warning.
        check(p.observe(8_000, false, 2_100_000_000L).level == DictationBacklogMonitor.Level.KEEPING_UP)
        check(!p.observe(16_001, false, 3_000_000_000L).sustained)
        // Hysteresis holds pressure despite jitter around the original threshold.
        check(p.observe(15_900, false, 6_000_000_000L).sustained)
        check(p.observe(8_001, false, 7_000_000_000L).sustained)
        check(p.observe(8_000, false, 8_000_000_000L).level == DictationBacklogMonitor.Level.KEEPING_UP)
        check(!p.observe(16_001, false, 8_100_000_000L).sustained)
    }
    @Test fun routeChangedDuringLexicalProbeCannotArchiveOldOrReviewRow() = Fixture(probe = true).use { f ->
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        f.add(1); f.awaitBuffered()
        val helper = thread {
            try {
                await(entered)
                f.add(9)
                until { f.source.reads.get() == 2 && f.graph.backlogged }
                f.source.device.set(2)
                // A frame read while the device changes is dropped, rightly. Add the next one only when the reader has
                // had a whole pass on the new device: it asks twice a pass, and the first pass may have seen both.
                until { f.source.secondDeviceSeen.get() >= 4 }
                f.add(2)
                until { f.source.reads.get() == 3 && f.graph.backlogged && f.loss.get() && f.lifecycle.state == DictationCaptureLifecycle.State.LISTENING }
            } catch (t: Throwable) { failure.set(t) } finally { release.countDown() }
        }
        f.runDecode = { entered.countDown(); await(release) }
        f.graph.advance()
        helper.join(); failure.get()?.let { throw it }
        check(f.rows.isEmpty() && f.graph.currentPreview() == null && f.resets >= 1)
        f.runDecode = {}
        f.awaitBuffered()
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.ARCHIVED)
        check(f.rows == listOf("probe-2"))
    }
    @Test fun stopRevokesBeforeHeldLexicalCallbackAndProducerClosesOnlyOnce() = Fixture(probe = true).use { f ->
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        f.add(1); f.awaitBuffered()
        val helper = thread {
            try {
                await(entered)
                repeat(3) { f.owner.revoke(); f.allowed.set(false); f.graph.requestStop() }
                until { f.source.closes.get() == 1 }
            } catch (t: Throwable) { failure.set(t) } finally { release.countDown() }
        }
        f.runDecode = { entered.countDown(); await(release) }
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.CLOSED)
        helper.join(); failure.get()?.let { throw it }
        check(f.rows.isEmpty() && f.graph.currentPreview() == null)
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.CLOSED)
    }
    @Test fun cachedLivePreviewRouteIsRevokedEvenWithoutNextDecoderFrame() = Fixture().use { f ->
        f.partial = true
        f.add(1); f.awaitBuffered()
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.PREVIEW)
        val cached = checkNotNull(f.graph.currentLivePreview())
        check(cached.first.isAuthorized())
        f.source.device.set(null)
        until { !cached.first.isAuthorized() }
        check(f.graph.currentLivePreview() == null && f.graph.routeForPresentation() == null)
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.QUIET)
        check(f.resets == 1)
    }
    @Test fun actualVADShorthandIsRouteBoundAndClearsBeforeNewRoute() {
        val rows = mutableListOf<String>()
        val results = OfflineDictationResults({ _, _, _, text, _ ->
            rows.add(text); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val allowed = AtomicBoolean(true)
        val source = Source()
        val cached = AtomicReference<Pair<OfflineDictationResults.Route, DictationLiveProgress>?>()
        lateinit var graph: OfflineDictationPipeline
        var decodes = 0
        val r = BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) = frame[0].toInt() >= 1400
            override fun reset() {}
        }, decode = { _, _ ->
            decodes++; error("no endpoint in this synthetic test")
        }, probe = null, retainLeadingAudio = true, onProgress = { next ->
            cached.set(graph.routeForPresentation()?.let { route -> next?.let { route to it } })
        })
        graph = OfflineDictationPipeline(results, lifecycle, owner, source, allowed::get, r,
            asynchronousCapture = true)
        graph.use {
            repeat(5) {
                source.frames.add(80.toShort())
                until { graph.backlogged }
                graph.advance()
            }
            val idle = checkNotNull(cached.get())
            check(idle.second == DictationLiveProgress.unclassified("▁") && idle.first.isAuthorized())
            source.frames.add(1400.toShort())
            until { graph.backlogged }
            graph.advance()
            val first = checkNotNull(cached.get())
            check(first.second.shorthand == "▁▃" && first.first.isAuthorized())
            check(first.second.stage == DictationLiveProgress.Stage.COLLECTING)
            // Pin the original race: the producer has already revoked the old
            // route but is still inside the read whose before-device was null.
            val crossingRead = CountDownLatch(1)
            val finishCrossing = CountDownLatch(1)
            val readsBeforeCrossing = source.reads.get()
            source.beforeRead.set {
                if (source.device.get() == null && !first.first.isAuthorized()) {
                    crossingRead.countDown()
                    await(finishCrossing)
                }
            }
            source.device.set(null)
            try {
                await(crossingRead)
                check(!first.first.isAuthorized())
                check(!idle.first.isAuthorized())
                check(cached.get()?.takeIf { it.first.isAuthorized() } == null)
                source.device.set(2)
                // This frame is read across the transition and must be discarded.
                source.frames.add(1400.toShort())
            } finally {
                source.beforeRead.set(null)
                finishCrossing.countDown()
            }
            // Device is queried twice per pass. Four observations guarantee a
            // complete stable pass even if the first was the old read's after-device.
            until { source.reads.get() == readsBeforeCrossing + 1 &&
                source.secondDeviceSeen.get() >= 4 }
            check(!graph.backlogged)
            check(cached.get()?.takeIf { it.first.isAuthorized() } == null)
            // Only now supply the first unambiguously new-route frame.
            source.frames.add(1400.toShort())
            until { graph.backlogged }
            graph.advance()
            val second = checkNotNull(cached.get())
            check(second.first !== first.first && second.second.shorthand == "▃")
            owner.revoke(); allowed.set(false); graph.requestStop()
            check(cached.get()?.takeIf { it.first.isAuthorized() } == null)
            graph.advance()
            check(rows.isEmpty() && decodes == 0 && cached.get() == null)
        }
    }

    @Test fun stopWakesIdleProducerAndWipesQueueBeforeAnyConsumerAdmission() = Fixture().use { f ->
        repeat(3) { f.add(it + 1) }
        until { f.source.reads.get() == 3 && f.graph.backlogged }
        repeat(3) { f.graph.requestStop() }
        check(f.graph.advance() == OfflineDictationPipeline.Outcome.CLOSED)
        until { f.source.closes.get() == 1 && !f.graph.backlogged }
        check(f.rows.isEmpty() && f.graph.currentLivePreview() == null)
    }
    @Test fun lexicalProbeAfterOverflowResetUsesOnlyNewContiguousFrame() = Fixture(capacity = 2, probe = true).use { f ->
        listOf(1,2,3,4).forEach(f::add)
        // Read count advances before the producer offers to the ring. Wait for actual drops.
        until { f.graph.queueSnapshot()?.droppedFrames == 2L && f.loss.get() }
        repeat(2) { f.awaitBuffered(); check(f.graph.advance() == OfflineDictationPipeline.Outcome.ARCHIVED) }
        f.add(5); f.awaitBuffered(); check(f.graph.advance() == OfflineDictationPipeline.Outcome.ARCHIVED)
        check(f.rows == listOf("probe-1", "probe-2", "probe-5") && f.resets == 1)
    }
    @Test fun routeRevokesBeforeWaitingForAdmittedSink() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val count = AtomicInteger()
        val results = OfflineDictationResults({ _, _, _, _, _ ->
            count.incrementAndGet(); entered.countDown(); await(release); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val capture = checkNotNull(lifecycle.start(true, true, true, true))
        val input = checkNotNull(lifecycle.attachInput(capture))
        val route = checkNotNull(lifecycle.read(input, 320, false))
        val key = checkNotNull(results.beginUtterance(route))
        val worker = thread { check(results.submitFinal(key, 0, "admitted", OfflineDictationResults.Evidence.CONFIRMED_CAPTION) == OfflineDictationResults.Outcome.ARCHIVED) }
        await(entered)
        val mute = thread { lifecycle.read(input, 0, true) }
        try { until { !route.isAuthorized() } } finally { release.countDown() }
        worker.join(); mute.join()
        check(results.beginUtterance(route) == null && count.get() == 1)
        check(results.submitFinal(key, 1, "stale", OfflineDictationResults.Evidence.CONFIRMED_CAPTION) == OfflineDictationResults.Outcome.REJECTED)
        lifecycle.stop(capture)
    }
    @Test fun revokedSessionRejectsNewFinalWithoutBlockingExistingSink() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val count = AtomicInteger()
        val results = OfflineDictationResults({ _, _, _, _, _ ->
            count.incrementAndGet(); entered.countDown(); await(release); OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val capture = checkNotNull(lifecycle.start(true, true, true, true))
        val input = checkNotNull(lifecycle.attachInput(capture))
        val route = checkNotNull(lifecycle.read(input, 320, false))
        val key = checkNotNull(results.beginUtterance(route))
        val worker = thread { check(results.submitFinal(key, 0, "admitted", OfflineDictationResults.Evidence.CONFIRMED_CAPTION) == OfflineDictationResults.Outcome.ARCHIVED) }
        try {
            await(entered)
            capture.revoke() // must return without waiting for sink
        } finally { release.countDown() }
        worker.join()
        check(results.beginUtterance(route) == null)
        check(results.submitFinal(key, 1, "too late", OfflineDictationResults.Evidence.CONFIRMED_CAPTION) == OfflineDictationResults.Outcome.REJECTED)
        check(count.get() == 1)
        lifecycle.stop(capture)
    }
}
