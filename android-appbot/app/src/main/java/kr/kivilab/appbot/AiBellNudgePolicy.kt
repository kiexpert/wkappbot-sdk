package kr.kivilab.appbot

/**
 * The bell nudge: when notices for one recipient pile up unacknowledged and that recipient's AI app is the window in front with an
 * empty input, AppBot types [BELL] into that input and — only if nothing acknowledges the notices within [idleGraceMs] — sends it,
 * so the app's own model wakes up and calls ai_recv. No Android type lives here: [AiBellNudge] reads the screen and types, this
 * class only decides.
 *
 * Decisions, in this order:
 *  1. opt-in only — [BellNudgeRequest.enabled] is false unless the owner turned the setting on ([SKIP: DISABLED]);
 *  2. nothing unacknowledged left -> [BellNudgeAction.CANCEL_ACKED], and a bell already typed for that batch is erased;
 *  3. one notice id is nudged at most once ([BellNudgeAction.SKIP_ALREADY_NUDGED]) and one target at most once per [cooldownMs]
 *     ([BellNudgeAction.SKIP_COOLDOWN]); a skip never consumes the cooldown;
 *  4. a recipient that polls by itself, the owner typing in another app, another app in front, an answering AI, the owner's own
 *     draft in the input and an input that cannot be found are all left alone, and the grace window starts again from the moment
 *     the obstacle is gone;
 *  5. otherwise the bell goes in first ([BellNudgeAction.TYPE_AND_WAIT]) and the batch that outlived the grace is sent
 *     ([BellNudgeAction.SEND_NOW]). [idleGraceMs] = 0 types and sends at once.
 *
 * The owner's words are never touched: a draft at any point ends the attempt with [BellNudgeAction.SKIP_USER_DRAFT], and this
 * class never plans a screen change — it only ever answers about the window that is already in front.
 */
internal class AiBellNudgePolicy(
    private val idleGraceMs: Long = DEFAULT_IDLE_GRACE_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val maxRemembered: Int = MAX_REMEMBERED,
    /** The same monotonic millisecond clock as [WakeDebounce] and [AiMailbox]: a wall clock can jump. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** Bounded, least recently marked first: a notice id is only a dedupe key, never shown or logged. */
    private val nudged = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > maxRemembered
    }
    private var lastSentAt: Long? = null
    /** When the bell went into the input, or null while no bell of ours waits there. */
    private var waitingSince: Long? = null

    @Synchronized fun decide(request: BellNudgeRequest): BellNudgeDecision {
        val now = clock()
        if (!request.enabled) return stop(BellNudgeAction.DISABLED)
        if (request.unackedIds.isEmpty()) return stop(BellNudgeAction.CANCEL_ACKED)
        if (request.unackedIds.none { it !in nudged }) return stop(BellNudgeAction.SKIP_ALREADY_NUDGED)
        val last = lastSentAt
        if (last != null && now - last < cooldownMs) return stop(BellNudgeAction.SKIP_COOLDOWN)
        if (request.targetPolling) return stop(BellNudgeAction.SKIP_TARGET_POLLING)
        if (request.userTypingElsewhere) return stop(BellNudgeAction.SKIP_USER_ACTIVE)
        if (!request.targetInFront) return stop(BellNudgeAction.SKIP_NOT_IN_FRONT)
        if (request.targetBusy) return stop(BellNudgeAction.SKIP_TARGET_BUSY)
        if (request.userDraftPresent) return stop(BellNudgeAction.SKIP_USER_DRAFT)
        if (!request.inputPresent) return stop(BellNudgeAction.SKIP_NO_INPUT)
        if (idleGraceMs <= 0L) return send(now, request.unackedIds)
        // A bell that is no longer in the input (the app cleared it, or it went out) starts the wait over.
        val since = if (request.bellTyped) waitingSince else null
        if (since == null) {
            waitingSince = now
            return BellNudgeDecision(BellNudgeAction.TYPE_AND_WAIT, waitMs = idleGraceMs, targetIds = request.unackedIds)
        }
        val left = idleGraceMs - (now - since)
        if (left > 0L) return BellNudgeDecision(BellNudgeAction.TYPE_AND_WAIT, waitMs = left, targetIds = request.unackedIds)
        return send(now, request.unackedIds)
    }

    /**
     * The press was refused before anything went out (no send control, or the input was no longer ours): those notice ids may be
     * nudged again, while the cooldown still bounds how often this target is tried.
     */
    @Synchronized fun notSent(ids: Collection<String>) {
        ids.forEach { nudged.remove(it) }
    }

    /** Forgets every mark, the cooldown and a waiting bell (the owner turned the setting off, or the target changed). */
    @Synchronized fun forget() {
        nudged.clear()
        lastSentAt = null
        waitingSince = null
    }

    /** How long until this target may be nudged again; 0 when it may be nudged now. */
    @Synchronized fun cooldownRemaining(): Long = lastSentAt?.let { (it + cooldownMs - clock()).coerceAtLeast(0L) } ?: 0L

    /** Nothing is typed or sent now; a bell of ours already in the input is erased by the caller. */
    private fun stop(action: BellNudgeAction): BellNudgeDecision {
        val typed = waitingSince != null
        waitingSince = null
        return BellNudgeDecision(action, eraseBell = typed)
    }

    /** The bell goes out: every notice it wakes is marked, so none of them is nudged a second time. */
    private fun send(now: Long, ids: Set<String>): BellNudgeDecision {
        waitingSince = null
        lastSentAt = now
        ids.forEach { nudged[it] = now }
        return BellNudgeDecision(BellNudgeAction.SEND_NOW, targetIds = ids)
    }

    companion object {
        /** The mark typed into the target's input: an ordinary message the AI app answers. */
        const val BELL = "🔔"
        /** How long the bell waits in the input for the target to acknowledge on its own before it is sent. */
        const val DEFAULT_IDLE_GRACE_MS = 9_000L
        /** One bell per target per minute, as for [WakeDebounce]. */
        const val DEFAULT_COOLDOWN_MS = 60_000L
        /** Notice ids remembered for the dedupe: well above the mailbox's own 256 entries. */
        const val MAX_REMEMBERED = 256
    }
}

/** What the phone sees of one attempt. Every field comes from the mailbox or from the window in front, never from a guess. */
internal data class BellNudgeRequest(
    val enabled: Boolean = false,
    /** Notices queued for the recipient that nobody has acknowledged yet. */
    val unackedIds: Set<String> = emptySet(),
    /** The recipient's app is the focused window. */
    val targetInFront: Boolean = false,
    /** The recipient holds a live receive lease, so it reads the notices by itself. */
    val targetPolling: Boolean = false,
    /** The owner is typing in some other app. */
    val userTypingElsewhere: Boolean = false,
    /** The AI is still answering (its stop control is showing). */
    val targetBusy: Boolean = false,
    /** The target's input holds the owner's words. */
    val userDraftPresent: Boolean = false,
    /** A visible, editable, non-password input of the target was found. */
    val inputPresent: Boolean = true,
    /** The input holds exactly [AiBellNudgePolicy.BELL], this attempt's own mark. */
    val bellTyped: Boolean = false,
)

internal data class BellNudgeDecision(
    val action: BellNudgeAction,
    /** For [BellNudgeAction.TYPE_AND_WAIT]: how long until the send decision is due. 0 otherwise. */
    val waitMs: Long = 0L,
    /** The notices this bell wakes (an empty set when nothing is typed or sent). */
    val targetIds: Set<String> = emptySet(),
    /** A bell of ours may still sit in the input and must be taken back. */
    val eraseBell: Boolean = false,
)

internal enum class BellNudgeAction {
    /** The owner has not turned the bell nudge on (the default). */
    DISABLED,
    /** Nothing is unacknowledged any more: a waiting bell is taken back, nothing is sent. */
    CANCEL_ACKED,
    /** Every unacknowledged notice was already nudged once. */
    SKIP_ALREADY_NUDGED,
    /** Less than the cooldown passed since the last bell for this target. */
    SKIP_COOLDOWN,
    /** The recipient polls on its own. */
    SKIP_TARGET_POLLING,
    /** The owner is typing somewhere else. */
    SKIP_USER_ACTIVE,
    /** The recipient's app is not the window in front; AppBot never changes the screen for a bell. */
    SKIP_NOT_IN_FRONT,
    /** The AI is still answering. */
    SKIP_TARGET_BUSY,
    /** The target's input holds the owner's words. */
    SKIP_USER_DRAFT,
    /** No input of the target could be found (or none is visible and editable). */
    SKIP_NO_INPUT,
    /** Type the bell and wait [BellNudgeDecision.waitMs] before asking again. */
    TYPE_AND_WAIT,
    /** Send the bell now. */
    SEND_NOW,
}
