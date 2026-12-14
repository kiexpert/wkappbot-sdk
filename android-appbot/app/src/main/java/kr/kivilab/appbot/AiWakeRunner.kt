package kr.kivilab.appbot

import android.app.KeyguardManager
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.Executors

/** Types a recipient's fixed wake phrase into its app and presses send. Best effort: a failure leaves the queue as it is. */
internal object AiWakeRunner {
    private const val TAG = "AppBotWake"
    private val debounce = WakeDebounce()
    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "ai-wake").apply { isDaemon = true } }
    @Volatile private var lastUserClickAt = SystemClock.uptimeMillis()
    @Volatile private var running = false

    /** Called for every accessibility click event; our own send press while a wake runs is not the user. */
    fun noteClick() { if (!running) lastUserClickAt = SystemClock.uptimeMillis() }

    /** After a queued ai_send: wake the recipient once a minute, in the background. Returns at once. */
    fun onQueued(ctx: Context, recipientId: String, target: WakeTarget) {
        if (!debounce.tryAcquire(recipientId)) return
        val app = ctx.applicationContext
        pool.execute { Log.i(TAG, "wake ${target.app}: " + runCatching { run(app, target) }.getOrElse { "error ${it.javaClass.simpleName}" }) }
    }

    internal fun run(ctx: Context, t: WakeTarget): String {
        val svc = AppBotA11yService.instance ?: return "accessibility_unavailable"
        val locked = (ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        val screenOn = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        val visible = findInput(svc, t) != null
        val idle = SystemClock.uptimeMillis() - lastUserClickAt
        val previous = svc.rootInActiveWindow?.packageName?.toString()
        val action = WakePolicy.decide(locked, screenOn, visible, idle)
        if (action == WakeAction.SKIP_LOCKED || action == WakeAction.SKIP_USER_ACTIVE) return action.name.lowercase()
        running = true
        try {
            if (action == WakeAction.LAUNCH_THEN_TYPE) {
                val intent = ctx.packageManager.getLaunchIntentForPackage(t.app) ?: return "not_launchable"
                svc.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            val input = awaitInput(svc, t) ?: return "input_not_found"
            if (!wakeInputIsFree(input.text, input.isShowingHintText)) return "input_has_draft"
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t.text) }
            if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "type_rejected"
            val send = awaitNode(svc, t, t.send) ?: return "send_not_found"
            var node: AccessibilityNodeInfo? = send
            while (node != null && !node.isClickable) node = node.parent
            if (node == null || !node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "send_rejected"
            if (action == WakeAction.LAUNCH_THEN_TYPE) restore(ctx, svc, previous, t.app)
            return "sent"
        } finally {
            running = false
        }
    }

    /** Back to what the user had on screen before the wake (best effort; skipped when it was AppBot or the target). */
    private fun restore(ctx: Context, svc: AppBotA11yService, previous: String?, target: String) {
        if (previous == null || previous == target || previous == ctx.packageName) return
        Thread.sleep(800)
        ctx.packageManager.getLaunchIntentForPackage(previous)
            ?.let { svc.startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun awaitInput(svc: AppBotA11yService, t: WakeTarget) = awaitNode(svc, t, t.input) { it.isEditable }
    private fun awaitNode(svc: AppBotA11yService, t: WakeTarget, id: String, accept: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo? {
        val end = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < end) {
            findNode(svc, t.app, id, accept)?.let { return it }
            Thread.sleep(250)
        }
        return null
    }

    private fun findInput(svc: AppBotA11yService, t: WakeTarget) = findNode(svc, t.app, t.input) { it.isEditable }

    /** A visible, enabled node of [pkg] whose resource id is [id] (full id, or the part after `:id/`); never a password field. */
    internal fun findNode(svc: AppBotA11yService, pkg: String, id: String, accept: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo? {
        var left = 3000
        fun walk(n: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (n == null || left-- <= 0 || depth > 40) return null
            val rid = n.viewIdResourceName
            if (rid != null && (rid == id || rid.substringAfter(":id/") == id) && n.isVisibleToUser && n.isEnabled &&
                !n.isPassword && accept(n)) return n
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)?.let { return it }
            return null
        }
        for ((_, windows) in WindowInventory.displays(svc)) for (w in windows) {
            val root = w.root ?: continue
            if (root.packageName?.toString() != pkg) continue
            walk(root, 0)?.let { return it }
        }
        return null
    }
}
