package kr.kivilab.appbot.ui

/**
 * One nonblocking pull at a time on the capture worker. This owns a single rolling PCM buffer,
 * never opens files, and lends the buffer only for the synchronous decoder callback.
 */
internal class LocalPcmCapture(
    private val lifecycle: DictationCaptureLifecycle,
    private val owner: DictationCaptureLifecycle.Capture,
    private val source: Source,
    private val authorized: () -> Boolean,
    private val consume: (OfflineDictationResults.Route, ShortArray, Int) -> Unit,
) : AutoCloseable {
    interface Source : AutoCloseable {
        fun read(buffer: ShortArray): Int
        /** Null: route not known or currently silenced. */
        fun activeDeviceId(): Int?
        val needsRestart: Boolean get() = false
        fun restartAfterDiscontinuity(): Boolean = false
        /** Verified stereo only: both channels' energy in the frame [read] last returned. */
        fun frameEnergy(): ChannelEnergy? = null
        fun frameAccepted() {}
        /** How many samples can wait unread before the platform drops them. */
        val capacitySamples: Int get() = DictationRecordBuffer.BACKLOG_BYTES / 2
    }
    enum class Tick { FRAME, WAIT, CLOSED }

    private val input = lifecycle.attachInput(owner)
    private val buffer = ShortArray(320)
    private var closed = false
    private var lastDevice: Int? = null
    private var restartArmed = false
    private val monitor = DictationBacklogMonitor(source.capacitySamples)
    val backlogLevel get() = monitor.level
    val currentPressureLevel get() = monitor.currentPressureLevel
    val estimatedLostSamples get() = monitor.estimatedLostSamples
    /** Estimate accumulated samples after a synchronous decode without another microphone read. */
    fun refreshBacklogEstimate(): DictationBacklogMonitor.Level = monitor.onRead(0)

    /** The last tick delivered a full frame, so more audio may already be waiting: the worker must not pause. */
    var backlogged = false
        private set

    fun tick(): Tick {
        backlogged = false
        if (closed) return Tick.CLOSED
        try {
            val key = input ?: return finish()
            if (!lifecycle.isCurrentInput(key) || !authorized()) return finish()
            if (restartArmed) {
                // Previous tick already retired the result route and returned WAIT.
                // Async producer invalidates the old FIFO before reaching this tick.
                restartArmed = false
                monitor.sourceRetired()
                if (!source.restartAfterDiscontinuity() || !authorized()) return finish()
                monitor.updateCapacity(source.capacitySamples)
                lastDevice = null
                return Tick.WAIT
            }
            val before = source.activeDeviceId()
            if (before == null || (lastDevice != null && lastDevice != before)) {
                lifecycle.read(key, 0, silenced = true)
            }
            val count = source.read(buffer)
            if (count < 0 || count > buffer.size || !authorized()) return finish()
            if (source.needsRestart) {
                lifecycle.read(key, 0, silenced = true)
                restartArmed = true
                return Tick.WAIT
            }
            monitor.onRead(count)
            val after = source.activeDeviceId()
            lastDevice = after
            if (before == null || before != after) {
                lifecycle.read(key, count, silenced = true)
                return Tick.WAIT
            }
            val route = lifecycle.read(key, count, silenced = false) ?: return Tick.WAIT
            consume(route, buffer, count)
            if (authorized()) source.frameAccepted()
            backlogged = count == buffer.size
            return Tick.FRAME
        } catch (failure: RuntimeException) {
            // Do not log the failure here: inference backends can embed transcript data in it.
            return finish()
        } finally {
            buffer.fill(0)
        }
    }

    private fun finish(): Tick {
        close()
        return Tick.CLOSED
    }

    override fun close() {
        if (closed) return
        closed = true
        buffer.fill(0)
        val current = input?.let(lifecycle::isCurrentInput) == true
        if (current) owner.revoke()
        try {
            source.close()
        } finally {
            // Physical input release must not wait on an already-admitted archive write.
            if (current) lifecycle.stop(owner)
        }
    }
}
