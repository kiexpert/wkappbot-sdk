package kr.kivilab.appbot.ui

import java.util.ArrayDeque
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/** Prototype only. No production capture, decoder, archive or UI caller. */
internal object RetrySoundCode {
    private const val FRAME = 512
    private const val HOP = 160
    private const val MAX_CODES = 128
    private val edges = intArrayOf(70, 1021, 1397, 1699, 2647, 3557, 4919, 7507, 11197)
    private val hann = DoubleArray(FRAME) { .5 - .5 * cos(2 * Math.PI * it / (FRAME - 1)) }
    private val bandFor = IntArray(FRAME / 2 + 1) { i ->
        edges.indices.firstOrNull { it < edges.lastIndex && i * 16000.0 / FRAME >= edges[it] &&
            i * 16000.0 / FRAME < edges[it + 1] } ?: -1
    }

    /** Lossy 15-bit ranked band sketch, decimated for bounded worker cost.
     * Not a speech codec, confidence, time alignment, or text reconstruction. */
    fun sketch(pcm: ShortArray, count: Int): List<Int> {
        require(count in 1..minOf(pcm.size, 288000))
        if (count < FRAME) return emptyList()
        val frames = (count - FRAME) / HOP + 1
        val step = (frames + MAX_CODES - 1) / MAX_CODES
        val result = ArrayList<Int>(minOf(frames, MAX_CODES))
        val re = DoubleArray(FRAME)
        val im = DoubleArray(FRAME)
        val energy = DoubleArray(8)
        try {
            for (frame in 0 until frames step step) {
                var power = 0.0
                val offset = frame * HOP
                for (i in 0 until FRAME) {
                    val x = pcm[offset + i] / 32768.0
                    power += x * x
                    re[i] = x * hann[i]
                    im[i] = 0.0
                }
                if (power < FRAME * 1e-6) continue
                fft(re, im)
                energy.fill(0.0)
                for (i in bandFor.indices) {
                    val b = bandFor[i]
                    if (b >= 0) energy[b] += re[i] * re[i] + im[i] * im[i]
                }
                var code = 0
                for (b in energy.indices.sortedWith(compareByDescending<Int> { energy[it] }.thenBy { it }).take(5))
                    code = (code shl 3) or b
                result += code
            }
            return result.toList()
        } finally { re.fill(0.0); im.fill(0.0); energy.fill(0.0) }
    }
    private fun fft(re: DoubleArray, im: DoubleArray) {
        var j = 0
        for (i in 1 until FRAME) {
            var bit = FRAME shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val x = re[i]; re[i] = re[j]; re[j] = x }
        }
        var size = 2
        while (size <= FRAME) {
            val angle = -2 * Math.PI / size
            val wr = cos(angle); val wi = sin(angle)
            for (start in 0 until FRAME step size) {
                var r = 1.0; var q = 0.0
                for (i in start until start + size / 2) {
                    val k = i + size / 2
                    val tr = r * re[k] - q * im[k]; val ti = r * im[k] + q * re[k]
                    re[k] = re[i] - tr; im[k] = im[i] - ti
                    re[i] += tr; im[i] += ti
                    val nr = r * wr - q * wi
                    q = r * wi + q * wr; r = nr
                }
            }
            size *= 2
        }
    }
}

/** Trusted lexical decoder input only, never VAD, SoundCode or text guesses.
 * No threshold is calibrated here. Production text-only JNI does not supply these values. */
internal class RetryDecoderEvidence private constructor(val geometricMean: Double, val tokenCount: Int,
    val distribution: Distribution) {
    /** Four fixed diagnostic bins of the winning lexical-token scores. Not a calibrated
     * probability, error threshold, entropy, or competing candidate distribution.
     * No token IDs, positions, score array, or text are retained. */
    data class Distribution(val minimum: Double, val belowQuarter: Int, val quarterToHalf: Int,
        val halfToThreeQuarters: Int, val atLeastThreeQuarters: Int)
    companion object {
        fun fromDecoderTokenProbabilities(probabilities: FloatArray): RetryDecoderEvidence? {
            if (probabilities.isEmpty() || probabilities.size > 2048 ||
                probabilities.any { !it.isFinite() || it < 0f || it > 1f }) return null
            val mean = if (probabilities.any { it == 0f }) 0.0
                else exp(probabilities.sumOf { ln(it.toDouble()) } / probabilities.size)
            var minimum = 1f
            var a = 0; var b = 0; var c = 0; var d = 0
            for (p in probabilities) {
                minimum = minOf(minimum, p)
                when {
                    p < .25f -> a++
                    p < .50f -> b++
                    p < .75f -> c++
                    else -> d++
                }
            }
            return RetryDecoderEvidence(mean, probabilities.size,
                Distribution(minimum.toDouble(), a, b, c, d))
        }
    }
}

/** Optional short PCM lease strictly within owner's authorized capture session; no file/archive.
 * Worker methods are bound to the creating worker. Cancel/expiry can run elsewhere.
 * Borrower must not retain PCM and must cooperate with the attempt-bound abort signal.
 * Pending PCM is scrubbed by timeout; active PCM is scrubbed in worker finally rather than
 * racing a native reader. Review-only result must be revalidated before display, never auto-final.
 */
internal class DeferredRecognitionQueue(
    private val session: String,
    private val retryThreshold: Double,
    private val authorized: () -> Boolean,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val maxSamples: Int = 288000,
    private val maxEntries: Int = 3,
    private val ttlMs: Long = 30_000,
) : AutoCloseable {
    init {
        require(session.isNotBlank() && session.length <= 160)
        require(retryThreshold.isFinite() && retryThreshold in 0.0..1.0)
        require(maxSamples in 1..288000 && maxEntries in 1..3 && ttlMs in 1..30_000)
    }
    data class Key(val session: String, val sequence: Long, val spokenAt: Long)
    data class Descriptor(val key: Key, val sampleCount: Int, val soundCodes: List<Int>,
                          val meanTokenP: Double, val lexicalTokens: Int)
    class ReviewOnlyCandidate internal constructor(val key: Key, val text: String,
                                                    internal val deadline: Long, val originalText: String?, internal val queueIdentity: Any)
    private class Entry(val descriptor: Descriptor, val pcm: ShortArray, val deadline: Long, val originalText: String?) {
        @Volatile var revoked = false
        var expiration: ScheduledFuture<*>? = null
        var abort: (() -> Unit)? = null
    }
    private val identity = Any()
    private val worker = Thread.currentThread()
    private val lock = Any()
    private val cancelled = AtomicBoolean(false)
    private val pending = ArrayDeque<Entry>()
    private var active: Entry? = null
    private var abortInProgress = false
    private var pendingSamples = 0
    private var lastAdmitted = -1L
    private val timer = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "dictation-retry-expiry").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private fun workerOnly() = check(Thread.currentThread() === worker) { "capture worker only" }
    private fun allowed() = !cancelled.get() && runCatching(authorized).getOrDefault(false)
    private fun expired(e: Entry) = clock() >= e.deadline

    /** Explicit owner opt-in before existing VAD buffer is scrubbed. Do not truncate a
     * segment on this text-only JNI: it has no valid token time alignment. */
    fun offer(key: Key, pcm: ShortArray, count: Int, evidence: RetryDecoderEvidence?,
              ownerOptedIntoRamRetry: Boolean, originalText: String? = null): Boolean {
        workerOnly()
        if (!allowed()) { cancel(); return false }
        if (originalText != null && (originalText.isBlank() || originalText.length > 4000)) return false
        if (!ownerOptedIntoRamRetry || evidence == null || evidence.geometricMean >= retryThreshold ||
            key.session != session || key.sequence < 0 || key.spokenAt < 0 ||
            count !in 1..minOf(pcm.size, maxSamples)) return false
        synchronized(lock) { if (key.sequence <= lastAdmitted || active != null) return false }
        val sketch = RetrySoundCode.sketch(pcm, count)
        synchronized(lock) {
            if (!allowed()) { cancel(); return false }
            if (key.sequence <= lastAdmitted || active != null) return false
            prunePendingLocked()
            while (pending.size >= maxEntries || pendingSamples + count > maxSamples) removeFirstLocked()
            val deadline = try { Math.addExact(clock(), ttlMs) } catch (_: ArithmeticException) { return false }
            val copy = pcm.copyOf(count)
            if (!allowed()) { copy.fill(0); cancel(); return false }
            val entry = Entry(Descriptor(key, count, sketch, evidence.geometricMean, evidence.tokenCount), copy, deadline, originalText)
            pending.addLast(entry); pendingSamples += count
            try { scheduleLocked(entry) } catch (_: RuntimeException) {
                pending.removeLast(); pendingSamples -= copy.size; copy.fill(0)
                return false
            }
            lastAdmitted = key.sequence
            return true
        }
    }

    fun descriptors(): List<Descriptor> {
        workerOnly()
        if (!allowed()) { cancel(); return emptyList() }
        return synchronized(lock) { prunePendingLocked(); pending.map { it.descriptor } }
    }
    /** Only in caller-confirmed idle time; one retry. No final result writes. */
    fun retryOne(idle: Boolean, abort: () -> Unit,
                 decode: (pcm: ShortArray, keepGoing: () -> Boolean) -> String?): ReviewOnlyCandidate? {
        workerOnly()
        if (!allowed()) { cancel(); return null }
        if (!idle) return null
        val entry = synchronized(lock) {
            if (active != null || abortInProgress || !allowed()) return null
            prunePendingLocked()
            val e = pending.pollFirst() ?: return null
            pendingSamples -= e.pcm.size
            active = e; e.abort = abort; e
        }
        val guard = { allowed() && !entry.revoked && !expired(entry) }
        try {
            if (!guard()) return null
            val text = try { decode(entry.pcm, guard) } catch (_: Exception) { return null } ?: return null
            if (!guard() || text.isBlank() || text.length > 4000 || text.any { it == '\u0000' }) return null
            return ReviewOnlyCandidate(entry.descriptor.key, text, entry.deadline, entry.originalText, identity)
        } finally {
            synchronized(lock) {
                entry.expiration?.cancel(false); entry.pcm.fill(0); entry.abort = null; active = null
            }
            if (!allowed()) cancel()
        }
    }
    fun mayShow(candidate: ReviewOnlyCandidate): Boolean {
        workerOnly()
        if (!allowed()) { cancel(); return false }
        return candidate.queueIdentity === identity && candidate.key.session == session && clock() < candidate.deadline
    }
    private fun scheduleLocked(entry: Entry) {
        entry.expiration = timer.schedule({ expireEntry(entry) },
            (entry.deadline - clock()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
    }
    private fun expireEntry(entry: Entry) {
        val abort = synchronized(lock) {
            if (cancelled.get()) return
            if (!expired(entry)) {
                if (pending.contains(entry) || active === entry) scheduleLocked(entry)
                return
            }
            if (pending.remove(entry)) {
                pendingSamples -= entry.pcm.size; entry.revoked = true; entry.pcm.fill(0); return
            }
            if (active === entry && !entry.revoked) {
                entry.revoked = true
                entry.abort?.also { abortInProgress = true }
            } else null
        }
        dispatchAbort(abort)
    }
    private fun removeFirstLocked() {
        val e = pending.removeFirst()
        pendingSamples -= e.pcm.size; e.expiration?.cancel(false); e.revoked = true; e.pcm.fill(0)
    }
    private fun prunePendingLocked() {
        while (pending.isNotEmpty() && expired(pending.first)) removeFirstLocked()
    }
    /** Immediately revoke and scrub all pending PCM. The active lease is scrubbed by its
     * worker finally after the attempt-bound cooperative abort. Never block UI on decoding. */
    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        val abort = synchronized(lock) {
            while (pending.isNotEmpty()) removeFirstLocked()
            val e = active
            e?.expiration?.cancel(false)
            if (e != null && !e.revoked) {
                e.revoked = true
                e.abort?.also { abortInProgress = true }
            } else null
        }
        timer.shutdownNow()
        dispatchAbort(abort)
    }
    /** Separate signal thread; never run decoder on expiry/lifecycle thread. The abort
     * closure MUST bind only this attempt, never a future shared decoder handle. */
    private fun dispatchAbort(abort: (() -> Unit)?) {
        if (abort == null) return
        try {
            Thread({
                try { runCatching(abort) }
                finally { synchronized(lock) { abortInProgress = false } }
            }, "dictation-retry-abort").apply { isDaemon = true }.start()
        } catch (_: RuntimeException) {
            synchronized(lock) { abortInProgress = false }
        }
    }
    override fun close() = cancel()
}
