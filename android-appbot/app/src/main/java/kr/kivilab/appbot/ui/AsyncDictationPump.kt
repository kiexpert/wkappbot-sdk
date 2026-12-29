package kr.kivilab.appbot.ui

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Volatile, bounded producer/consumer handoff. Route authority stays in OfflineDictationResults. */
internal class DictationPcmRing(private val capacity: Int) {
    companion object { const val FRAME_SAMPLES = 320 }
    init { require(capacity > 0 && capacity <= 4_500) } // 90 seconds, at most 2.88 MB PCM
    enum class Offer { ACCEPTED, FULL, CLOSED }
    data class Frame(
        val route: OfflineDictationResults.Route, val sequence: Long, val count: Int,
        val readAtMillis: Long, val gapBefore: Boolean,
        val balanceDb: Float? = null,
    )
    data class Metrics(val pendingFrames: Int, val lostSamples: Long, val invalidatedSamples: Long,
        val pendingSamples: Int, val peakSamples: Int, val droppedFrames: Long)
    private val pcm = ShortArray(Math.multiplyExact(capacity, FRAME_SAMPLES))
    private val lengths = IntArray(capacity)
    private val sequences = LongArray(capacity)
    private val timestamps = LongArray(capacity)
    private val balances = FloatArray(capacity) { Float.NaN }
    private var currentRoute: OfflineDictationResults.Route? = null
    private var next = 0L
    private var expected = 0L
    private var head = 0
    private var size = 0
    private var lost = 0L
    private var invalidated = 0L
    private var pendingSamples = 0
    private var peakSamples = 0
    private var droppedFrames = 0L
    private var closed = false

    @Synchronized fun offer(route: OfflineDictationResults.Route, source: ShortArray, count: Int, readAtMillis: Long, platformGap: Boolean = false,
        balanceDb: Float? = null): Offer {
        require(count in 1..minOf(FRAME_SAMPLES, source.size))
        if (closed) return Offer.CLOSED
        if (currentRoute !== route) {
            invalidateLocked()
            currentRoute = route
        }
        if (platformGap) next++ // platform loss breaks acoustic continuity even before FIFO fills
        val sequence = next++
        if (size == capacity) {
            lost += count
            droppedFrames++
            return Offer.FULL
        }
        val idx = (head + size) % capacity
        source.copyInto(pcm, idx * FRAME_SAMPLES, 0, count)
        lengths[idx] = count
        timestamps[idx] = readAtMillis
        balances[idx] = balanceDb ?: Float.NaN
        sequences[idx] = sequence
        size++
        pendingSamples += count
        peakSamples = maxOf(peakSamples, pendingSamples)
        return Offer.ACCEPTED
    }

    @Synchronized fun poll(destination: ShortArray): Frame? {
        require(destination.size >= FRAME_SAMPLES)
        destination.fill(0)
        val route = currentRoute ?: return null
        if (closed || size == 0) return null
        val count = lengths[head]
        val sequence = sequences[head]
        val offset = head * FRAME_SAMPLES
        pcm.copyInto(destination, 0, offset, offset + count)
        pcm.fill(0, offset, offset + FRAME_SAMPLES)
        val frame = Frame(route, sequence, count, timestamps[head], sequence != expected,
            balances[head].takeUnless(Float::isNaN))
        balances[head] = Float.NaN
        lengths[head] = 0
        timestamps[head] = 0L
        sequences[head] = 0L
        head = (head + 1) % capacity
        size--
        pendingSamples -= count
        expected = sequence + 1
        return frame
    }

    @Synchronized fun invalidate() = invalidateLocked()
    @Synchronized fun close() {
        if (!closed) {
            closed = true
            invalidateLocked()
        }
    }

    /** Fast precheck only. OfflineDictationResults still guards route/utterance at archive. */
    @Synchronized fun isCurrent(route: OfflineDictationResults.Route): Boolean = !closed && currentRoute === route
    @Synchronized fun metrics() = Metrics(size, lost, invalidated, pendingSamples, peakSamples, droppedFrames)
    @Synchronized internal fun isWipedForTest() = pcm.all { it == 0.toShort() } &&
        lengths.all { it == 0 } && timestamps.all { it == 0L } && sequences.all { it == 0L }

    private fun invalidateLocked() {
        if (currentRoute == null && size == 0) return // repeated muted-route WAIT is cheap
        invalidated += pendingSamples.toLong()
        pendingSamples = 0
        pcm.fill(0)
        lengths.fill(0)
        sequences.fill(0)
        timestamps.fill(0)
        balances.fill(Float.NaN)
        currentRoute = null
        head = 0; size = 0; next = 0; expected = 0
    }
}


/** Current decoder pressure is not the historical loss of any earlier audio. */
internal class DictationQueuePressure {
    data class State(val level: DictationBacklogMonitor.Level, val sustained: Boolean)
    private var enteredAt: Long? = null
    private var level = DictationBacklogMonitor.Level.KEEPING_UP

    fun observe(pendingSamples: Int, platformBehind: Boolean, nowNanos: Long): State {
        val behind = platformBehind || pendingSamples > 16_000 ||
            (level == DictationBacklogMonitor.Level.BEHIND && pendingSamples > 8_000)
        level = if (behind) DictationBacklogMonitor.Level.BEHIND else DictationBacklogMonitor.Level.KEEPING_UP
        if (behind && enteredAt == null) enteredAt = nowNanos
        if (!behind) enteredAt = null
        // Pressure is immediate for optional acoustic work. Warn only after three
        // continuous seconds, so brief routine endpoint decodes don't spam the feed.
        return State(level, enteredAt?.let { nowNanos - it >= 3_000_000_000L } ?: false)
    }
}

/** Read-only capture counters; no PCM, text, endpoint contents, or device identity. */
internal data class DictationQueueSnapshot(
    val pendingSamples: Int, val peakSamples: Int, val droppedFrames: Long,
    val droppedSamples: Long, val routeDiscardedSamples: Long, val platformEstimatedLostSamples: Long, val capacityFrames: Int,
    val currentPressure: DictationBacklogMonitor.Level, val historicalLoss: Boolean,
    val workerTiming: DictationWorkerTiming.Snapshot? = null,
    val finalBacklog: DictationFinalQueue.Backlog? = null,
    val streamRecognition: StreamRecognitionDiagnostics.Snapshot? = null,
    val acousticTracks: WkHushCaptureTracker.Evidence? = null,
) {
    val queuedMillis get() = pendingSamples.toLong() * 1000 / 16_000
    val peakMillis get() = peakSamples.toLong() * 1000 / 16_000
}

/** Capture-lifetime, fixed-size worker wall times. No PCM, tokens, text or timestamps retained.
 * The caller captures a route before work and rechecks its authority after work.
 * Completed work on revoked/replaced routes is not admitted. No lock spans decoding. */
internal class DictationWorkerTiming(private val nanoTime: () -> Long = System::nanoTime) {
    enum class Stage { PLAIN_ASR, LEXICAL_ASR, ACOUSTIC_HINT, VAD, ARCHIVE, LIVE_PREVIEW }
    data class Counter(val count: Long = 0, val lastMs: Long = 0, val lastAudioMs: Long = 0,
        val maxMs: Long = 0, val maxAudioMs: Long = 0,
        // Sum of existing admitted invocation wall/input-span ms, not capture
        // elapsed time or successful recognized speech. Hint spans may overlap ASR.
        val totalWallMs: Long = 0, val totalAudioMs: Long = 0,
        // Per-call microsecond sum retains sub-ms work (particularly VAD).
        val totalWallUs: Long = 0)
    data class Snapshot(val plainAsr: Counter, val lexicalAsr: Counter, val acousticHint: Counter,
        val vad: Counter = Counter(), val archive: Counter = Counter(), val livePreview: Counter = Counter())
    private val counters = Array(Stage.entries.size) { Counter() }
    private class Activity(val stage: Stage, val current: () -> Boolean)
    // Final decodes may run beside the frame worker: they keep their own slot, so per-frame VAD cannot clear it.
    private val decoding = AtomicReference<Activity?>()
    private val activity = AtomicReference<Activity?>()

    fun activeStage(): Stage? = activeIn(decoding) ?: activeIn(activity)

    private fun activeIn(slot: AtomicReference<Activity?>): Stage? {
        val observed = slot.get() ?: return null
        return observed.stage.takeIf { observed.current() && slot.get() === observed }
    }

    fun <T> measure(stage: Stage, samples: Int, current: () -> Boolean, work: () -> T): T {
        val eligible = current()
        val start = if (eligible) nanoTime() else 0L
        val slot = if (stage == Stage.PLAIN_ASR || stage == Stage.LEXICAL_ASR) decoding else activity
        val operation = if (eligible) Activity(stage, current).also(slot::set) else null
        try { return work() }
        finally {
            if (operation != null) slot.compareAndSet(operation, null)
            if (eligible) {
                val elapsed = (nanoTime() - start).coerceAtLeast(0L)
                val duration = elapsed / 1_000_000
                synchronized(this) {
                    if (current()) {
                        val old = counters[stage.ordinal]
                        val span = samples.toLong().coerceAtLeast(0L) * 1000 / 16_000
                        counters[stage.ordinal] = Counter(
                            if (old.count == Long.MAX_VALUE) old.count else old.count + 1,
                            duration, span, maxOf(old.maxMs, duration),
                            if (old.count == 0L || duration > old.maxMs) span else old.maxAudioMs,
                            saturatingAdd(old.totalWallMs, duration),
                            saturatingAdd(old.totalAudioMs, span),
                            saturatingAdd(old.totalWallUs, elapsed / 1_000))
                    }
                }
            }
        }
    }

    private fun saturatingAdd(a: Long, b: Long): Long =
        if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b

    @Synchronized fun snapshot() = Snapshot(
        counters[Stage.PLAIN_ASR.ordinal], counters[Stage.LEXICAL_ASR.ordinal],
        counters[Stage.ACOUSTIC_HINT.ordinal], counters[Stage.VAD.ordinal], counters[Stage.ARCHIVE.ordinal], counters[Stage.LIVE_PREVIEW.ordinal])
}

/** One producer owns every read and source close. Decoder remains on the original worker. */
internal class AsyncDictationPump(
    lifecycle: DictationCaptureLifecycle,
    private val owner: DictationCaptureLifecycle.Capture,
    source: LocalPcmCapture.Source,
    private val permitted: () -> Boolean,
    private val consume: (OfflineDictationResults.Route, ShortArray, Int, Boolean, Long) -> Unit,
    private val onBacklog: (DictationBacklogMonitor.Level) -> Unit,
    private val onCaptureEnded: () -> Unit,
    private val capacityFrames: Int = 4_500,
    private val onBalance: (Float?) -> Unit = {},
    private val candidateOutput: WkHushRank15Capture.Output? = null,
) : AutoCloseable {
    private val ring = DictationPcmRing(capacityFrames)
    private val stopping = AtomicBoolean(false)
    // Presentation-only snapshot, independent of decoder latency. No PCM retained.
    private data class CapturePreview(val route: OfflineDictationResults.Route,
        val progress: DictationLiveProgress, val observedAtNanos: Long)
    private val capturePreview = AtomicReference<CapturePreview?>()
    private val acoustic = AtomicReference<Pair<OfflineDictationResults.Route, WkHushCaptureTracker.Evidence>?>()
    fun captureLiveProgress(): DictationLiveProgress? {
        if (stopping.get()) return null
        val value = capturePreview.get() ?: return null
        val age = System.nanoTime() - value.observedAtNanos
        return value.progress.takeIf { age in 0L..250_000_000L &&
            value.route.isAuthorized() && isCurrentRoute(value.route) &&
            capturePreview.get() === value && !stopping.get() }
    }
    private val destination = ShortArray(DictationPcmRing.FRAME_SAMPLES)
    @Volatile private var ended = false
    @Volatile var backlogLevel = DictationBacklogMonitor.Level.KEEPING_UP
        private set
    @Volatile var currentPressureLevel = DictationBacklogMonitor.Level.KEEPING_UP
        private set
    @Volatile private var platformEstimatedLostSamples = 0L
    fun snapshot(): DictationQueueSnapshot {
        val q = ring.metrics()
        return DictationQueueSnapshot(q.pendingSamples, q.peakSamples, q.droppedFrames, q.lostSamples,
            q.invalidatedSamples, platformEstimatedLostSamples, capacityFrames, currentPressureLevel,
            backlogLevel == DictationBacklogMonitor.Level.LOST || q.lostSamples > 0 || q.invalidatedSamples > 0 || platformEstimatedLostSamples > 0,
            acousticTracks = acoustic.get()?.takeIf { authorized() && it.first.isAuthorized() && ring.isCurrent(it.first) }?.second)
    }
    val backlogged get() = ring.metrics().pendingFrames > 0
    private val producer = Thread({
        var capture: LocalPcmCapture? = null
        var platformLoss = 0L
        val pressureTracker = DictationQueuePressure()
        var previewRoute: OfflineDictationResults.Route? = null
        var acousticRoute: OfflineDictationResults.Route? = null
        var tracker: WkHushCaptureTracker? = null
        val acousticMetrics = WkHushCaptureTracker.Metrics()
        val previewWindow = CaptureIngressAcoustic { progress ->
            val route = previewRoute
            capturePreview.set(if (route != null && progress != null &&
                authorized() && route.isAuthorized() && ring.isCurrent(route)) {
                CapturePreview(route, progress, System.nanoTime())
            } else null)
        }
        fun clearCapturePreview() {
            previewWindow.clear()
            previewRoute = null
            capturePreview.set(null)
        }
        try {
            if (authorized()) tracker = WkHushCaptureTracker.open(candidateOutput)
            val actual = LocalPcmCapture(lifecycle, owner, source, ::authorized) { route, pcm, count ->
                if (authorized()) {
                    val observedLoss = capture?.estimatedLostSamples ?: platformLoss
                    val gap = observedLoss > platformLoss
                    if (previewRoute !== route || gap || count != DictationPcmRing.FRAME_SAMPLES ||
                        pcm.size != count) clearCapturePreview()
                    val offered = ring.offer(route, pcm, count, System.currentTimeMillis(), gap, source.frameBalanceDb())
                    platformLoss = observedLoss
                    // Every authorized PCM frame, even when the lexical FIFO is full.
                    // Silero and recognizer callbacks never gate the tracker.
                    if (acousticRoute !== route || gap) {
                        if (acousticRoute != null || gap) acousticMetrics.resetRoute()
                        tracker?.reset(); acoustic.set(null); acousticRoute = route
                    }
                    if (authorized() && route.isAuthorized()) {
                        val evidence = acousticMetrics.frame(tracker?.feed(pcm, count) { authorized() && route.isAuthorized() && ring.isCurrent(route) })
                        acoustic.set(if (authorized() && route.isAuthorized()) route to evidence else null)
                    } else acoustic.set(null)
                    // Observe only whole, accepted frames from the original synchronous
                    // borrowed buffer. Optional presentation cannot change capture admission.
                    if (offered != DictationPcmRing.Offer.ACCEPTED) clearCapturePreview()
                    else if (count == DictationPcmRing.FRAME_SAMPLES && pcm.size == count) {
                        try {
                            previewRoute = route
                            previewWindow.offer(pcm)
                        } catch (_: RuntimeException) {
                            clearCapturePreview()
                        }
                    }
                }
            }
            capture = actual
            while (authorized()) {
                val tick = actual.tick()
                platformEstimatedLostSamples = actual.estimatedLostSamples
                if (tick == LocalPcmCapture.Tick.CLOSED) break
                if (lifecycle.state != DictationCaptureLifecycle.State.LISTENING) {
                    ring.invalidate()
                    clearCapturePreview()
                    if (acousticRoute != null) { acousticMetrics.resetRoute(); tracker?.reset(); acousticRoute = null; acoustic.set(null) }
                }
                val queue = ring.metrics()
                val pressure = pressureTracker.observe(queue.pendingSamples,
                    actual.currentPressureLevel == DictationBacklogMonitor.Level.BEHIND, System.nanoTime())
                currentPressureLevel = pressure.level
                val next = when {
                    backlogLevel == DictationBacklogMonitor.Level.LOST || queue.lostSamples > 0 ||
                        queue.invalidatedSamples > 0 || actual.backlogLevel == DictationBacklogMonitor.Level.LOST -> DictationBacklogMonitor.Level.LOST
                    pressure.sustained -> DictationBacklogMonitor.Level.BEHIND
                    else -> DictationBacklogMonitor.Level.KEEPING_UP
                }
                if (backlogLevel != next) {
                    backlogLevel = next
                    try { onBacklog(next) } catch (_: RuntimeException) {}
                }
                // AudioRecord reads are nonblocking. Full frames drain immediately.
                if (!actual.backlogged) Thread.sleep(12)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: RuntimeException) {
            // Keep transcript and native error payloads out of logs.
        } finally {
            // Unexpected source failure while still permitted discards queued unprocessed
            // PCM; show the existing LOST notice. Explicit Stop is intentional, not loss.
            if (!stopping.get() && runCatching(permitted).getOrDefault(false) && ring.metrics().pendingFrames > 0 &&
                backlogLevel != DictationBacklogMonitor.Level.LOST) {
                backlogLevel = DictationBacklogMonitor.Level.LOST
                try { onBacklog(backlogLevel) } catch (_: RuntimeException) {}
            }
            clearCapturePreview()
            acoustic.set(null)
            tracker?.close()
            owner.revoke()
            ring.close()
            try { capture?.close() ?: source.close() } finally {
                ended = true
                onCaptureEnded()
            }
        }
    }, "appbot-offline-pcm").apply { start() }

    private fun authorized() = !stopping.get() && owner.isAuthorized() && permitted()
    fun isCurrentRoute(route: OfflineDictationResults.Route) = authorized() && ring.isCurrent(route)
    fun tick(): LocalPcmCapture.Tick {
        if (!authorized() || ended) return LocalPcmCapture.Tick.CLOSED
        try {
            val frame = ring.poll(destination) ?: return LocalPcmCapture.Tick.WAIT
            if (!isCurrentRoute(frame.route)) return LocalPcmCapture.Tick.WAIT
            onBalance(frame.balanceDb)
            consume(frame.route, destination, frame.count, frame.gapBefore, frame.readAtMillis)
            return if (authorized()) LocalPcmCapture.Tick.FRAME else LocalPcmCapture.Tick.CLOSED
        } catch (_: RuntimeException) {
            stopping.set(true)
            owner.revoke()
            ring.close()
            return LocalPcmCapture.Tick.CLOSED
        } finally {
            destination.fill(0)
        }
    }
    /** Callable by Stop without a queue lock, PCM wipe, or thread join on UI. */
    fun requestStop() {
        stopping.set(true)
        capturePreview.set(null)
        acoustic.set(null)
        owner.revoke()
        producer.interrupt()
    }
    override fun close() {
        // Decoder worker only. Main-thread Stop just revokes eligibility and wakes the producer.
        requestStop()
        ring.close()
        var interrupted = false
        while (producer.isAlive) {
            try { producer.join() } catch (_: InterruptedException) { interrupted = true }
        }
        destination.fill(0)
        if (interrupted) Thread.currentThread().interrupt()
    }
}
