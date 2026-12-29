package kr.kivilab.appbot

/**
 * Multi-tab BrowserLens lease (mutex): one tab at a time owns the top-right lens card so two AI
 * tabs cannot flash or ping-pong the overlay. Every AI grant lasts [BrowserLensLease.leaseMs]
 * (clamped to [BrowserLensLease.MIN_LEASE_MS]..[BrowserLensLease.MAX_LEASE_MS]); when it expires
 * while the owner still has work (`requeue = true`) the owner moves to the back of the FIFO wait
 * queue and the next waiter is promoted at once (Round-Robin — no starvation, no monopoly). The
 * human always wins instantly, even over a pinned tab; pinning only stops the AI's automatic
 * hand-over. No Android types live here, so jvmhost compiles the same source and JVM unit tests
 * drive every rule deterministically with a fake clock.
 */

/** Injectable time source: System::currentTimeMillis in the app, a fake counter in tests. */
fun interface LeaseClock {
    fun nowMs(): Long
}

/** What [BrowserLensLease.request] answers. */
sealed class LeaseAnswer {
    /** The caller holds the lens card on [tabId] until [expiresAtMs] (lease length [leaseMs]). */
    data class Granted(
        val tabId: Int,
        val ownerId: String,
        val expiresAtMs: Long,
        val leaseMs: Long,
    ) : LeaseAnswer()

    /**
     * Someone else holds the lens. [queuePosition] is 1-based (1 = next in line) and
     * [remainingMs] is 0 while the human holds the lens, because a human claim never expires.
     */
    data class Busy(
        val holderTabId: Int,
        val remainingMs: Long,
        val queuePosition: Int,
    ) : LeaseAnswer()
}

/** Header state: which tab owns the lens, how many wait, pin, human pause and time left. */
data class LeaseSummary(
    val activeTabId: Int = 0,
    val waitingCount: Int = 0,
    val pinned: Boolean = false,
    val pausedByHuman: Boolean = false,
    val remainingMs: Long = 0L,
) {
    /** The "+N 대기" chip text; empty when nobody waits. */
    val waiterChip: String get() = if (waitingCount > 0) "+$waitingCount 대기" else ""
}

/** One tab's lens label for the deck: id, one-line title (cleaned/masked by the caller), masked flag. */
data class LensDeckTab(val tabId: Int, val title: String = "", val masked: Boolean = false)

/**
 * One card of the stacked lens deck. z = 0 is the active tab in front; z >= 1 are the waiting
 * tabs peeking behind it. [dxDp] / [dyDp] are offsets from the top-right anchor in dp.
 */
data class LensDeckCard(
    val tabId: Int,
    val title: String,
    val z: Int,
    val dxDp: Int,
    val dyDp: Int,
    val alpha: Float,
    val showCrop: Boolean,
    val masked: Boolean,
)

/** The visible deck in z order plus how many waiting tabs did not fit (the "+N" badge). */
data class LensDeckLayout(
    val cards: List<LensDeckCard>,
    val overflowCount: Int,
) {
    /** The "+N" overflow badge text; empty when every waiter has a card. */
    val overflowChip: String get() = if (overflowCount > 0) "+$overflowCount" else ""
}

class BrowserLensLease(
    requestedLeaseMs: Long = DEFAULT_LEASE_MS,
    private val clock: LeaseClock = LeaseClock { System.currentTimeMillis() },
) {
    /** The effective lease length after clamping [requestedLeaseMs] into 3..5 seconds. */
    val leaseMs: Long = requestedLeaseMs.coerceIn(MIN_LEASE_MS, MAX_LEASE_MS)

    /** The current holder. A null [ownerId] marks the human, who has no expiry. */
    private data class Holder(
        val tabId: Int,
        val ownerId: String?,
        val expiresAtMs: Long,
        val requeue: Boolean,
    )

    /** One FIFO wait entry. [requeue] = still has work when its lease expires / is paused. */
    private data class Waiter(val tabId: Int, val ownerId: String, val requeue: Boolean)

    private var holder: Holder? = null
    private val waiters = ArrayDeque<Waiter>()
    private val pinnedTabs = mutableSetOf<Int>()

    /**
     * Ask to drive the lens on [tabId] for [ownerId].
     *
     * Free lens, or the same owner already holding it, grants at once with `expiresAtMs =
     * nowMs + leaseMs` (duplicate requests are idempotent: they renew / move tabs, they never
     * stack queue entries). While another tab or owner holds it, the request joins the FIFO wait
     * queue and answers [LeaseAnswer.Busy]; a repeated request from an owner already waiting
     * keeps its queue position. Expiry is driven by [tick], so callers should tick before
     * treating an expired lease as free.
     */
    fun request(tabId: Int, ownerId: String, nowMs: Long, requeue: Boolean = true): LeaseAnswer {
        require(tabId > 0) { "tabId must be positive" }
        require(ownerId.isNotBlank()) { "ownerId must not be blank" }
        val h = holder
        if (h == null || (h.ownerId != null && h.ownerId == ownerId)) {
            // Free, or the same owner asks again: grant at once and drop any stale wait entry.
            waiters.removeAll { it.ownerId == ownerId }
            val next = Holder(tabId, ownerId, nowMs + leaseMs, requeue)
            holder = next
            return LeaseAnswer.Granted(tabId, ownerId, next.expiresAtMs, leaseMs)
        }
        val existing = waiters.indexOfFirst { it.ownerId == ownerId }
        if (existing >= 0) {
            // Idempotent retry: same place in line, latest tab/requeue intent.
            waiters[existing] = Waiter(tabId, ownerId, requeue)
            return LeaseAnswer.Busy(h.tabId, remainingMs(h, nowMs), existing + 1)
        }
        waiters.addLast(Waiter(tabId, ownerId, requeue))
        return LeaseAnswer.Busy(h.tabId, remainingMs(h, nowMs), waiters.size)
    }

    /**
     * Round-Robin expiry tick. When the AI lease has expired (`nowMs >= expiresAtMs`) an
     * unfinished holder (`requeue = true`) moves to the back of the wait queue and the next
     * waiter is promoted immediately; returns that new grant, or null when nothing changed.
     * A pinned tab never expires — its lease stays alive instead. The human never expires.
     */
    fun tick(nowMs: Long): LeaseAnswer.Granted? {
        val h = holder ?: return null
        if (h.ownerId == null) return null
        if (h.tabId in pinnedTabs) {
            // 📌 Pinned: block the AI's automatic hand-over; keep the hold alive.
            if (nowMs >= h.expiresAtMs) holder = h.copy(expiresAtMs = nowMs + leaseMs)
            return null
        }
        if (nowMs < h.expiresAtMs) return null
        if (h.requeue) waiters.addLast(Waiter(h.tabId, h.ownerId, true))
        holder = null
        return promoteNext(nowMs)
    }

    /**
     * Early return. If [tabId] + [ownerId] currently holds the lease it is freed and the next
     * waiter is promoted at once (returned); otherwise a pending wait request of that pair is
     * cancelled (idempotent when absent) and null is returned.
     */
    fun release(tabId: Int, ownerId: String, nowMs: Long): LeaseAnswer.Granted? {
        val h = holder
        if (h != null && h.ownerId == ownerId && h.tabId == tabId) {
            holder = null
            return promoteNext(nowMs)
        }
        waiters.removeAll { it.tabId == tabId && it.ownerId == ownerId }
        return null
    }

    /**
     * The human taps a tab: they always win at once, even over a pinned AI lease. The AI holder
     * yields (paused) and, if it still has work, goes back to the tail of the FIFO queue. Call
     * [humanRelease] when the human is done to resume Round-Robin.
     */
    fun humanPreempt(tabId: Int, nowMs: Long): LeaseSummary {
        require(tabId > 0) { "tabId must be positive" }
        val h = holder
        if (h != null && h.ownerId != null) {
            if (h.requeue) waiters.addLast(Waiter(h.tabId, h.ownerId, true))
        }
        holder = Holder(tabId, ownerId = null, expiresAtMs = Long.MAX_VALUE, requeue = false)
        return summary(nowMs)
    }

    /** The human lets go of the lens: resume Round-Robin with the next waiter, if any. */
    fun humanRelease(nowMs: Long): LeaseAnswer.Granted? {
        val h = holder
        if (h == null || h.ownerId != null) return null
        holder = null
        return promoteNext(nowMs)
    }

    /**
     * 📌 Pin or unpin a tab. A pinned tab is never handed over by the AI's automatic expiry;
     * unpinning returns it to normal leases (it expires and re-queues on the next [tick] past
     * its expiry).
     */
    fun setPin(tabId: Int, pinned: Boolean) {
        if (pinned) pinnedTabs.add(tabId) else pinnedTabs.remove(tabId)
    }

    fun isPinned(tabId: Int): Boolean = tabId in pinnedTabs

    /** Header badge summary. [LeaseSummary.remainingMs] uses the injected [clock]. */
    fun summary(): LeaseSummary = summary(clock.nowMs())

    private fun summary(nowMs: Long): LeaseSummary {
        val h = holder
        return LeaseSummary(
            activeTabId = h?.tabId ?: 0,
            waitingCount = waiters.size,
            pinned = h != null && h.tabId in pinnedTabs,
            pausedByHuman = h != null && h.ownerId == null,
            remainingMs = if (h == null || h.ownerId == null) 0L else remainingMs(h, nowMs),
        )
    }

    private fun remainingMs(h: Holder, nowMs: Long): Long =
        if (h.ownerId == null) 0L else maxOf(0L, h.expiresAtMs - nowMs)

    private fun promoteNext(nowMs: Long): LeaseAnswer.Granted? {
        val w = waiters.removeFirstOrNull() ?: return null
        val next = Holder(w.tabId, w.ownerId, nowMs + leaseMs, w.requeue)
        holder = next
        return LeaseAnswer.Granted(w.tabId, w.ownerId, next.expiresAtMs, leaseMs)
    }

    companion object {
        /** A short tab slice: long enough to finish one action, short enough to share the lens. */
        const val DEFAULT_LEASE_MS = 4_000L
        const val MIN_LEASE_MS = 3_000L
        const val MAX_LEASE_MS = 5_000L

        /** Cards in the lens deck: the active tab in front plus up to two waiting tabs behind it. */
        const val MAX_DECK_VISIBLE = 3
        /** Front card opacity of the lease deck (its own layered contract; the single lens uses [BrowserLensCore.OVERLAY_ALPHA]). */
        const val DECK_ALPHA_FRONT = 0.82f
        const val DECK_MIN_ALPHA = 0.24f
        /** Per-step diagonal offset inward from the top-right anchor: left 12dp, down 14dp. */
        const val DECK_OFFSET_X_DP = 12
        const val DECK_OFFSET_Y_DP = 14

        /** Opacity by z: 0.82 (front) -> 0.58 -> 0.42, then -0.16 per deeper card, floored. */
        fun deckAlpha(z: Int): Float = when {
            z <= 0 -> DECK_ALPHA_FRONT
            z == 1 -> 0.58f
            else -> maxOf(DECK_MIN_ALPHA, 0.42f - 0.16f * (z - 2))
        }

        /**
         * The stacked lens deck layout (pure contract, no rendering).
         *
         * The active tab is fixed at the front: z = 0, `dxDp = 0`, `dyDp = 0`, alpha 0.82, and a
         * crop (unless masked). Up to `maxVisible - 1` waiting tabs peek behind it diagonally
         * inward from the top-right anchor — z = k shifts `dxDp = -k * 12`, `dyDp = +k * 14` so
         * only their one-line title edge stays visible — dimmed (0.58, 0.42, ...) and title only
         * (`showCrop = false`). Waiters past `maxVisible` are counted in
         * [LensDeckLayout.overflowCount]: `(1 + waiting.size - maxVisible).coerceAtLeast(0)`.
         * Without an active tab there is no deck.
         */
        fun computeLensDeckLayout(
            active: LensDeckTab?,
            waiting: List<LensDeckTab>,
            maxVisible: Int = MAX_DECK_VISIBLE,
        ): LensDeckLayout {
            if (active == null) return LensDeckLayout(emptyList(), 0)
            val visibleMax = maxVisible.coerceAtLeast(1)
            val cards = ArrayList<LensDeckCard>(visibleMax)
            cards.add(
                LensDeckCard(
                    tabId = active.tabId,
                    title = active.title,
                    z = 0,
                    dxDp = 0,
                    dyDp = 0,
                    alpha = DECK_ALPHA_FRONT,
                    showCrop = !active.masked, // masking rules still win over the crop
                    masked = active.masked,
                )
            )
            val shownWaiters = minOf(waiting.size, visibleMax - 1)
            for (i in 0 until shownWaiters) {
                val w = waiting[i]
                val z = i + 1
                cards.add(
                    LensDeckCard(
                        tabId = w.tabId,
                        title = w.title,
                        z = z,
                        dxDp = -DECK_OFFSET_X_DP * z,
                        dyDp = DECK_OFFSET_Y_DP * z,
                        alpha = deckAlpha(z),
                        showCrop = false, // waiters show their title line only
                        masked = w.masked,
                    )
                )
            }
            return LensDeckLayout(cards, overflowCount = (1 + waiting.size - visibleMax).coerceAtLeast(0))
        }
    }
}
