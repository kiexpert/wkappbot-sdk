package kr.kivilab.appbot.ui

import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Runs final (endpoint) decodes beside the frame worker, so a slow sentence does not stop live words.
 *
 * Only the decode runs on the second thread. Every method here is called on the frame worker, which also
 * applies results, strictly in the order the sentences ended. Queue-owned audio, including abandoned native work, is bounded by [boundSamples] (or one oversized utterance):
 * beyond it the oldest waiting sentence is archived from its live words instead of its decode. A sentence
 * that has no live words is never dropped: the frame worker waits for its decode (captured audio stays in
 * the bounded ring).
 */
internal class DictationFinalQueue(private val boundSamples: Int = BOUND_SAMPLES) : AutoCloseable {
    class Final(
        val route: OfflineDictationResults.Route,
        val key: OfflineDictationResults.Utterance,
        val order: Long,
        val pending: OfflineDictationPipeline.Observation.PendingFinal,
        /** The live words on screen when the sentence ended, if any. */
        val liveText: String?,
    )
    /** How often the audio bound was reached, and what happened then. */
    data class Backlog(val archivedFromLive: Long, val waitedAtBound: Long)

    private class Waiting(val final: Final) {
        lateinit var decoded: Future<OfflineDictationPipeline.Decoded?>
        private var started = false
        private var finished = false
        private var abandoned = false
        /** The worker must claim before borrowing PCM. Pending abandonment can wipe immediately. */
        @Synchronized fun claim(): Boolean {
            if (abandoned) return false
            started = true
            return true
        }
        @Synchronized fun abandon(): Boolean {
            abandoned = true
            return if (started && !finished) true else { final.pending.wipe(); false }
        }
        @Synchronized fun finish() {
            finished = true
            if (abandoned) final.pending.wipe()
        }
    }

    private val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
        { Thread(it, "appbot-offline-final") })
    private val waiting = ArrayDeque<Waiting>()
    // At most one abandoned decode can still borrow PCM: the single running worker.
    private var abandoned: Waiting? = null
    @Volatile private var closed = false
    @Volatile var backlog = Backlog(0, 0)
        private set

    val idle: Boolean get() = waiting.isEmpty() && abandoned?.decoded?.isDone != false

    /** [current] is asked on the decode thread right before decoding; a revoked sentence is never decoded.
     * [fromLive] archives a sentence from its live words when the bound is reached. */
    fun submit(final: Final, current: () -> Boolean, apply: (Final, OfflineDictationPipeline.Decoded?) -> Unit,
        fromLive: (Final) -> Unit) {
        // The caller has already made one new utterance copy. Before submitting it,
        // bound actual queue ownership, including the single abandoned running decode.
        val limit = maxOf(boundSamples, final.pending.pcm.size).toLong()
        try {
            while (ownedSamples() + final.pending.pcm.size > limit) {
                val oldest = waiting.firstOrNull()
                if (oldest == null) {
                    // An in-flight abandoned decode still owns audio. Neither cancel nor
                    // wipe its borrowed native buffer; wait as for an unpreviewed sentence.
                    backlog = backlog.copy(waitedAtBound = backlog.waitedAtBound + 1)
                    finishAbandoned(wait = true)
                } else if (oldest.decoded.isDone) applyOldest(apply)
                else if (oldest.final.liveText.isNullOrBlank()) {
                    backlog = backlog.copy(waitedAtBound = backlog.waitedAtBound + 1)
                    applyOldest(apply)
                } else {
                    waiting.removeFirst()
                    backlog = backlog.copy(archivedFromLive = backlog.archivedFromLive + 1)
                    try { fromLive(oldest.final) } finally { abandon(oldest) }
                }
            }
            check(!closed)
        } catch (failure: Throwable) {
            final.pending.wipe()
            throw failure
        }
        val entry = Waiting(final)
        entry.decoded = try {
            executor.submit<OfflineDictationPipeline.Decoded?> decode@{
                if (!entry.claim()) return@decode null
                try { if (!closed && current()) final.pending.decode() else null }
                finally { entry.finish() }
            }
        } catch (failure: RejectedExecutionException) {
            final.pending.wipe()
            throw failure
        }
        waiting.addLast(entry)
    }

    private fun abandon(entry: Waiting) {
        if (entry.abandon()) {
            finishAbandoned()
            check(abandoned == null)
            abandoned = entry
        } else {
            // The synchronized claim precludes a concurrent reader. Clearing the
            // FutureTask callable and removing it also releases the queued object.
            entry.decoded.cancel(false)
            executor.remove(entry.decoded as Runnable)
        }
    }

    private fun finishAbandoned(wait: Boolean = false) {
        val entry = abandoned ?: return
        if (wait) {
            try { entry.decoded.get() } catch (_: ExecutionException) { /* review already archived */ }
        }
        if (entry.decoded.isDone) abandoned = null
    }

    private fun ownedSamples(): Long {
        finishAbandoned()
        return waiting.sumOf { it.final.pending.pcm.size.toLong() } +
            (abandoned?.final?.pending?.pcm?.size ?: 0)
    }

    /** Applies the finished sentences at the head; never waits. */
    fun drain(apply: (Final, OfflineDictationPipeline.Decoded?) -> Unit) {
        finishAbandoned()
        while (waiting.firstOrNull()?.decoded?.isDone == true) applyOldest(apply)
    }

    private fun applyOldest(apply: (Final, OfflineDictationPipeline.Decoded?) -> Unit) {
        val head = waiting.first()
        val decoded = try { head.decoded.get() }
        catch (failure: ExecutionException) { throw RuntimeException("final decode failed", failure.cause) }
        waiting.removeFirst()
        try { apply(head.final, decoded) } finally { head.final.pending.wipe() }
    }

    /** Cancel queued work and wipe immediately. The owner must cancel the running native decoder first;
     * only its return can safely end the active PCM borrow. */
    override fun close() {
        closed = true
        // Pending tasks are never decoded after close; cancel and wipe now. Only
        // an actual running borrow survives until the owner's native cancel returns.
        waiting.forEach { abandon(it) }
        waiting.clear()
        executor.shutdown()
        var interrupted = false
        while (!executor.isTerminated) {
            try { executor.awaitTermination(1, TimeUnit.SECONDS) } catch (_: InterruptedException) { interrupted = true }
        }
        finishAbandoned()
        if (interrupted) Thread.currentThread().interrupt()
    }

    companion object { const val BOUND_SAMPLES = 120 * 16_000 } // 120 s of owned speech, 3.84 MB of PCM
}
