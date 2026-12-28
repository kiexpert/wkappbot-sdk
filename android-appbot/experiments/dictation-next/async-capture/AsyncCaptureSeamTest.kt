package kr.kivilab.appbot.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

internal object AsyncCaptureSeamTest {
    private class Mic : LocalPcmCapture.Source {
        private val owner = Thread.currentThread()
        var device: Int? = 1
        var reads = 0
        var closes = 0
        override val capacitySamples = 320_000
        override fun read(buffer: ShortArray): Int {
            check(Thread.currentThread() === owner)
            reads++
            buffer.fill(reads.toShort())
            return buffer.size
        }
        override fun activeDeviceId(): Int? {
            check(Thread.currentThread() === owner)
            return device
        }
        override fun close() {
            check(Thread.currentThread() === owner)
            closes++
        }
    }

    private class Fixture(capacity: Int = 4_500) : AutoCloseable {
        val archives = mutableListOf<String>()
        val results = OfflineDictationResults({ _, _, _, text, _ ->
            synchronized(archives) { archives.add(text) }
            OfflineDictationResults.Write.INSERTED
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val mic = Mic()
        val allowed = AtomicBoolean(true)
        val ring = AsyncCaptureRing(capacity)
        private var time = 0L
        val producer = AsyncCaptureProducer(lifecycle, owner, mic, ring, allowed::get) { time += 20_000_000L; time }
        fun tick() = producer.tick()
        fun add(count: Int) { repeat(count) { check(tick() == LocalPcmCapture.Tick.FRAME) } }
        override fun close() { producer.close(); check(mic.closes == 1); check(ring.isWipedForTest()) }
    }

    private fun await(latch: CountDownLatch) = check(latch.await(5, TimeUnit.SECONDS))
    private fun worker(block: () -> Unit): Pair<Thread, AtomicReference<Throwable?>> {
        val error = AtomicReference<Throwable?>(null)
        return thread { try { block() } catch (t: Throwable) { error.set(t) } } to error
    }
    private fun join(worker: Pair<Thread, AtomicReference<Throwable?>>) {
        worker.first.join(5_000)
        check(!worker.first.isAlive)
        worker.second.get()?.let { throw it }
    }
    private fun archive(results: OfflineDictationResults, route: OfflineDictationResults.Route, text: String): OfflineDictationResults.Outcome {
        val key = results.beginUtterance(route) ?: return OfflineDictationResults.Outcome.REJECTED
        return results.submitFinal(key, 0, text, OfflineDictationResults.Evidence.CONFIRMED_CAPTION)
    }

    // Genuinely blocked consumer on a separate thread, simulated 74.26s input with no wall-clock wait.
    private fun backlogSurvivesBlockedDecoder() = Fixture().use { f ->
        f.add(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w = worker {
            val frame = ShortArray(320)
            try {
                val first = checkNotNull(f.ring.poll(frame))
                check(first.sequence == 0L && frame.all { it == 1.toShort() })
                entered.countDown()
                await(release)
                check(f.ring.isCurrent(first.route))
                repeat(3_713) { i ->
                    val next = checkNotNull(f.ring.poll(frame))
                    check(next.route === first.route && next.sequence == i + 1L && !next.gapBefore)
                    check(next.readAtNanos == (i + 2L) * 20_000_000)
                    check(frame.all { it == (i + 2).toShort() })
                }
                check(f.ring.poll(frame) == null)
            } finally { frame.fill(0) }
        }
        try {
            await(entered)
            val started = System.nanoTime()
            f.add(3_713)
            val elapsed = System.nanoTime() - started
            check(f.ring.metrics() == AsyncCaptureRing.Metrics(3_713, 0, 0))
            println("74.26s simulated backlog: 3713/3713 frames; producer elapsed ${elapsed / 1e6} ms, no PCM loss")
        } finally { release.countDown() }
        join(w)
        check(f.ring.isWipedForTest())
    }

    private fun overflowIsExplicitAndBreaksContinuity() = Fixture(3).use { f ->
        f.add(5)
        check(f.ring.metrics() == AsyncCaptureRing.Metrics(3, 640, 0))
        val frame = ShortArray(320)
        try {
            repeat(3) { i ->
                val got = checkNotNull(f.ring.poll(frame))
                check(got.sequence == i.toLong() && !got.gapBefore)
                check(frame.all { it == (i+1).toShort() })
            }
            f.add(1)
            val resumed = checkNotNull(f.ring.poll(frame))
            check(resumed.sequence == 5L && resumed.gapBefore && frame.all { it == 6.toShort() })
            check(f.ring.metrics().lostSamples == 640L)
        } finally { frame.fill(0) }
    }

    private fun overflowThenRouteReplacementPurgesEntireOldQueue() = Fixture(2).use { f ->
        f.add(3)
        check(f.ring.metrics() == AsyncCaptureRing.Metrics(2, 320, 0))
        f.mic.device = 2
        f.add(1)
        check(f.ring.metrics() == AsyncCaptureRing.Metrics(1, 320, 640))
        val frame = ShortArray(320)
        try {
            val new = checkNotNull(f.ring.poll(frame))
            check(new.sequence == 0L && !new.gapBefore && frame.all { it == 4.toShort() })
            check(f.ring.poll(frame) == null && f.ring.isWipedForTest())
        } finally { frame.fill(0) }
    }

    private fun consumerResetsGapAndWipesBorrowedPcm() = Fixture(2).use { f ->
        val events = mutableListOf<String>()
        var borrowed: ShortArray? = null
        val consumer = AsyncCaptureConsumer(
            f.ring, f.producer::authorized,
            resetContinuity = { events.add("reset") },
            decode = { frame, pcm ->
                borrowed = pcm
                events.add("decode${frame.sequence}")
                pcm[0].toInt()
            },
            publish = { frame, value -> events.add("publish${frame.sequence}:$value") },
        )
        f.add(3)
        check(consumer.step() == AsyncCaptureConsumer.Step.DELIVERED)
        check(checkNotNull(borrowed).all { it == 0.toShort() })
        check(consumer.step() == AsyncCaptureConsumer.Step.DELIVERED)
        f.add(1)
        check(consumer.step() == AsyncCaptureConsumer.Step.DELIVERED)
        check(events == listOf("reset", "decode0", "publish0:1", "decode1", "publish1:2",
            "reset", "decode3", "publish3:4"))
        check(checkNotNull(borrowed).all { it == 0.toShort() })
        check(f.ring.metrics().lostSamples == 320L)
    }

    private fun consumerRejectsLateObservationAndClearsScratch() = Fixture().use { f ->
        f.add(2)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w = worker {
            var resets = 0
            var publishes = 0
            var borrowed: ShortArray? = null
            val consumer = AsyncCaptureConsumer(f.ring, f.producer::authorized,
                resetContinuity = { resets++ },
                decode = { _, pcm -> borrowed = pcm; entered.countDown(); await(release); "late" },
                publish = { _, _ -> publishes++ },
            )
            check(consumer.step() == AsyncCaptureConsumer.Step.STALE)
            check(resets == 2 && publishes == 0 && checkNotNull(borrowed).all { it == 0.toShort() })
        }
        try {
            await(entered)
            f.mic.device = null
            check(f.tick() == LocalPcmCapture.Tick.WAIT)
        } finally { release.countDown() }
        join(w)
        check(f.ring.isWipedForTest())
    }

    private fun invalidateBlockedDecoder(kind: String) = Fixture().use { f ->
        f.add(4)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val oldResult = AtomicReference<OfflineDictationResults.Outcome?>(null)
        val oldRoute = AtomicReference<OfflineDictationResults.Route?>(null)
        val w = worker {
            val frame = ShortArray(320)
            try {
                val first = checkNotNull(f.ring.poll(frame))
                oldRoute.set(first.route)
                val key = checkNotNull(f.results.beginUtterance(first.route))
                check(f.results.partial(key, 0, "synthetic", true))
                entered.countDown()
                await(release)
                // Even a maliciously late decoder bypassing advisory ring check cannot archive.
                oldResult.set(f.results.submitFinal(key, 1, "stale", OfflineDictationResults.Evidence.CONFIRMED_CAPTION))
            } finally { frame.fill(0) }
        }
        try {
            await(entered)
            when (kind) {
                "route" -> { f.mic.device = 2; f.add(1); check(f.ring.metrics().pendingFrames == 1) }
                "mute" -> { f.mic.device = null; check(f.tick() == LocalPcmCapture.Tick.WAIT); check(f.ring.metrics().pendingFrames == 0) }
                "stop" -> {
                    // A non-producer thread requests Stop; it must not close the AudioRecord.
                    val stop = worker { repeat(3) { f.producer.requestStop() } }
                    join(stop)
                    check(f.mic.closes == 0 && f.ring.isWipedForTest())
                    repeat(3) { check(f.tick() == LocalPcmCapture.Tick.CLOSED && f.mic.closes == 1) }
                }
                "revoke" -> {
                    f.allowed.set(false)
                    check(f.tick() == LocalPcmCapture.Tick.CLOSED && f.mic.closes == 1)
                }
                else -> error("kind")
            }
            check(!f.ring.isCurrent(checkNotNull(oldRoute.get())))
            check(f.ring.metrics().invalidatedSamples == 960L)
            check(f.results.currentPreview(checkNotNull(oldRoute.get())) == null)
            check(f.results.beginUtterance(checkNotNull(oldRoute.get())) == null)
        } finally { release.countDown() }
        join(w)
        check(oldResult.get() == OfflineDictationResults.Outcome.REJECTED && f.archives.isEmpty())
        if (kind == "route" || kind == "mute") {
            if (kind == "mute") { f.mic.device = 3; f.add(1) }
            val frame = ShortArray(320)
            try {
                val current = checkNotNull(f.ring.poll(frame))
                check(current.route !== oldRoute.get() && current.sequence == 0L && current.gapBefore.not())
                check(archive(f.results, current.route, "fresh") == OfflineDictationResults.Outcome.ARCHIVED)
                check(f.archives == listOf("fresh"))
            } finally { frame.fill(0) }
        }
        println("PASS blocked decode invalidation: $kind; stale final rejected, queued stale PCM cleared")
    }

    @JvmStatic fun main(args: Array<String>) {
        backlogSurvivesBlockedDecoder()
        overflowIsExplicitAndBreaksContinuity()
        overflowThenRouteReplacementPurgesEntireOldQueue()
        consumerResetsGapAndWipesBorrowedPcm()
        consumerRejectsLateObservationAndClearsScratch()
        listOf("route", "mute", "stop", "revoke").forEach(::invalidateBlockedDecoder)
        println("PASS 9 host seam cases, exact SDK capture/lifecycle/results; no actual microphone")
    }
}
