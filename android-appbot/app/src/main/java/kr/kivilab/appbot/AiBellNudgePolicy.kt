package kr.kivilab.appbot

/**
 * The bell nudge: when notices for one AI recipient pile up unacknowledged and that recipient's chat app is the window in
 * front with an empty input, AppBot types [BELL] into that conversation and — only if nothing acknowledges the notices
 * within [idleGraceMs] — sends it, so the app's own model wakes up and calls ai_recv. When the conversation is not in
 * front and the notices are still unacknowledged after the same grace, AppBot forces one direct nudge instead of waiting
 * for the owner to open the app: it launches the target app with its own launch intent ([BellNudgeAction.FORCE_WAKE],
 * only into a conversation whose title it knows) or, when it cannot prove the conversation, shows one AppBot
 * notification that opens the app on tap ([BellNudgeAction.FORCE_NOTIFY]). No Android type lives here: [AiBellNudge]
 * reads the screen and types, this class only decides. One instance belongs to one recipient ([AiBellNudgePolicies]).

 * Decisions, in this order:
 *  1. nothing unacknowledged left -> [BellNudgeAction.CANCEL_ACKED], and a bell already typed for that batch is erased;
 *  2. one notice id is nudged at most once ([BellNudgeAction.SKIP_ALREADY_NUDGED]) and one target at most once per [cooldownMs]
 *     ([BellNudgeAction.SKIP_COOLDOWN]); a skip never consumes the cooldown;
 *  3. a recipient that polls by itself is left alone ([BellNudgeAction.SKIP_TARGET_POLLING]);
 *  4. the target's conversation is not in front: after the grace the nudge is forced ([BellNudgeAction.FORCE_WAKE] /
 *     [BellNudgeAction.FORCE_NOTIFY]), at most [MAX_FORCE_ATTEMPTS] times per unacknowledged batch and at most once per
 *     cooldown; the owner typing in another app, a locked/unreadable screen and a missing app are never forced;
 *  5. the target's conversation is in front: another conversation, an answering AI, the owner's own draft and a missing
 *     input are all left alone, and the grace window starts again from the moment the obstacle is gone;
 *  6. otherwise the bell goes in first ([BellNudgeAction.TYPE_AND_WAIT]) and the batch that outlived the grace is sent
 *     ([BellNudgeAction.SEND_NOW]). [idleGraceMs] = 0 types and sends at once.
 *
 * There is no switch: the policy is active for every recipient, and it never blocks a nudge by app name or package — the
 * only app it acts on is the conversation [NoticeFollow] registered for the recipient.
 *
 * The owner's words are never touched: a draft at any point ends the attempt with [BellNudgeAction.SKIP_USER_DRAFT], and
 * the bell is only ever typed into the conversation whose title matches the one registered for this recipient
 * ([BellNudgeRequest.titleKnown] / [BellNudgeRequest.titleMatches]). A BELL in the input is ours only when AppBot's own
 * write was read back there ([BellOwnership]): a lone 🔔 the owner typed is the owner's draft, never sent and never
 * erased. A bell this policy typed is remembered ([hasTypedBell]) even while another app or another conversation is in
 * front, so the caller can take it back when the conversation returns.
 */
internal class AiBellNudgePolicy(
    private val idleGraceMs: Long = DEFAULT_IDLE_GRACE_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val maxRemembered: Int = MAX_REMEMBERED,
    private val maxForceAttempts: Int = MAX_FORCE_ATTEMPTS,
    /** The same monotonic millisecond clock as [WakeDebounce] and [AiMailbox]: a wall clock can jump. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** Bounded, least recently marked first: a notice id is only a dedupe key, never shown or logged. */
    private val nudged = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > maxRemembered
    }
    private var lastSentAt: Long? = null
    /** When this target was last forced (launch or tap notification): the cooldown between two forced nudges. */
    private var lastForceAt: Long? = null
    /** When the bell went into the input, or null while no bell of ours waits there. */
    private var waitingSince: Long? = null
    /** A bell this policy typed may still sit in the target's input, also while another app or conversation is in front. */
    private var typedBell: Boolean = false
    /** When the off-screen grace started: first sighting of the unacknowledged batch with the target not in front. */
    private var forceSince: Long? = null
    /** Forced launches/notifications spent on the current unacknowledged batch. */
    private var forceAttempts: Int = 0
    /** A forced launch already showed another conversation: never steal the screen for this batch again (notify only). */
    private var launchMissed: Boolean = false

    @Synchronized fun decide(request: BellNudgeRequest): BellNudgeDecision {
        val now = clock()
        if (request.unackedIds.isEmpty()) {
            forceSince = null
            forceAttempts = 0
            launchMissed = false
            return stopOrKeep(request, BellNudgeAction.CANCEL_ACKED)
        }
        if (request.unackedIds.none { it !in nudged }) {
            forceSince = null
            forceAttempts = 0
            launchMissed = false
            return stopOrKeep(request, BellNudgeAction.SKIP_ALREADY_NUDGED)
        }
        val last = lastSentAt
        if (last != null && now - last < cooldownMs) return stopOrKeep(request, BellNudgeAction.SKIP_COOLDOWN)
        if (request.targetPolling) return stopOrKeep(request, BellNudgeAction.SKIP_TARGET_POLLING)
        if (!request.targetInFront) return offScreen(now, request)
        return inFront(now, request)
    }

    /** Another app (or the lock screen) is in front: wait the same grace, then force one direct nudge. */
    private fun offScreen(now: Long, request: BellNudgeRequest): BellNudgeDecision {
        // The grace restarts from the moment the target conversation is in front again.
        waitingSince = null
        if (!request.accessibilityAvailable) { forceSince = null; return keep(BellNudgeAction.SKIP_NO_DEVICE) }
        if (request.userTypingElsewhere) { forceSince = null; return keep(BellNudgeAction.SKIP_USER_ACTIVE) }
        if (!request.targetInstalled) {
            // Nothing to launch or open: fail safe and do not try this batch again.
            forceAttempts = maxForceAttempts
            return keep(BellNudgeAction.SKIP_UNREACHABLE)
        }
        if (forceAttempts >= maxForceAttempts) return keep(BellNudgeAction.SKIP_FORCE_LIMIT)
        val forcedAt = lastForceAt
        if (forcedAt != null && now - forcedAt < cooldownMs) return keep(BellNudgeAction.SKIP_COOLDOWN)
        val since = forceSince ?: now.also { forceSince = it }
        if (idleGraceMs > 0L) {
            val left = idleGraceMs - (now - since)
            if (left > 0L) return BellNudgeDecision(BellNudgeAction.WAIT_FORCE, waitMs = left)
        }
        forceSince = null
        forceAttempts++
        lastForceAt = now
        // A launch that already landed on another conversation is not repeated: only the app's own notification remains.
        val action = if (request.titleKnown && !launchMissed) BellNudgeAction.FORCE_WAKE else BellNudgeAction.FORCE_NOTIFY
        return BellNudgeDecision(action, targetIds = request.unackedIds)
    }

    /** The target's app is in front: only its own conversation, an empty input and an idle AI get the bell. */
    private fun inFront(now: Long, request: BellNudgeRequest): BellNudgeDecision {
        // Back in front: an off-screen grace starts over from the next moment the conversation is not in front.
        forceSince = null
        if (!request.titleKnown) return stop(BellNudgeAction.SKIP_NO_TITLE)
        if (!request.titleMatches) {
            // Another conversation is open; a bell of ours may still sit in the target conversation's input.
            if (forceAttempts > 0) launchMissed = true
            return keep(BellNudgeAction.SKIP_OTHER_CONVERSATION)
        }
        if (request.userTypingElsewhere) return keep(BellNudgeAction.SKIP_USER_ACTIVE)
        if (request.targetBusy) return stop(BellNudgeAction.SKIP_TARGET_BUSY)
        if (request.userDraftPresent) return stop(BellNudgeAction.SKIP_USER_DRAFT)
        if (!request.inputPresent) return stop(BellNudgeAction.SKIP_NO_INPUT)
        // A bell that is no longer in the input (the app cleared it, or it went out) starts the wait over.
        if (!request.bellTyped) typedBell = false
        if (idleGraceMs <= 0L) return send(now, request.unackedIds)
        val since = if (request.bellTyped && typedBell) waitingSince else null
        if (since == null) {
            waitingSince = now
            typedBell = true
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

    /** The write of the bell failed: nothing of ours is in the input, so a bell is not remembered. */
    @Synchronized fun clearTypedBell() {
        typedBell = false
        waitingSince = null
    }

    /** A press was refused but the bell of ours still sits in the input: remember it so it can be taken back. */
    @Synchronized fun markBellLeft() {
        typedBell = true
        waitingSince = null
    }

    /** Forgets every mark, the cooldown and a waiting bell. */
    @Synchronized fun forget() {
        nudged.clear()
        lastSentAt = null
        lastForceAt = null
        waitingSince = null
        typedBell = false
        forceSince = null
        forceAttempts = 0
        launchMissed = false
    }

    /** How long until this target may be nudged again; 0 when it may be nudged now. */
    @Synchronized fun cooldownRemaining(): Long = lastSentAt?.let { (it + cooldownMs - clock()).coerceAtLeast(0L) } ?: 0L

    /** True while a bell this policy typed may still sit in the target's input (also after another app came to front). */
    @Synchronized fun hasTypedBell(): Boolean = typedBell

    /** Nothing is typed or sent now; a bell of ours already in the input is erased by the caller. */
    private fun stop(action: BellNudgeAction): BellNudgeDecision {
        val typed = typedBell
        waitingSince = null
        typedBell = false
        return BellNudgeDecision(action, eraseBell = typed)
    }

    /**
     * Target not in front: nothing can be erased now, but a bell of ours may still sit in the target conversation's input —
     * remember it ([hasTypedBell]) for when that app comes to the front again, even if the notices were acknowledged meanwhile.
     */
    private fun keep(action: BellNudgeAction): BellNudgeDecision {
        waitingSince = null
        return BellNudgeDecision(action, eraseBell = false)
    }

    /** Only the exact registered conversation in front can show or erase a bell of ours; anything else remembers it. */
    private fun stopOrKeep(request: BellNudgeRequest, action: BellNudgeAction): BellNudgeDecision =
        if (request.targetInFront && request.titleKnown && request.titleMatches) stop(action) else keep(action)

    /** The bell goes out: every notice it wakes is marked, so none of them is nudged a second time. */
    private fun send(now: Long, ids: Set<String>): BellNudgeDecision {
        waitingSince = null
        typedBell = false
        lastSentAt = now
        forceSince = null
        forceAttempts = 0
        launchMissed = false
        ids.forEach { nudged[it] = now }
        return BellNudgeDecision(BellNudgeAction.SEND_NOW, targetIds = ids)
    }

    companion object {
        /** The mark typed into the target's input: an ordinary message the AI app answers. */
        const val BELL = "🔔"
        /** How long the bell waits in the input — and the off-screen nudge waits before forcing — for an acknowledgement. */
        const val DEFAULT_IDLE_GRACE_MS = 9_000L
        /** One bell per target per minute, as for [WakeDebounce]. */
        const val DEFAULT_COOLDOWN_MS = 60_000L
        /** Notice ids remembered for the dedupe: well above the mailbox's own 256 entries. */
        const val MAX_REMEMBERED = 256
        /** Forced launches/notifications per unacknowledged batch: bounded, never an endless spam. */
        const val MAX_FORCE_ATTEMPTS = 3
    }
}

/** One [AiBellNudgePolicy] per recipient: a stop, cooldown or waiting bell of one recipient never touches another. */
internal class AiBellNudgePolicies(
    private val idleGraceMs: Long = AiBellNudgePolicy.DEFAULT_IDLE_GRACE_MS,
    private val cooldownMs: Long = AiBellNudgePolicy.DEFAULT_COOLDOWN_MS,
    private val maxRemembered: Int = AiBellNudgePolicy.MAX_REMEMBERED,
    private val maxForceAttempts: Int = AiBellNudgePolicy.MAX_FORCE_ATTEMPTS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val policies = object : LinkedHashMap<String, AiBellNudgePolicy>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AiBellNudgePolicy>?) = size > MAX_RECIPIENTS
    }

    @Synchronized fun forRecipient(recipientId: String): AiBellNudgePolicy = policies.getOrPut(recipientId) {
        AiBellNudgePolicy(idleGraceMs, cooldownMs, maxRemembered, maxForceAttempts, clock)
    }

    /** Recipients whose bell may still sit in an input. */
    @Synchronized fun typedRecipients(): List<String> = policies.filterValues { it.hasTypedBell() }.keys.toList()

    @Synchronized fun forgetAll() = policies.clear()

    companion object { const val MAX_RECIPIENTS = 64 }
}

/**
 * Ownership of the [AiBellNudgePolicy.BELL] sitting in a target input, per recipient: the text alone is never proof the
 * bell is AppBot's — the owner can type 🔔 as their own draft. Only the write AppBot made and read back in the registered
 * conversation ([markWrote]) makes that exact text ours, so a BELL nobody wrote for us stays the owner's draft and is
 * never sent or erased (the same rule as [ChatWakeRule.wake]'s typed memory). Thread-safe; one instance for the phone.
 */
internal class BellOwnership {
    private val owned = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** AppBot's own bell write was read back in the registered conversation: the BELL there is ours from now on. */
    fun markWrote(recipientId: String) { owned.add(recipientId) }

    /** The recipient's bell is no longer ours (sent, stopped, erased, or the policy forgot it). */
    fun clear(recipientId: String) { owned.remove(recipientId) }

    /** True while AppBot's own bell write is the one that put the bell there. */
    fun holds(recipientId: String): Boolean = recipientId in owned

    /** True only for the exact BELL text when AppBot's own write put it there; any other BELL text is the owner's draft. */
    fun isOurBell(recipientId: String, inputText: String?): Boolean =
        inputText == AiBellNudgePolicy.BELL && recipientId in owned
}

/** What the phone sees of one attempt. Every field comes from the mailbox or from the window in front, never from a guess. */
internal data class BellNudgeRequest(
    /** Notices queued for the recipient that nobody has acknowledged yet. */
    val unackedIds: Set<String> = emptySet(),
    /** The recipient's app is the focused window. */
    val targetInFront: Boolean = false,
    /** The recipient's conversation title is known (registered by [NoticeFollow]), so the bell can tell that conversation apart. */
    val titleKnown: Boolean = true,
    /** The focused window shows that exact conversation title. */
    val titleMatches: Boolean = true,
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
    /** The input holds exactly [AiBellNudgePolicy.BELL], and it is the mark AppBot itself wrote there ([BellOwnership]). */
    val bellTyped: Boolean = false,
    /** The screen can be read and typed now (accessibility service bound, not behind the lock screen). */
    val accessibilityAvailable: Boolean = true,
    /** The target app is installed and has a launch intent. */
    val targetInstalled: Boolean = true,
)

internal data class BellNudgeDecision(
    val action: BellNudgeAction,
    /** For [BellNudgeAction.TYPE_AND_WAIT] / [BellNudgeAction.WAIT_FORCE]: how long until the next decision is due. 0 otherwise. */
    val waitMs: Long = 0L,
    /** The notices this bell wakes (an empty set when nothing is typed or sent). */
    val targetIds: Set<String> = emptySet(),
    /** A bell of ours may still sit in the input and must be taken back. */
    val eraseBell: Boolean = false,
)

internal enum class BellNudgeAction {
    /** Nothing is unacknowledged any more: a waiting bell is taken back, nothing is sent. */
    CANCEL_ACKED,
    /** Every unacknowledged notice was already nudged once. */
    SKIP_ALREADY_NUDGED,
    /** Less than the cooldown passed since the last bell (or last forced nudge) for this target. */
    SKIP_COOLDOWN,
    /** The recipient polls on its own. */
    SKIP_TARGET_POLLING,
    /** The owner is typing somewhere else: never force a screen change under the owner's hands. */
    SKIP_USER_ACTIVE,
    /** The recipient's app is not the window in front and cannot be forced right now. */
    SKIP_NOT_IN_FRONT,
    /** The conversation title this recipient is registered under is not known, so the bell never types blind. */
    SKIP_NO_TITLE,
    /** Another conversation is open in the app: nothing is typed there. */
    SKIP_OTHER_CONVERSATION,
    /** The screen cannot be read now (no accessibility service, or the lock screen is up). */
    SKIP_NO_DEVICE,
    /** The target app is not installed (no launch intent): fail safe, nothing to wake. */
    SKIP_UNREACHABLE,
    /** The forced nudges allowed for this unacknowledged batch are spent. */
    SKIP_FORCE_LIMIT,
    /** The AI is still answering. */
    SKIP_TARGET_BUSY,
    /** The target's input holds the owner's words. */
    SKIP_USER_DRAFT,
    /** No input of the target could be found (or none is visible and editable). */
    SKIP_NO_INPUT,
    /** Wait the off-screen grace [BellNudgeDecision.waitMs] before deciding whether to force a nudge. */
    WAIT_FORCE,
    /** Launch the target app with its own launch intent so the bell can be typed into its conversation. */
    FORCE_WAKE,
    /** One AppBot notification (its own channel, opening the target app on tap); no text is exposed. */
    FORCE_NOTIFY,
    /** Type the bell and wait [BellNudgeDecision.waitMs] before asking again. */
    TYPE_AND_WAIT,
    /** Send the bell now. */
    SEND_NOW,
}
