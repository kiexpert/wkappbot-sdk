package kr.kivilab.appbot

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The phone side of [AiBellNudgePolicy]: an AI conversation that follows the phone ([NoticeFollow]) has notices nobody
 * acknowledged and is not polling. When that exact conversation (app and title, the same rule the notice wake uses) is the
 * window in front with an empty input, AppBot types [AiBellNudgePolicy.BELL] into it and — if nothing acknowledges the
 * notices within the grace window — sends it. When that conversation is not in front and the notices are still
 * unacknowledged after the same grace, AppBot forces one direct nudge instead of waiting for the owner: it launches the
 * target app with its own launch intent, types the bell in the registered conversation and gives the previous app back
 * ([BellNudgeAction.FORCE_WAKE]); when it cannot prove the conversation (no title registered), or the app cannot be
 * launched, it shows one AppBot notification that opens the app on tap ([BellNudgeAction.FORCE_NOTIFY]). The forced path
 * is bounded: at most [AiBellNudgePolicy.MAX_FORCE_ATTEMPTS] attempts per unacknowledged batch, one per cooldown, never
 * while the owner is typing, and never for an app that is not installed.
 *
 * What it never does: it never writes into an unverified conversation or over the owner's words, never puts message text
 * or a notice id in a log or a notification (the bell is one emoji, the notification is AppBot's own fixed text), and
 * never starts anything unless the owner turned the setting on ([isEnabled] is false until the owner does).
 *
 * Wiring:
 *  - [AppBotA11yService.onAccessibilityEvent] -> [onForeground]: an app came to the front;
 *  - [AiNotificationTools] `onNoticeWake` -> [onNotice]: a notice was queued for a followed conversation that is not polling;
 *  - [onPending] for any other caller with the pairing that owns the unacknowledged notices.
 */
internal object AiBellNudge {
    /** `app_settings_set {"setting":"ai_bell_nudge","enabled":false}` may only turn it OFF; see [AiBellNudgeSwitchPolicy]. */
    const val SETTING = AiBellNudgeSwitchPolicy.SETTING
    private const val KEY_ENABLED = "ai_bell_nudge_enabled"
    private const val TAG = "AppBotBellNudge"
    /** Bound on a single attempt's chained steps, so a screen that never settles cannot keep a recipient in flight. */
    private const val MAX_ROUNDS = 12
    private const val SEND_POLLS = 8
    private const val SEND_PAUSE_MS = 150L
    /** Bounded re-check after a skip that can clear by itself (owner stops typing, screen unlocks, cooldown ends). */
    private const val RECHECK_MS = 10_000L
    /** Time a launched app gets to show its window before the next decision reads the screen again. */
    private const val FORCE_SETTLE_MS = 1_500L
    /** Pause before giving the screen back to the app the owner had (as [AiWakeRunner] does). */
    private const val RESTORE_PAUSE_MS = 800L

    private val policies = AiBellNudgePolicies()
    private val pool = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ai-bell-nudge").apply { isDaemon = true } }
    /** Recipients with a step or its scheduled continuation in flight, so one recipient is never worked twice at once. */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    /** One foreground scan per app per window: accessibility events arrive many times a second. */
    private val scans = WakeDebounce(intervalMs = 1_500L)
    /** The app the owner had before a forced launch, so the screen can be given back when the attempt ends. */
    private val restoreTo = ConcurrentHashMap<String, String>()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)

    /**
     * Changes the switch for [actor]: null when applied, or the refusal code (`owner_only`) — a tool may only turn it off,
     * the owner's app settings screen ([WkadbPolicy.SwitchActor.OWNER]) may turn it on. Turning it off also takes back a
     * bell of ours that is waiting in an input.
     */
    fun setEnabled(ctx: Context, enabled: Boolean, actor: WkadbPolicy.SwitchActor = WkadbPolicy.SwitchActor.MCP_TOOL): String? {
        AiBellNudgeSwitchPolicy.refusal(actor, enabled)?.let { return it }
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) {
            val appCtx = ctx.applicationContext ?: ctx
            pool.execute { takeBackWaiting(appCtx, null) }
        }
        Log.i(TAG, "bell nudge " + if (enabled) "on" else "off")
        return null
    }

    /** [app] came to the front: look, at most once per 1.5 s per app, for its followed conversations with unacknowledged notices. */
    fun onForeground(ctx: Context, app: String) {
        if (!isEnabled(ctx)) {
            // Turned off while a bell of ours was waiting in this app: take it back now that the app is in front.
            val typed = policies.typedRecipients()
            if (typed.isNotEmpty() && scans.tryAcquire(app)) {
                val appCtx = ctx.applicationContext ?: ctx
                pool.execute { takeBackWaiting(appCtx, app) }
            }
            return
        }
        if (!scans.tryAcquire(app)) return
        val appCtx = ctx.applicationContext ?: ctx
        pool.execute {
            val core = runCatching { AiNotificationTools.bind(appCtx) }.getOrNull() ?: return@execute
            val targets = runCatching { core.follow.wakeTargets(app) }.getOrDefault(emptyList())
            targets.forEach { (pairing, target) -> offer(appCtx, core.follow.seatKey(target.session), pairing, target.app) }
        }
    }

    /** A notice was queued for a followed conversation that is not polling: that conversation may need the bell. */
    fun onNotice(ctx: Context, target: NoticeTarget) {
        if (!isEnabled(ctx)) return
        val appCtx = ctx.applicationContext ?: ctx
        pool.execute {
            val core = runCatching { AiNotificationTools.bind(appCtx) }.getOrNull() ?: return@execute
            val pairing = core.follow.pairingOf(target.session) ?: return@execute
            offer(appCtx, core.follow.seatKey(target.session), pairing, target.app)
        }
    }

    /** A pairing has unacknowledged notices: try its followed conversations now (the documented third entry point). */
    fun onPending(ctx: Context, pairing: String) {
        if (!isEnabled(ctx)) return
        val appCtx = ctx.applicationContext ?: ctx
        pool.execute {
            val core = runCatching { AiNotificationTools.bind(appCtx) }.getOrNull() ?: return@execute
            runCatching { core.follow.wakeTargets(null) }.getOrDefault(emptyList())
                .filter { it.first == pairing }
                .forEach { (p, target) -> offer(appCtx, core.follow.seatKey(target.session), p, target.app) }
        }
    }

    private fun offer(ctx: Context, recipientId: String, pairing: String, app: String) {
        if (!inFlight.add(recipientId)) return
        step(ctx, recipientId, pairing, app, 1)
    }

    /** One step, and the next one only while the policy asks to wait and the attempt has rounds left. */
    private fun step(ctx: Context, recipientId: String, pairing: String, app: String, round: Int) {
        val wait = try {
            once(ctx, recipientId, pairing, app)
        } catch (e: Exception) {
            Log.i(TAG, "bell nudge $app stopped: " + e.javaClass.simpleName)
            0L
        }
        if (wait > 0L && round < MAX_ROUNDS) {
            pool.schedule({ step(ctx, recipientId, pairing, app, round + 1) }, wait, TimeUnit.MILLISECONDS)
        } else {
            inFlight.remove(recipientId)
            restore(ctx, recipientId, app)
        }
    }

    /** Reads the window in front once, asks the policy, and does at most what it asked. Returns how long to wait, 0 to stop. */
    private fun once(ctx: Context, recipientId: String, pairing: String, app: String): Long {
        val core = AiNotificationTools.bind(ctx)
        val mailbox = core.mailbox
        val follow = core.follow
        val device = NoticeWaker.device()
        val snap = device?.read()
        val inFront = snap != null && snap.app == app
        val input = snap?.takeIf { inFront }?.let { ChatWakeRule.input(it) }
        val bellTyped = input != null && input.text == AiBellNudgePolicy.BELL
        val title = follow.titleForSeat(recipientId, app)?.takeIf { it.isNotBlank() }
        val titleMatches = title != null && snap != null && inFront && ChatWakeRule.title(snap) == title
        val session = follow.sessionForSeat(recipientId)
        val policy = policies.forRecipient(recipientId)
        val imeOpen = AppBotA11yService.instance?.windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        // Never take the screen away from a bank or brokerage app (a transfer confirmation may be on it), like the owner's own typing.
        val financialInFront = snap != null && !inFront && WkadbPolicy.looksFinancial(snap.app)
        val decision = policy.decide(BellNudgeRequest(
            enabled = isEnabled(ctx),
            unackedIds = mailbox.unackedIds(pairing, recipientId, session).toSet(),
            targetInFront = inFront,
            titleKnown = title != null,
            titleMatches = titleMatches,
            targetPolling = mailbox.polling(pairing, recipientId),
            userTypingElsewhere = snap != null && !inFront && (imeOpen || snap.nodes.any { it.editable && it.focused }),
            sensitiveAppInFront = financialInFront,
            targetBusy = inFront && snap != null && ChatWakeRule.busy(snap),
            userDraftPresent = input != null && input.text.isNotEmpty() && !bellTyped,
            inputPresent = input != null,
            bellTyped = bellTyped,
            accessibilityAvailable = snap != null,
            targetInstalled = installed(ctx, app),
        ))
        Log.i(TAG, "bell nudge $app: " + decision.action)
        val dev = device
        val box = input
        return when (decision.action) {
            BellNudgeAction.TYPE_AND_WAIT -> {
                if (dev == null || box == null || title == null) 0L
                else WindowCapture.activity.during {
                    if (bellTyped) decision.waitMs
                    else if (dev.write(box, "", AiBellNudgePolicy.BELL) && bellInInput(dev, app, title)) decision.waitMs
                    else { policy.clearTypedBell(); 0L }
                }
            }
            BellNudgeAction.SEND_NOW -> {
                val sent = if (dev == null || title == null) false
                    else WindowCapture.activity.during { press(dev, app, title, box, bellTyped) }
                if (!sent) {
                    policy.notSent(decision.targetIds)
                    // A press refused with our bell still in the input: keep the memory so it can be taken back.
                    if (dev != null && title != null && bellInInput(dev, app, title)) policy.markBellLeft()
                }
                Log.i(TAG, "bell nudge $app sent: $sent")
                0L
            }
            BellNudgeAction.WAIT_FORCE -> decision.waitMs
            BellNudgeAction.FORCE_WAKE -> {
                val previous = snap?.app
                if (!launch(ctx, app)) {
                    // Launch refused: fail safe to one AppBot notification that opens the app on tap.
                    NoticeWaker.tap(ctx, app)
                    0L
                } else {
                    if (previous != null && previous != app && previous != ctx.packageName) restoreTo[recipientId] = previous
                    FORCE_SETTLE_MS
                }
            }
            BellNudgeAction.FORCE_NOTIFY -> {
                // AppBot's own notification (fixed text, its own channel) that opens the app on tap; no notice text.
                NoticeWaker.tap(ctx, app)
                0L
            }
            BellNudgeAction.SKIP_USER_ACTIVE, BellNudgeAction.SKIP_SENSITIVE_APP, BellNudgeAction.SKIP_NO_DEVICE,
            BellNudgeAction.SKIP_COOLDOWN -> RECHECK_MS
            else -> {
                if (decision.eraseBell && bellTyped && titleMatches && dev != null && box != null)
                    WindowCapture.activity.during { dev.write(box, AiBellNudgePolicy.BELL, "") }
                0L
            }
        }
    }

    /** True when [app] is installed and has a launch intent: an uninstalled app is never forced and never typed into. */
    private fun installed(ctx: Context, app: String): Boolean =
        runCatching { ctx.packageManager.getLaunchIntentForPackage(app) != null }.getOrDefault(false)

    /** Launches [app] with its own launch intent through the accessibility service, as the message wake does. */
    private fun launch(ctx: Context, app: String): Boolean {
        val svc = AppBotA11yService.instance ?: return false
        val intent = runCatching { ctx.packageManager.getLaunchIntentForPackage(app) }.getOrNull() ?: return false
        return runCatching { svc.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)
    }

    /**
     * Gives the screen back to the app the owner had before a forced launch, only while the target [app] is still the
     * window in front and the screen is unlocked — a screen the owner moved on to is never taken over. Runs off the
     * chain so no other recipient waits for the pause.
     */
    private fun restore(ctx: Context, recipientId: String, app: String) {
        val previous = restoreTo.remove(recipientId) ?: return
        pool.schedule({
            val svc = AppBotA11yService.instance ?: return@schedule
            runCatching {
                if (svc.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return@runCatching
                if (svc.rootInActiveWindow?.packageName?.toString() != app) return@runCatching
                ctx.packageManager.getLaunchIntentForPackage(previous)
                    ?.let { svc.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }, RESTORE_PAUSE_MS, TimeUnit.MILLISECONDS)
    }

    /**
     * Takes back a bell of ours that is waiting in an input (the owner turned the setting off): only inside the exact
     * registered conversation in front. A bell in a conversation that is not in front is remembered and taken back when
     * that app comes to the front ([onForeground] with the switch off).
     */
    private fun takeBackWaiting(ctx: Context, app: String?) {
        val typed = policies.typedRecipients()
        if (typed.isEmpty()) return
        val core = runCatching { AiNotificationTools.bind(ctx) }.getOrNull() ?: return
        val targets = typed.associateWith { id -> core.follow.targetForSeat(id) }
        // A recipient whose conversation is no longer known has nothing we could erase.
        targets.filterValues { it == null }.keys.forEach { policies.forRecipient(it).forget() }
        val mine = targets.filter { (_, target) -> target != null && (app == null || target.app == app) }
        if (mine.isEmpty()) return
        val device = NoticeWaker.device() ?: return
        val snap = device.read() ?: return
        for ((id, target) in mine) {
            target ?: continue
            if (snap.app != target.app || ChatWakeRule.title(snap) != target.title) continue
            val box = ChatWakeRule.input(snap)
            if (box != null && box.text == AiBellNudgePolicy.BELL) {
                val erased = WindowCapture.activity.during { device.write(box, AiBellNudgePolicy.BELL, "") }
                if (!erased) continue
            }
            policies.forRecipient(id).forget()
        }
    }

    /** The bell is already in the input, or goes in now, and then the send control is pressed. */
    private fun press(device: ChatDevice, app: String, title: String, input: ChatNode?, bellTyped: Boolean): Boolean {
        if (!bellTyped) {
            if (input == null || input.text.isNotEmpty()) return false
            if (!device.write(input, "", AiBellNudgePolicy.BELL) || !bellInInput(device, app, title)) return false
        }
        // Some apps show their send control only once there is text, so it is awaited; every step reads the input again.
        for (i in 0 until SEND_POLLS) {
            val snap = device.read() ?: return false
            if (snap.app != app || ChatWakeRule.title(snap) != title) return false
            val box = ChatWakeRule.input(snap) ?: return false
            if (box.text != AiBellNudgePolicy.BELL) return false
            if (ChatWakeRule.busy(snap)) return false
            val button = ChatWakeRule.send(snap, box)
            if (button != null) return device.click(button)
            device.pause(SEND_PAUSE_MS)
        }
        return false
    }

    /** True when the focused window of [app] shows the registered conversation [title] and its input holds our bell. */
    private fun bellInInput(device: ChatDevice, app: String, title: String): Boolean {
        val snap = device.read() ?: return false
        return snap.app == app && ChatWakeRule.title(snap) == title && ChatWakeRule.input(snap)?.text == AiBellNudgePolicy.BELL
    }
}
