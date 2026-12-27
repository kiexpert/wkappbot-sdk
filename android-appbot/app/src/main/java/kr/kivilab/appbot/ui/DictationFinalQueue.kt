package kr.kivilab.appbot.ui

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Runs final (endpoint) decodes beside the frame worker, so a slow sentence does not stop live words.
 *
 * Only the decode runs on the second thread. Every method here is called on the frame worker, which also
 * applies results, strictly in the order the sentences ended. At most [CAPACITY] sentences wait; a further
 * one makes the frame worker wait for the oldest (captured audio stays in the bounded ring, as before).
 */
internal class DictationFinalQueue : AutoCloseable {
    class Final(
        val route: OfflineDictationResults.Route,
        val key: OfflineDictationResults.Utterance,
        val order: Long,
        val pending: OfflineDictationPipeline.Observation.PendingFinal,
    )
    private class Waiting(val final: Final, val decoded: Future<OfflineDictationPipeline.Decoded?>)

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "appbot-offline-final") }
    private val waiting = ArrayDeque<Waiting>()
    @Volatile private var closed = false

    val idle: Boolean get() = waiting.isEmpty()

    /** [current] is asked on the decode thread right before decoding; a revoked sentence is never decoded. */
    fun submit(final: Final, current: () -> Boolean, apply: (Final, OfflineDictationPipeline.Decoded?) -> Unit) {
        while (waiting.size >= CAPACITY) applyOldest(apply)
        waiting.addLast(Waiting(final, executor.submit<OfflineDictationPipeline.Decoded?> {
            if (!closed && current()) final.pending.decode() else null
        }))
    }

    /** Applies the finished sentences at the head; never waits. */
    fun drain(apply: (Final, OfflineDictationPipeline.Decoded?) -> Unit) {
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
        waiting.clear()
        if (interrupted) Thread.currentThread().interrupt()
    }

    companion object { const val CAPACITY = 3 }
}
