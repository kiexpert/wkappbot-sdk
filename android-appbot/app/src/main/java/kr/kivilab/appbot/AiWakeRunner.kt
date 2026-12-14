package kr.kivilab.appbot

import android.app.KeyguardManager
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/** Types a recipient's fixed wake phrase into its app and presses send. Best effort: a failure leaves the queue as it is. */
internal object AiWakeRunner {
    private const val TAG = "AppBotWake"
    private val debounce = WakeDebounce()
    private val pool: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ai-wake").apply { isDaemon = true } }
    private val outcomes = ConcurrentHashMap<String, String>()

    /** The last wake result for a recipient ("sent", or the reason it did not send), shown in ai_list as wakeStatus. */
    fun outcomeOf(recipientId: String): String? = outcomes[recipientId]
    @Volatile private var lastUserClickAt = SystemClock.uptimeMillis()
    @Volatile private var running = false

    /** Called for every accessibility click event; our own send press while a wake runs is not the user. */
    fun noteClick() { if (!running) lastUserClickAt = SystemClock.uptimeMillis() }

    /** After a queued ai_send: wake the recipient once a minute, in the background. Returns at once. */
    fun onQueued(ctx: Context, recipientId: String, target: WakeTarget) {
        if (!debounce.tryAcquire(recipientId)) return
        attempt(ctx.applicationContext, recipientId, target, 1)
    }

    private fun attempt(app: Context, recipientId: String, target: WakeTarget, n: Int): Unit = pool.execute {
        val outcome = runCatching { run(app, target) }.getOrElse { "error ${it.javaClass.simpleName}" }
        outcomes[recipientId] = outcome
        Log.i(TAG, "wake ${target.app} try $n: $outcome")
        // Not sent: try again while the message still waits and the recipient is not polling; the reason stays listed.
        if (WakeRetry.retryable(outcome) && n < WakeRetry.MAX_ATTEMPTS && AiNotificationTools.mailbox.hasPending(recipientId) &&
            AiNotificationTools.mailbox.wakeFor(recipientId) != null)
            pool.schedule({ attempt(app, recipientId, target, n + 1) }, WakeRetry.DELAY_MS, TimeUnit.MILLISECONDS)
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
            // A draft the user already typed is saved, the input is cleared for the phrase, and the draft is put back after the send.
            val draft = wakeDraftOf(input.text, input.isShowingHintText)
            if (draft.isNotEmpty() && !put(input, "")) return "draft_clear_failed"
            fun failBeforeSend(reason: String): String =
                if (draft.isNotEmpty() && !put(input, draft)) "draft_restore_failed" else reason
            if (!put(input, t.text)) return failBeforeSend("type_rejected")
            val send = awaitNode(svc, t, t.send) ?: return failBeforeSend("send_not_found")
            var node: AccessibilityNodeInfo? = send
            while (node != null && !node.isClickable) node = node.parent
            if (node == null || !node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return failBeforeSend("send_rejected")
            if (draft.isNotEmpty()) {
                Thread.sleep(600)
                val again = awaitInput(svc, t)
                if (again == null || !put(again, draft)) return "draft_restore_failed"
            }
            if (action == WakeAction.LAUNCH_THEN_TYPE) restore(ctx, svc, previous, t.app)
            return "sent"
        } finally {
            running = false
        }
    }

    /** Write [text] into [node] and read it back; false when Android refused or the field shows something else. */
    private fun put(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        node.refresh()
        return wakeDraftOf(node.text, node.isShowingHintText) == text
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

    /** A visible, enabled node of [pkg] whose resource id is [id] (full id, or the part after `:id/`). What Android does with the write is the answer. */
    internal fun findNode(svc: AppBotA11yService, pkg: String, id: String, accept: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo? {
        var left = 3000
        fun walk(n: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (n == null || left-- <= 0 || depth > 40) return null
            val rid = n.viewIdResourceName
            if (rid != null && (rid == id || rid.substringAfter(":id/") == id) && n.isVisibleToUser && n.isEnabled && accept(n)) return n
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
