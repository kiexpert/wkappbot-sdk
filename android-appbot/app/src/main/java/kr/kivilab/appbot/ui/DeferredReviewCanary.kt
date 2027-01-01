package kr.kivilab.appbot.ui

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** RAM-only advisory metadata created within a current owner-authorized capture session,
 * with a genuine decoder probe. No persistence,
 * archive overwrite, IME, UI publication or automatic retry. Route changes revoke.
 * The actual capture owner must close this from its Stop/revocation path. */
internal class DeferredReviewCanary(
    private val ownerOptedIn: Boolean,
    private val authorized: () -> Boolean,
    private val retryThreshold: Double,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val maxSamples: Int = 288000,
    private val ttlMs: Long = 30_000,
    private val review: WhisperReviewStore.Capture? = null,
    private val retainRetryPcm: Boolean = true,
    private val measureAcoustic: (Int, () -> WhisperSoundCode.Hint?) -> WhisperSoundCode.Hint? =
        { _, work -> work() },
    private val rankAdvisory: Rank15AdvisoryWorker? = null,
    private val rankAlignment: Rank15AdvisoryContract.AlignmentProvider? = null,
) : AutoCloseable {
    private val worker = Thread.currentThread()
    private val stopped = AtomicBoolean(false)
    private val queue = AtomicReference<DeferredRecognitionQueue?>()
    private var session: String? = null
    private fun workerOnly() = check(Thread.currentThread() === worker)
    private fun allowed() = ownerOptedIn && !stopped.get() && runCatching(authorized).getOrDefault(false) &&
        (review?.isCurrent() != false)
    fun mayProbe(): Boolean { workerOnly(); return allowed() }

    /** True when an archived sentence's alternative text will be kept in the current review overlay (RAM only). */
    fun keepsAlternatives(): Boolean {
        workerOnly()
        return allowed() && review?.isCurrent() == true
    }

    fun admit(key: DeferredRecognitionQueue.Key, pcm: ShortArray, count: Int,
        probe: OfflineWhisperSession.LexicalProbe, allowAcousticHint: Boolean = true,
        optionalCurrent: () -> Boolean = { true },
        altText: String? = null,
    ): Boolean {
        workerOnly()
        if (!allowed()) { close(); return false }
        if (session != null && session != key.session) return false
        session = key.session
        val evidence = probe.evidence
        val newReview = review?.recordArchived(key, evidence, retryThreshold, count, altText) == true
        // Only an actual low-confidence, newly archived opt-in row earns the
        // bounded acoustic pass. No extra ASR or hard gate.
        if (allowAcousticHint && newReview && evidence != null && evidence.geometricMean < retryThreshold &&
            count in 512..minOf(maxSamples,pcm.size) && allowed()) {
            // A newly busy producer or replaced route can invalidate optional
            // work after admission. Stop the borrowed analysis promptly, leave
            // the measured archive row untouched, and never retain PCM to retry.
            // Latch a refusal: transient recovery cannot resurrect this pass.
            var cancelled = false
            val mayAnalyze = {
                if (!cancelled && (!allowed() || !runCatching(optionalCurrent).getOrDefault(false)))
                    cancelled = true
                !cancelled
            }
            val hint = if (mayAnalyze()) measureAcoustic(count) { WhisperSoundCode.hint(pcm,count,mayAnalyze) } else null
            if (hint != null && mayAnalyze()) review?.showNoiseHint(key,hint)
            // Optional independent aligned-syllable module; no production provider
            // and no sentence-to-syllable assumption. Existing hint remains unchanged.
            if (rankAdvisory != null && rankAlignment != null && mayAnalyze()) try {
                rankAlignment.alignedSpan(key, count)?.let {
                    if (mayAnalyze()) rankAdvisory.offer(key, pcm, count, it)
                }
            } catch (_: RuntimeException) { /* advisory only */ }
        }
        if (!allowed()) { close(); return false }
        // The live owner review path opts into measured metadata ONLY, not deferred PCM.
        if (!retainRetryPcm || evidence == null || evidence.geometricMean >= retryThreshold ||
            count !in 1..minOf(maxSamples,pcm.size)) return false
        val q = queue.get() ?: DeferredRecognitionQueue(key.session, retryThreshold, ::allowed, clock,
            maxSamples = maxSamples, ttlMs = ttlMs).also {
            queue.set(it)
            if (!allowed()) { queue.compareAndSet(it,null); it.close(); return false }
        }
        return q.offer(key, pcm, count, evidence, true, probe.reviewText)
    }

    fun retry(abort: () -> Unit, decode: (ShortArray, () -> Boolean) -> String?): DeferredRecognitionQueue.ReviewOnlyCandidate? {
        workerOnly()
        if (!allowed()) { close(); return null }
        val q = queue.get() ?: return null
        return q.retryOne(true, abort, decode)?.also { if (q.mayShow(it)) review?.showRetry(it) }
    }

    fun mayShow(candidate: DeferredRecognitionQueue.ReviewOnlyCandidate): Boolean {
        workerOnly()
        if (!allowed()) { close(); return false }
        return queue.get()?.mayShow(candidate) == true
    }

    fun descriptors(): List<DeferredRecognitionQueue.Descriptor> {
        workerOnly()
        if (!allowed()) { close(); return emptyList() }
        return queue.get()?.descriptors().orEmpty()
    }

    /** Called by the existing frame worker after graph advance; no blocking or text mutation. */
    fun drainRankAdvisory() {
        val rank = rankAdvisory ?: return
        workerOnly()
        if (!allowed()) return
        try { rank.poll()?.let { review?.showRankReview(it.key,it.metadata) } }
        catch (_: RuntimeException) { /* advisory only */ }
    }

    // The capture worker owns route transitions. No old lease survives a new route.
    fun clearRoute() {
        workerOnly(); queue.getAndSet(null)?.close(); rankAdvisory?.clearRoute(); session = null; review?.clearRoute()
    }
    override fun close() { stopped.set(true); queue.getAndSet(null)?.close(); rankAdvisory?.close(); review?.close() }
}
