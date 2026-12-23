package kr.kivilab.appbot.ui

import java.util.concurrent.atomic.AtomicBoolean

/** Volatile, bounded producer/consumer handoff. Route authority stays in OfflineDictationResults. */
internal class DictationPcmRing(private val capacity: Int) {
    companion object { const val FRAME_SAMPLES = 320 }
    init { require(capacity > 0 && capacity <= 4_500) } // 90 seconds, at most 2.88 MB PCM
    enum class Offer { ACCEPTED, FULL, CLOSED }
    data class Frame(
        val route: OfflineDictationResults.Route, val sequence: Long, val count: Int,
        val readAtMillis: Long, val gapBefore: Boolean,
    )
    data class Metrics(val pendingFrames: Int, val lostSamples: Long, val invalidatedSamples: Long)
    private val pcm = ShortArray(Math.multiplyExact(capacity, FRAME_SAMPLES))
    private val lengths = IntArray(capacity)
    private val sequences = LongArray(capacity)
    private val timestamps = LongArray(capacity)
    private var currentRoute: OfflineDictationResults.Route? = null
    private var next = 0L
    private var expected = 0L
    private var head = 0
    private var size = 0
    private var lost = 0L
    private var invalidated = 0L
    private var closed = false

    @Synchronized fun offer(route: OfflineDictationResults.Route, source: ShortArray, count: Int, readAtMillis: Long, platformGap: Boolean = false): Offer {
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
            return Offer.FULL
        }
        val idx = (head + size) % capacity
        source.copyInto(pcm, idx * FRAME_SAMPLES, 0, count)
        lengths[idx] = count
        timestamps[idx] = readAtMillis
        sequences[idx] = sequence
        size++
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
        val frame = Frame(route, sequence, count, timestamps[head], sequence != expected)
        lengths[head] = 0
        timestamps[head] = 0L
        sequences[head] = 0L
        head = (head + 1) % capacity
        size--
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
    @Synchronized fun metrics() = Metrics(size, lost, invalidated)
    @Synchronized internal fun isWipedForTest() = pcm.all { it == 0.toShort() } &&
        lengths.all { it == 0 } && timestamps.all { it == 0L } && sequences.all { it == 0L }

    private fun invalidateLocked() {
        if (currentRoute == null && size == 0) return // repeated muted-route WAIT is cheap
        invalidated += lengths.sumOf { it.toLong() }
        pcm.fill(0)
        lengths.fill(0)
        sequences.fill(0)
        timestamps.fill(0)
        currentRoute = null
        head = 0; size = 0; next = 0; expected = 0
    }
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
    capacityFrames: Int = 4_500,
) : AutoCloseable {
    private val ring = DictationPcmRing(capacityFrames)
    private val stopping = AtomicBoolean(false)
    private val destination = ShortArray(DictationPcmRing.FRAME_SAMPLES)
    @Volatile private var ended = false
    @Volatile var backlogLevel = DictationBacklogMonitor.Level.KEEPING_UP
        private set
    val backlogged get() = ring.metrics().pendingFrames > 0
    private val producer = Thread({
        var capture: LocalPcmCapture? = null
        var platformLoss = 0L
        try {
            val actual = LocalPcmCapture(lifecycle, owner, source, ::authorized) { route, pcm, count ->
                if (authorized()) {
                    val observedLoss = capture?.estimatedLostSamples ?: platformLoss
                    ring.offer(route, pcm, count, System.currentTimeMillis(), observedLoss > platformLoss)
                    platformLoss = observedLoss
                }
            }
            capture = actual
            while (authorized()) {
                val tick = actual.tick()
                if (tick == LocalPcmCapture.Tick.CLOSED) break
                if (lifecycle.state != DictationCaptureLifecycle.State.LISTENING) ring.invalidate()
                val queue = ring.metrics()
                val next = when {
                    backlogLevel == DictationBacklogMonitor.Level.LOST || queue.lostSamples > 0 ||
                        queue.invalidatedSamples > 0 || actual.backlogLevel == DictationBacklogMonitor.Level.LOST -> DictationBacklogMonitor.Level.LOST
                    queue.pendingFrames > 50 || actual.backlogLevel == DictationBacklogMonitor.Level.BEHIND ->
                        DictationBacklogMonitor.Level.BEHIND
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
