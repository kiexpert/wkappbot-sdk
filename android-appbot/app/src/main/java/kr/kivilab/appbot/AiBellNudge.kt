package kr.kivilab.appbot

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The phone side of [AiBellNudgePolicy]: when an AI app with a registered wake target is the window in front and a notice for it is
 * still unacknowledged, type [AiBellNudgePolicy.BELL] into that app's input and, if nothing acknowledges the notice within the
 * grace window, send it. The wake target itself ([WakeTarget], registered by ai_recv) says which app and recipient this is about;
 * the input and the send control are found the way the notice wake finds them ([ChatWakeRule]), never by a remembered place.
 *
 * What it never does: it starts no service, launches no app and never changes the screen — a nudge whose app is not in front is
 * dropped ([BellNudgeAction.SKIP_NOT_IN_FRONT]) — and it never writes over the owner's words, because a bell is only typed into an
 * input that is empty ([BellNudgeAction.SKIP_USER_DRAFT]). Everything is opt-in: [isEnabled] is false until the owner turns
 * [SETTING] on through `app_settings_set`.
 *
 * Wiring (the only two triggers, both one line):
 *  - [AppBotA11yService.onAccessibilityEvent] -> [onForeground]: an app came to the front;
 *  - [AiNotificationTools] -> [onQueued]: a message was queued for a recipient that is not polling.
 * Any other caller may use [onPending] with the pairing that owns the unacknowledged notices.
 */
internal object AiBellNudge {
    /** `app_settings_set {"setting":"ai_bell_nudge","enabled":true}`; the value is stored under [McpServer.PREFS]. */
    const val SETTING = "ai_bell_nudge"
    private const val KEY_ENABLED = "ai_bell_nudge_enabled"
    private const val TAG = "AppBotBellNudge"
    /** Bound on a single attempt's chained steps, so a screen that never settles cannot keep a recipient in flight. */
    private const val MAX_ROUNDS = 6
    private const val SEND_POLLS = 8
    private const val SEND_PAUSE_MS = 150L

    private val policy = AiBellNudgePolicy()
    private val pool = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ai-bell-nudge").apply { isDaemon = true } }
    /** Recipients with a step or its scheduled continuation in flight, so one recipient is never worked twice at once. */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    /** One foreground scan per app per window: accessibility events arrive many times a second. */
    private val scans = WakeDebounce(intervalMs = 1_500L)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        // Turning it off also takes back a bell that is waiting in an input.
        if (!enabled) policy.forget()
        Log.i(TAG, "bell nudge " + if (enabled) "on" else "off")
    }

    /** [app] came to the front: look, at most once per 1.5 s per app, for a recipient of it with an unacknowledged notice. */
    fun onForeground(ctx: Context, app: String) {
        if (!scans.tryAcquire(app) || !isEnabled(ctx)) return
        val appCtx = ctx.applicationContext ?: ctx
        pool.execute {
            val targets = runCatching { AiNotificationTools.bind(appCtx).mailbox.nudgeTargets(app) }.getOrDefault(emptyList())
            targets.forEach { offer(appCtx, it) }
        }
    }

    /** A message was queued for [recipientId] that is not polling: its app may be in front right now. */
    fun onQueued(ctx: Context, recipientId: String) {
        if (!isEnabled(ctx)) return
        val appCtx = ctx.applicationContext ?: ctx
        pool.execute {
            runCatching { AiNotificationTools.bind(appCtx).mailbox.nudgeTargets(null) }.getOrDefault(emptyList())
                .firstOrNull { it.recipientId == recipientId }?.let { offer(appCtx, it) }
        }
    }

    /** A pairing has unacknowledged notices: try its registered recipients now (the documented third entry point). */
    fun onPending(ctx: Context, pairing: String) {
        if (!isEnabled(ctx)) return
        val appCtx = ctx.applicationContext ?: ctx
        pool.execute {
            runCatching { AiNotificationTools.bind(appCtx).mailbox.nudgeTargets(null) }.getOrDefault(emptyList())
                .filter { it.pairing == pairing }.forEach { offer(appCtx, it) }
        }
    }

    private fun offer(ctx: Context, n: AiMailbox.Nudge) {
        if (!inFlight.add(n.recipientId)) return
        step(ctx, n.recipientId, n.pairing, n.wake.app, 1)
    }

    /** One step, and the next one only while the policy asks to wait and the attempt has rounds left. */
    private fun step(ctx: Context, recipientId: String, pairing: String, app: String, round: Int) {
        val wait = try {
            once(ctx, recipientId, pairing, app)
        } catch (e: Exception) {
            Log.i(TAG, "bell nudge $app stopped: " + e.javaClass.simpleName)
            0L
        }
        if (wait > 0L && round < MAX_ROUNDS)
            pool.schedule({ step(ctx, recipientId, pairing, app, round + 1) }, wait, TimeUnit.MILLISECONDS)
        else inFlight.remove(recipientId)
    }

    /** Reads the window in front once, asks the policy, and does at most what it asked. Returns how long to wait, 0 to stop. */
    private fun once(ctx: Context, recipientId: String, pairing: String, app: String): Long {
        val mailbox = AiNotificationTools.bind(ctx).mailbox
        val device = NoticeWaker.device()
        val snap = device?.read()
        val inFront = snap != null && snap.app == app
        val input = snap?.takeIf { inFront }?.let { ChatWakeRule.input(it) }
        val bellTyped = input?.text == AiBellNudgePolicy.BELL
        val decision = policy.decide(BellNudgeRequest(
            enabled = isEnabled(ctx),
            unackedIds = mailbox.unackedIds(pairing).toSet(),
            targetInFront = inFront,
            targetPolling = mailbox.nudgeTargets(app).none { it.recipientId == recipientId },
            userTypingElsewhere = !inFront && snap != null && snap.nodes.any { it.editable && it.focused },
            targetBusy = inFront && snap != null && ChatWakeRule.busy(snap),
            userDraftPresent = input != null && input.text.isNotEmpty() && !bellTyped,
            inputPresent = input != null,
            bellTyped = bellTyped,
        ))
        Log.i(TAG, "bell nudge " + app + ": " + decision.action)
        val dev = device
        val box = input
        return when (decision.action) {
            BellNudgeAction.TYPE_AND_WAIT -> {
                if (dev == null || box == null) 0L
                else WindowCapture.activity.during {
                    if (bellTyped) decision.waitMs
                    else if (dev.write(box, "", AiBellNudgePolicy.BELL) && bellInInput(dev, app)) decision.waitMs else 0L
                }
            }
            BellNudgeAction.SEND_NOW -> {
                val sent = if (dev == null) false else WindowCapture.activity.during { press(dev, app, box, bellTyped) }
                if (!sent) policy.notSent(decision.targetIds)
                Log.i(TAG, "bell nudge " + app + " sent: " + sent)
                0L
            }
            else -> {
                if (decision.eraseBell && bellTyped && dev != null && box != null)
                    WindowCapture.activity.during { dev.write(box, AiBellNudgePolicy.BELL, "") }
                0L
            }
        }
    }

    /** The bell is already in the input, or goes in now, and then the send control is pressed. */
    private fun press(device: ChatDevice, app: String, input: ChatNode?, bellTyped: Boolean): Boolean {
        if (!bellTyped) {
            if (input == null || input.text.isNotEmpty()) return false
            if (!device.write(input, "", AiBellNudgePolicy.BELL) || !bellInInput(device, app)) return false
        }
        // Some apps show their send control only once there is text, so it is awaited; every step reads the input again.
        for (i in 0 until SEND_POLLS) {
            val snap = device.read() ?: return false
            if (snap.app != app) return false
            val box = ChatWakeRule.input(snap) ?: return false
            if (box.text != AiBellNudgePolicy.BELL) return false
            if (ChatWakeRule.busy(snap)) return false
            val button = ChatWakeRule.send(snap, box)
            if (button != null) return device.click(button)
            device.pause(SEND_PAUSE_MS)
        }
        return false
    }

    /** True when the input of [app] in front holds exactly this attempt's bell. */
    private fun bellInInput(device: ChatDevice, app: String): Boolean {
        val snap = device.read() ?: return false
        return snap.app == app && ChatWakeRule.input(snap)?.text == AiBellNudgePolicy.BELL
    }
}
