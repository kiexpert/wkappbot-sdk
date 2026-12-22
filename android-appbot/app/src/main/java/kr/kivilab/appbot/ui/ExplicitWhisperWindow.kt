package kr.kivilab.appbot.ui

/** One owner tap, one bounded fresh PCM window, one review decode. No audio
 * files, network, VAD confidence substitution, repeated attempts or new mic.
 * Only the already authorized capture worker may start/consume the window.
 * UI can request and observe state but never see PCM. */
internal class ExplicitWhisperWindow(
    private val authorized: () -> Boolean,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val decode: (ShortArray, Int) -> OfflineWhisperSession.LexicalProbe?,
) : AutoCloseable {
    enum class Phase { IDLE, WAITING, CAPTURING, DECODING, REVIEW_READY, DISCARDED, CLOSED }
    data class View(val phase: Phase, val key: DeferredRecognitionQueue.Key? = null)
    private val worker = Thread.currentThread()
    private val lock = Any()
    private var state = View(Phase.IDLE)
    private var deadline = 0L
    private var pcm: ShortArray? = null // only allocated/borrowed on worker
    private var used = 0
    private var min = Short.MAX_VALUE.toInt()
    private var max = Short.MIN_VALUE.toInt()
    private fun workerOnly() = check(Thread.currentThread() === worker)
    private fun allowed() = runCatching(authorized).getOrDefault(false)
    fun view(): View = synchronized(lock) { if (!allowed()) View(Phase.CLOSED) else state }

    /** Called only by visible/focused owner UI through the existing service gate. */
    fun request(): Boolean = synchronized(lock) {
        if (!allowed() || state.phase !in setOf(Phase.IDLE,Phase.REVIEW_READY,Phase.DISCARDED)) return false
        deadline = clock() + WAIT_MS
        state = View(Phase.WAITING)
        true
    }

    /** Called after a true empty read on still-current non-silenced route, never
     * from a read of already buffered frames. Existing utterance must be clear. */
    fun tryStart(freshBoundary: Boolean): Boolean {
        workerOnly()
        synchronized(lock) {
            if (state.phase != Phase.WAITING) return false
            if (!allowed() || clock() >= deadline) { state=View(Phase.DISCARDED); return false }
            if (!freshBoundary) return false
            pcm=ShortArray(SAMPLES)
            used=0; min=Short.MAX_VALUE.toInt(); max=Short.MIN_VALUE.toInt()
            deadline=clock()+CAPTURE_MS
            state=View(Phase.CAPTURING)
            return true
        }
    }

    fun isCapturing(): Boolean = synchronized(lock) { state.phase == Phase.CAPTURING }

    /** Called every worker tick, including zero frames. Unread/expired windows
     * are scrubbed; no endless rolling capture. */
    fun expireOrCancel(backlogSafe: Boolean) {
        workerOnly()
        synchronized(lock) {
            if (state.phase == Phase.WAITING && (!allowed() || clock() >= deadline)) state=View(Phase.DISCARDED)
            if (state.phase == Phase.CAPTURING && (!allowed() || !backlogSafe || clock() >= deadline)) {
                scrub(); state=View(Phase.DISCARDED)
            }
            if (state.phase == Phase.CLOSED) scrub()
        }
    }

    /** Returns false when this frame belongs to normal dictation instead.
     * During the explicit capture, every new sample belongs only to this mode;
     * VAD is deliberately not a discard gate for quiet speech. */
    fun consume(frame: ShortArray, length: Int, backlogSafe: Boolean,
        archiveReview: (ShortArray, Int, OfflineWhisperSession.LexicalProbe) -> DeferredRecognitionQueue.Key?): Boolean {
        workerOnly()
        val buffer: ShortArray
        synchronized(lock) {
            if (state.phase != Phase.CAPTURING) return false
            if (!allowed() || !backlogSafe || clock() >= deadline || length !in 1..minOf(frame.size,320)) {
                scrub(); state=View(Phase.DISCARDED); return true
            }
            buffer=checkNotNull(pcm)
            val take=minOf(length, SAMPLES-used)
            frame.copyInto(buffer,used,0,take)
            for (i in 0 until take) { val v=frame[i].toInt(); min=minOf(min,v); max=maxOf(max,v) }
            used+=take
            if (used < SAMPLES) return true
            // Reject only provable digital silence/constant signal, not low amplitude
            // speech or a false Silero negative. Other noise can still give ASR
            // guesses; all output is review-only and never eligible automatically.
            if (min == max) { scrub(); state=View(Phase.DISCARDED); return true }
            state=View(Phase.DECODING)
        }
        var key: DeferredRecognitionQueue.Key? = null
        try {
            if (allowed()) {
                val probe=decode(buffer,SAMPLES)
                if (probe != null && probe.reviewText.isNotBlank() && allowed()) {
                    key=archiveReview(buffer,SAMPLES,probe)
                }
            }
        } finally {
            synchronized(lock) {
                scrub()
                if (state.phase == Phase.DECODING) state=if (key != null && allowed())
                    View(Phase.REVIEW_READY,key) else View(Phase.DISCARDED)
            }
        }
        // A final split-frame remainder is intentionally excluded, never given
        // to two recognizers at once. Input chunk <=320; no repeated decode.
        return true
    }

    /** Worker route loss revokes old incomplete PCM and pending tap. */
    fun clearRoute() {
        workerOnly()
        synchronized(lock) {
            scrub()
            if (state.phase !in setOf(Phase.IDLE,Phase.CLOSED)) state=View(Phase.DISCARDED)
        }
    }

    /** Cross-thread Stop revokes before native cancellation. Only worker scrubs
     * active PCM so it cannot race a borrowed native decode buffer. */
    override fun close() = synchronized(lock) {
        state=View(Phase.CLOSED)
        if (Thread.currentThread() === worker) scrub()
    }

    private fun scrub() { pcm?.fill(0); pcm=null; used=0; min=0; max=0 }
    companion object {
        const val SAMPLES=80_000 // exactly 5 seconds at 16 kHz, at most 160 KB PCM
        const val WAIT_MS=2_000L
        const val CAPTURE_MS=8_000L
    }
}
