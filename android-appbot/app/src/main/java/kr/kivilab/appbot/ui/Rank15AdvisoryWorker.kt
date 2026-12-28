package kr.kivilab.appbot.ui

/** Optional review worker. At most one actively borrowed and one waiting aligned
 * span, max 32KB PCM each. No archive, renderer, ASR, speaker or text callbacks.
 * Results polled by the original frame worker under existing authorized review scope. */
internal class Rank15AdvisoryWorker(
    private val expected: Rank15AdvisoryContract.Descriptor,
    private val authorized: () -> Boolean,
    private val open: () -> Rank15AdvisoryContract.Engine?,
) : AutoCloseable {
    enum class Availability { NOT_OPENED, READY, UNAVAILABLE, CLOSED }
    data class Receipt(val key: DeferredRecognitionQueue.Key, val metadata: Rank15AdvisoryContract.Metadata)
    private data class Work(val generation: Long, val key: DeferredRecognitionQueue.Key,
        val pcm: ShortArray, val prefix: Int?)
    private val lock = Object()
    private var generation = 0L
    private var latest: DeferredRecognitionQueue.Key? = null
    private var pending: Work? = null
    private var receipt: Receipt? = null
    private var activeSamples = 0
    private var stopped = false
    private var worker: Thread? = null
    private var state = Availability.NOT_OPENED
    fun availability(): Availability = synchronized(lock) { state }
    private fun permitted() = try { authorized() } catch (_: RuntimeException) { false }
    private fun clearPending() { pending?.pcm?.fill(0); pending = null }
    private fun current(w: Work) = !stopped && generation == w.generation && latest == w.key && permitted()

    /** The capture worker copies only exact provider-aligned span, never full
     * sentence or arbitrary truncation. No waiting for optional decode. */
    fun offer(key: DeferredRecognitionQueue.Key, borrowed: ShortArray, count: Int,
        span: Rank15AdvisoryContract.Span): Boolean = synchronized(lock) {
        if (stopped || state == Availability.UNAVAILABLE) return false
        if (!permitted()) { close(); return false }
        if (key.session.isBlank() || key.sequence < 0 || key.spokenAt < 0 ||
            count !in 1..borrowed.size || span.end > count || span.start < 0 ||
            span.end - span.start !in 512..Rank15AdvisoryContract.MAX_SAMPLES ||
            latest?.let { it.session != key.session || it.sequence >= key.sequence } == true) return false
        clearPending()
        val copy = borrowed.copyOfRange(span.start,span.end)
        if (!permitted()) { copy.fill(0); close(); return false }
        latest = key; receipt = null
        pending = Work(generation,key,copy,span.quietPrefix)
        if (worker == null) try {
            worker = Thread({ run() },"appbot-rank15-advisory").apply { isDaemon = true; start() }
        } catch (_: RuntimeException) {
            clearPending(); state = Availability.UNAVAILABLE; return false
        }
        lock.notifyAll()
        true
    }

    /** Only frame worker polls; route reset and Stop invalidate pending/results immediately. */
    fun poll(): Receipt? = synchronized(lock) {
        if (stopped) return null
        if (!permitted()) { close(); return null }
        receipt.also { receipt = null }
    }
    fun clearRoute() = synchronized(lock) {
        if (stopped) return
        if (generation == Long.MAX_VALUE) { close(); return }
        generation++; latest = null; receipt = null; clearPending(); lock.notifyAll()
    }
    override fun close() { synchronized(lock) {
        stopped = true; state = Availability.CLOSED; latest = null; receipt = null
        clearPending(); lock.notifyAll()
    } }

    private fun run() {
        var engine: Rank15AdvisoryContract.Engine? = null
        try {
            while (true) {
                val w = synchronized(lock) {
                    while (!stopped && pending == null) lock.wait()
                    if (stopped) return
                    checkNotNull(pending).also { pending = null; activeSamples = it.pcm.size }
                }
                try {
                    if (!synchronized(lock) { current(w) }) continue
                    if (engine == null) {
                        engine = try { open() } catch (_: java.io.IOException) { null } catch (_: RuntimeException) { null }
                        if (engine?.descriptor != expected) {
                            synchronized(lock) { if (!stopped) state = Availability.UNAVAILABLE; clearPending() }
                            return
                        }
                        synchronized(lock) { if (!stopped) state = Availability.READY }
                    }
                    if (!synchronized(lock) { current(w) }) continue
                    val result = try { engine.review(w.pcm,w.pcm.size,w.prefix) } catch (_: RuntimeException) { null }
                    synchronized(lock) {
                        if (current(w) && result?.descriptor == expected)
                            receipt = Receipt(w.key,result)
                    }
                } finally { w.pcm.fill(0); synchronized(lock) { activeSamples = 0 } }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            synchronized(lock) { if (!stopped) state = Availability.UNAVAILABLE; clearPending() }
            try { engine?.close() } catch (_: RuntimeException) { /* advisory only */ }
        }
    }
    internal fun ownedSamplesForTest(): Int = synchronized(lock) { activeSamples + (pending?.pcm?.size ?: 0) }
    /** Host-only proof helper: owner Stop never joins this optional worker. */
    internal fun joinForTest(ms: Long) { val t = synchronized(lock) { worker }; t?.join(ms); check(t?.isAlive != true) }
}
