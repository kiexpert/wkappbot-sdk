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
    private var lost = 0L

    var level = Level.KEEPING_UP
        private set

    fun updateCapacity(samples: Int) {
        val next = maxOf(samples, RATE).toLong()
        if (next == capacity) return
        resetQueue(next)
    }

    /** Recorder replacement discards its queued samples even if capacity stays identical. */
    fun sourceRestarted(samples: Int, atNanos: Long) {
        // Time spent opening the replacement does not belong to the discarded queue.
        val start = startNanos
        if (start != null && (atNanos - start) / 1_000 * RATE / 1_000_000 - read - lost > 0)
            level = Level.LOST
        resetQueue(maxOf(samples, RATE).toLong())
    }

    private fun resetQueue(next: Long) {
        capacity = next
        startNanos = null
        read = 0L
        lost = 0L
        if (level != Level.LOST) level = Level.KEEPING_UP
    }

    fun onRead(samples: Int): Level {
        val now = nanoTime()
        val start = startNanos ?: run {
            if (samples <= 0) return level
            (now - samples * 1_000_000_000L / RATE).also { startNanos = it }
        }
        read += samples
        var pending = (now - start) / 1_000 * RATE / 1_000_000 - read - lost
        if (pending > capacity) {
            lost += pending - capacity
            pending = capacity
            level = Level.LOST // stays until the next session: what is gone does not come back
        } else if (level != Level.LOST) {
            if (pending > capacity / 2) level = Level.BEHIND
            else if (pending < capacity / 4) level = Level.KEEPING_UP
        }
        return level
    }

    private companion object { const val RATE = 16_000 }
}

/** Written by the capture worker, read by the screen. */
internal object DictationBacklog {
    @Volatile var level = DictationBacklogMonitor.Level.KEEPING_UP
}
