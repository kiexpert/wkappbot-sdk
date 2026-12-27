package kr.kivilab.appbot.ui

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Runs final (endpoint) decodes beside the frame worker, so a slow sentence does not stop live words.
 *
 * Only the decode runs on the second thread. Every method here is called on the frame worker, which also
 * applies results, strictly in the order the sentences ended. Waiting audio is bounded by [boundSamples]:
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
        private var finished = false
        var abandoned = false
            private set
        /** The PCM is wiped by whichever of the two threads lets go of it last. */
        @Synchronized fun abandon() { abandoned = true; if (finished) final.pending.wipe() }
        @Synchronized fun finish() { finished = true; if (abandoned) final.pending.wipe() }
    }

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "appbot-offline-final") }
    private val waiting = ArrayDeque<Waiting>()
    private val abandoned = ArrayList<Waiting>()
    @Volatile private var closed = false
    @Volatile var backlog = Backlog(0, 0)
        private set

    val idle: Boolean get() = waiting.isEmpty()

    /** [current] is asked on the decode thread right before decoding; a revoked sentence is never decoded.
     * [fromLive] archives a sentence from its live words when the bound is reached. */
    fun submit(final: Final, current: () -> Boolean, apply: (Final, OfflineDictationPipeline.Decoded?) -> Unit,
        fromLive: (Final) -> Unit) {
        val entry = Waiting(final)
        entry.decoded = executor.submit<OfflineDictationPipeline.Decoded?> {
            try { if (!closed && !entry.abandoned && current()) final.pending.decode() else null }
            finally { entry.finish() }
        }
        waiting.addLast(entry)
        // The newest sentence always stays: one sentence is shorter than the bound.
        while (waiting.size > 1 && waiting.sumOf { it.final.pending.pcm.size.toLong() } > boundSamples) {
            val oldest = waiting.first()
            if (oldest.decoded.isDone) applyOldest(apply)
            else if (oldest.final.liveText.isNullOrBlank()) {
                backlog = backlog.copy(waitedAtBound = backlog.waitedAtBound + 1)
                applyOldest(apply)
            } else {
                waiting.removeFirst()
                backlog = backlog.copy(archivedFromLive = backlog.archivedFromLive + 1)
                try { fromLive(oldest.final) }
                finally { abandoned.add(oldest); oldest.abandon() }
            }
        }
    }

    /** Applies the finished sentences at the head; never waits. */
    fun drain(apply: (Final, OfflineDictationPipeline.Decoded?) -> Unit) {
        abandoned.removeAll { it.decoded.isDone }
        while (waiting.firstOrNull()?.decoded?.isDone == true) applyOldest(apply)
    }

    private fun applyOldest(apply: (Final, OfflineDictationPipeline.Decoded?) -> Unit) {
        val head = waiting.first()
        val decoded = try { head.decoded.get() }
        catch (failure: ExecutionException) { throw RuntimeException("final decode failed", failure.cause) }
        waiting.removeFirst()
        try { apply(head.final, decoded) } finally { head.final.pending.wipe() }
    }

    /** The owner cancels the decoder first, so a running decode returns promptly. Waits, then wipes all PCM. */
    override fun close() {
        closed = true
        executor.shutdown()
        var interrupted = false
        while (!executor.isTerminated) {
            try { executor.awaitTermination(1, TimeUnit.SECONDS) } catch (_: InterruptedException) { interrupted = true }
        }
        waiting.forEach { it.final.pending.wipe() }
        abandoned.forEach { it.final.pending.wipe() }
        waiting.clear()
        abandoned.clear()
        if (interrupted) Thread.currentThread().interrupt()
    }

    companion object { const val BOUND_SAMPLES = 120 * 16_000 } // 120 s of waiting speech, 3.84 MB of PCM
}
