package kr.kivilab.appbot.ui

/**
 * The record buffer drops audio silently once it is full. Estimate what is waiting in it from the clock (16 kHz
 * since the first read, minus what was read), so the screen can say that dictation is behind or that speech was lost.
 */
internal class DictationBacklogMonitor(
    capacitySamples: Int,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    enum class Level { KEEPING_UP, BEHIND, LOST }

    // At least one second of slack: scheduling jitter on a tiny fallback buffer must not read as loss.
    private var capacity = maxOf(capacitySamples, RATE).toLong()
    private var startNanos: Long? = null
    private var read = 0L
    private var epochLost = 0L
    private var totalLost = 0L
    internal val estimatedLostSamples get() = totalLost

    var level = Level.KEEPING_UP
        private set
    /** Current buffer pressure may recover even after the historical LOST flag. */
    var currentPressureLevel = Level.KEEPING_UP
        private set

    fun onRead(samples: Int): Level {
        val now = nanoTime()
        val start = startNanos ?: run {
            if (samples <= 0) return level
            (now - samples * 1_000_000_000L / RATE).also { startNanos = it }
        }
        read += samples
        var pending = (now - start) / 1_000 * RATE / 1_000_000 - read - epochLost
        if (pending > capacity) {
            val newlyLost = pending - capacity
            epochLost += newlyLost
            totalLost += newlyLost
            pending = capacity
            level = Level.LOST // stays until the next session: what is gone does not come back
        }
        if (pending > capacity / 2) currentPressureLevel = Level.BEHIND
        else if (pending < capacity / 4) currentPressureLevel = Level.KEEPING_UP
        if (level != Level.LOST) level = currentPressureLevel
        return level
    }

    /** Runtime format fallback discards the old recorder queue and breaks audio continuity.
     * Count the estimated remaining old epoch exactly once; the next recorder starts clean. */
    fun sourceRetired() {
        val start = startNanos
        if (start != null) {
            val pending = (nanoTime() - start) / 1_000 * RATE / 1_000_000 - read - epochLost
            val discarded = pending.coerceAtLeast(0)
            totalLost += discarded
            if (discarded > 0) level = Level.LOST
        }
        startNanos = null
        read = 0
        epochLost = 0
        currentPressureLevel = Level.KEEPING_UP
        if (level != Level.LOST) level = Level.KEEPING_UP
    }

    fun updateCapacity(samples: Int) { capacity = maxOf(samples, RATE).toLong() }

    private companion object { const val RATE = 16_000 }
}

/** Written by the capture worker, read by the screen. */
internal object DictationBacklog {
    @Volatile var level = DictationBacklogMonitor.Level.KEEPING_UP
        set(value) {
            // Capture publishes every frame; only transitions need the UI event lock.
            if (field == value) return
            field = value
            DictationStatusTimeline.events.backlog(value)
        }
}
