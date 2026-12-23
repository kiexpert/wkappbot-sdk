package kr.kivilab.appbot.ui

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host integration seam only. Uses the actual LocalPcmCapture and result route.
 * The producer owns the source and lifecycle, the decoder owns its borrowed frame.
 * The queue conveys audio provenance, not authority to publish an utterance.
 */
internal class AsyncCaptureRing(private val capacity: Int) {
    companion object { const val FRAME_SAMPLES = 320 }
    init { require(capacity > 0 && capacity <= 5_000) } // experiment, no production capacity decision
    enum class Offer { ACCEPTED, FULL, CLOSED }
    data class Frame(
        val route: OfflineDictationResults.Route, val sequence: Long, val count: Int,
        val readAtNanos: Long, val gapBefore: Boolean,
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

    @Synchronized fun offer(route: OfflineDictationResults.Route, source: ShortArray, count: Int, readAtNanos: Long): Offer {
        require(count in 1..minOf(FRAME_SAMPLES, source.size))
        if (closed) return Offer.CLOSED
        if (currentRoute !== route) {
            invalidateLocked()
            currentRoute = route
        }
        val sequence = next++
        if (size == capacity) {
            lost += count
            return Offer.FULL
        }
        val idx = (head + size) % capacity
        source.copyInto(pcm, idx * FRAME_SAMPLES, 0, count)
        lengths[idx] = count
        timestamps[idx] = readAtNanos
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
    @Synchronized fun isWipedForTest() = pcm.all { it == 0.toShort() } &&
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

/** Instantiate on producer and invoke tick/close only on that same thread. */
internal class AsyncCaptureProducer(
    private val lifecycle: DictationCaptureLifecycle,
    owner: DictationCaptureLifecycle.Capture,
    source: LocalPcmCapture.Source,
    private val ring: AsyncCaptureRing,
    private val permitted: () -> Boolean,
    private val nowNanos: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val stopping = AtomicBoolean(false)
    private val thread = Thread.currentThread()
    private val pump = LocalPcmCapture(lifecycle, owner, source, ::authorized) { route, buffer, count ->
        // Metadata follows actual production; not later consumer time and not exact acoustic onset.
        if (authorized()) ring.offer(route, buffer, count, nowNanos())
    }

    fun authorized() = !stopping.get() && permitted()
    fun requestStop() {
        stopping.set(true)
        // No source operation here. In-flight decoder must still recheck authorization and
        // result gate; source release occurs on producer before any new session.
        ring.close()
    }

    fun tick(): LocalPcmCapture.Tick {
        check(Thread.currentThread() === thread)
        val result = pump.tick()
        if (result == LocalPcmCapture.Tick.CLOSED) ring.close()
        else if (lifecycle.state != DictationCaptureLifecycle.State.LISTENING) ring.invalidate()
        return result
    }

    override fun close() {
        check(Thread.currentThread() === thread)
        requestStop()
        pump.close()
    }
}

/**
 * Decoder-owned borrowing boundary. Decode is intentionally separate from publishing.
 * The real pipeline currently publishes inside lexical-probe callbacks, so that path
 * will need equivalent route checks and cancellation before wiring this into Android.
 * publish must still use OfflineDictationResults' opaque route/utterance boundary.
 */
internal class AsyncCaptureConsumer<T>(
    private val ring: AsyncCaptureRing,
    private val authorized: () -> Boolean,
    private val resetContinuity: () -> Unit,
    private val decode: (AsyncCaptureRing.Frame, ShortArray) -> T,
    private val publish: (AsyncCaptureRing.Frame, T) -> Unit,
) {
    enum class Step { WAIT, STALE, DELIVERED }
    private val buffer = ShortArray(AsyncCaptureRing.FRAME_SAMPLES)
    private var route: OfflineDictationResults.Route? = null
    private val thread = Thread.currentThread()

    fun step(): Step {
        check(Thread.currentThread() === thread)
        try {
            val frame = ring.poll(buffer) ?: run {
                val previous = route
                if (previous != null && (!authorized() || !ring.isCurrent(previous))) {
                    resetContinuity()
                    route = null
                }
                return Step.WAIT
            }
            if (!authorized() || !ring.isCurrent(frame.route)) return Step.STALE
            if (route !== frame.route || frame.gapBefore) {
                resetContinuity() // discard unfinished utterance as well as recognizer state
                route = frame.route
            }
            val observation = decode(frame, buffer)
            if (!authorized() || !ring.isCurrent(frame.route)) {
                resetContinuity()
                route = null
                return Step.STALE
            }
            publish(frame, observation) // caller uses the exact result gate; no trust in this precheck
            return Step.DELIVERED
        } finally {
            buffer.fill(0)
        }
    }
}
