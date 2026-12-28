package kr.kivilab.appbot.ui

/** Source-only scheduling pilot. Authenticated route+utterance supplied by the owner;
 * a known track requires an already confirmed session-local assignment. Never infer one. */
internal class TrackFinalScheduler<R>(
    private val maxSamples: Int,
    private val maxJobs: Int,
    private val knownSlots: Int,
    private val unknownSlots: Int,
    private val factory: (Int) -> Decoder<R>,
) : AutoCloseable {
    interface Decoder<R> : AutoCloseable {
        fun decode(job: Job): R?
        fun cancel()
    }
    data class Key(val epoch: Long, val ordinal: Long, val confirmedTrack: Int?)
    class Job(val key: Key, val pcm: ShortArray, val lexical: Boolean = false, val current: () -> Boolean)
    data class Metrics(val ownedSamples: Long, val peakSamples: Long, val active: Int, val queued: Int)
    enum class Admission { ACCEPTED, PRESSURE, STALE }
    private enum class State { QUEUED, ACTIVE, DONE, REVOKED }
    private class Entry<R>(val job: Job, val acceptedAt: Long) {
        var state = State.QUEUED
        var result: R? = null
        var readyAt = 0L
        var borrowed = false
    }
    private val lock = Object()
    private val ordered = ArrayDeque<Entry<R>>()
    private val knownReady = linkedMapOf<Int, ArrayDeque<Entry<R>>>()
    private val unknownReady = ArrayDeque<Entry<R>>()
    private val busy = mutableSetOf<Pair<Long, Int>>()
    private val identities = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Decoder<R>, Boolean>())
    private val sessions = mutableMapOf<Int, Decoder<R>>()
    @Volatile private var stopped = false
    @Volatile private var epoch = 0L
    private var last = 0L
    private var owned = 0L
    private var peak = 0L
    private var active = 0
    private val threads: List<Thread>

    init {
        require(maxSamples > 0 && maxJobs > 0 && knownSlots in 1..2 && unknownSlots in 1..2)
        threads = List(knownSlots + unknownSlots) { slot ->
            Thread({ work(slot, slot < knownSlots) }, "pilot-final-$slot").also { it.start() }
        }
    }

    /** Caller owns PCM unless ACCEPTED. A refused current utterance must remain upstream;
     * no blank-text drop on pressure. Single oversized accepted only while empty. */
    fun submit(job: Job): Admission = synchronized(lock) {
        val k = job.key
        if (stopped || k.epoch != epoch || k.ordinal <= last || !job.current()) return@synchronized Admission.STALE
        require(k.confirmedTrack == null || k.confirmedTrack > 0)
        require(job.pcm.isNotEmpty())
        if (ordered.size >= maxJobs || owned + job.pcm.size > maxOf(maxSamples, job.pcm.size))
            return@synchronized Admission.PRESSURE
        val e = Entry<R>(job, System.nanoTime())
        ordered.addLast(e)
        if (k.confirmedTrack == null) unknownReady.addLast(e)
        else knownReady.getOrPut(k.confirmedTrack) { ArrayDeque() }.addLast(e)
        last = k.ordinal
        owned += job.pcm.size
        peak = maxOf(peak, owned)
        lock.notifyAll()
        Admission.ACCEPTED
    }
    private fun take(known: Boolean): Entry<R>? {
        if (!known) return unknownReady.removeFirstOrNull()
        // One active per confirmed track; rotate after every dispatch.
        val id = knownReady.keys.firstOrNull { (epoch to it) !in busy } ?: return null
        val q = checkNotNull(knownReady.remove(id))
        val e = q.removeFirst()
        if (q.isNotEmpty()) knownReady[id] = q
        busy.add(epoch to id)
        return e
    }
    private fun work(slot: Int, known: Boolean) {
        var decoder: Decoder<R>? = null
        try {
            while (true) {
                val e = synchronized(lock) {
                    var item = take(known)
                    while (!stopped && item == null) {
                        lock.wait()
                        item = take(known)
                    }
                    if (item == null) return
                    item.state = State.ACTIVE
                    item.borrowed = true
                    active++
                    item
                }
                var result: R? = null
                try {
                    if (eligible(e)) {
                        if (decoder == null) {
                            val created = factory(slot)
                            val accepted = synchronized(lock) {
                                if (identities.add(created)) { sessions[slot] = created; true } else false
                            }
                            check(accepted) { "factory reused decoder" }
                            decoder = created
                        }
                        if (eligible(e)) result = decoder.decode(e.job)
                    }
                } catch (_: Exception) {
                    // A failed decoder result has no admission; original PCM stays until drain.
                } catch (_: LinkageError) {
                    // Native backend unavailable; no fabricated result.
                } finally {
                    synchronized(lock) {
                        e.borrowed = false
                        active--
                        e.job.key.confirmedTrack?.let { busy.remove(e.job.key.epoch to it) }
                        if (e.state == State.REVOKED || stopped || e.job.key.epoch != epoch) {
                            wipe(e)
                            e.state = State.REVOKED
                        } else {
                            e.result = result
                            e.readyAt = System.nanoTime()
                            e.state = State.DONE
                        }
                        lock.notifyAll()
                    }
                }
            }
        } finally {
            synchronized(lock) { sessions.remove(slot) }
            decoder?.close()
        }
    }
    private fun eligible(e: Entry<R>): Boolean = synchronized(lock) {
        !stopped && e.state == State.ACTIVE && e.job.key.epoch == epoch && e.job.current()
    }
    private fun wipe(e: Entry<R>) { e.job.pcm.fill(0); owned -= e.job.pcm.size.toLong() }
    /** Owner-thread chronological archive drain. B may be ready independently while A
     * blocks, but B archive cannot overtake A. No UI, text, or user data in pilot. */
    fun drain(apply: (Job, R?, Long) -> Unit) {
        while (true) {
            val e = synchronized(lock) {
                val head = ordered.firstOrNull() ?: return
                if (head.borrowed || head.state != State.DONE) return
                ordered.removeFirst()
            }
            try {
                apply(e.job, e.result.takeIf { !stopped && e.job.key.epoch == epoch && e.job.current() },
                    (e.readyAt - e.acceptedAt) / 1_000_000)
            } finally { synchronized(lock) { wipe(e); lock.notifyAll() } }
        }
    }
    fun idle(): Boolean = synchronized(lock) { ordered.isEmpty() && active == 0 }
    fun hasRoom(samples: Int): Boolean = synchronized(lock) {
        ordered.size < maxJobs && owned + samples <= maxOf(maxSamples, samples)
    }
    /** Ordered head can be archived from existing live review text by owner. No
     * PCM read by callback; active borrow persists and remains counted. */
    fun abandonHeadIf(predicate: (Job) -> Boolean, fromLive: (Job) -> Unit): Boolean {
        val e = synchronized(lock) {
            val head = ordered.firstOrNull() ?: return false
            if (head.state == State.DONE || !predicate(head.job)) return false
            ordered.removeFirst()
            when (head.state) {
                State.QUEUED -> {
                    head.job.key.confirmedTrack?.let { id ->
                        knownReady[id]?.let { q -> q.remove(head); if (q.isEmpty()) knownReady.remove(id) }
                    } ?: unknownReady.remove(head)
                    wipe(head)
                }
                State.ACTIVE -> Unit
                else -> error("invalid head state")
            }
            head.state = State.REVOKED
            lock.notifyAll()
            head
        }
        fromLive(e.job)
        return true
    }
    fun awaitChange() = synchronized(lock) { lock.wait(20L) }
    fun completed(): List<Key> = synchronized(lock) {
        ordered.filter { it.state == State.DONE && it.job.current() }.map { it.job.key }
    }
    fun metrics(): Metrics = synchronized(lock) {
        Metrics(owned, peak, active, knownReady.values.sumOf { it.size } + unknownReady.size)
    }
    /** No unsafe wipe of native borrow. Revocation drops only revoked route work;
     * fresh route must independently reauthorize, and active ownership counts until return. */
    fun revoke(nextEpoch: Long) = synchronized(lock) {
        require(nextEpoch > epoch)
        epoch = nextEpoch
        last = 0
        knownReady.clear()
        unknownReady.clear()
        ordered.forEach {
            if (it.state != State.REVOKED && !it.borrowed) wipe(it)
            it.result = null
            it.state = State.REVOKED
        }
        ordered.clear()
        lock.notifyAll()
    }

    /** Cancellation is cooperative. Context allocated during stop is never admitted to decode.
     * Never close or wipe active context before its callback returns. */
    override fun close() {
        val copy = synchronized(lock) {
            if (stopped) return
            stopped = true
            revoke(epoch + 1)
            sessions.values.toList()
        }
        copy.forEach { it.cancel() }
        threads.forEach { it.join() }
        synchronized(lock) { check(owned == 0L); ordered.clear() }
    }
}
