package kr.kivilab.appbot

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Types a recipient's fixed wake phrase into its app and presses send. A wake that could not send is retried; the queue stays as it is. */
internal object AiWakeRunner {
    private const val TAG = "AppBotWake"
    private val debounce = WakeDebounce()
    private val pool: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ai-wake").apply { isDaemon = true } }
    private val outcomes = ConcurrentHashMap<String, String>()
    /** Recipients with a wake or a retry chain in flight: one path per recipient, so the debounce and the retry never run two at once. */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** The last wake result for a recipient ("sent", or the reason it did not send), shown in ai_list as wakeStatus. */
    fun outcomeOf(recipientId: String): String? = outcomes[recipientId]

    /** After a queued ai_send: wake the recipient (at most once a minute), in the background. Returns at once. */
    fun onQueued(ctx: Context, recipientId: String, target: WakeTarget) {
        if (!debounce.tryAcquire(recipientId) || !inFlight.add(recipientId)) return
        attempt(ctx.applicationContext, recipientId, target, 1)
    }

    private fun attempt(app: Context, recipientId: String, target: WakeTarget, n: Int): Unit = pool.execute {
        // A retry looks at the state first: the message may have been fetched, or the recipient may be polling again.
        if (n > 1 && (!AiNotificationTools.mailbox.hasPending(recipientId) || AiNotificationTools.mailbox.wakeFor(recipientId) == null)) {
            inFlight.remove(recipientId)
            return@execute
        }
        val outcome = runCatching { run(app, target) }.getOrElse { "error ${it.javaClass.simpleName}" }
        outcomes[recipientId] = outcome
        Log.i(TAG, "wake ${target.app} try $n: $outcome")
        if (WakeRetry.retryable(outcome) && n < WakeRetry.MAX_ATTEMPTS)
            pool.schedule({ attempt(app, recipientId, target, n + 1) }, WakeRetry.DELAY_MS, TimeUnit.MILLISECONDS)
        else inFlight.remove(recipientId)
    }

    internal fun run(ctx: Context, t: WakeTarget): String {
        val svc = AppBotA11yService.instance ?: return "accessibility_unavailable"
        val previous = svc.rootInActiveWindow?.packageName?.toString()
        val action = WakePolicy.decide(findControl(svc, t.app, t.input, null) { it.isEditable } != null)
        if (action == WakeAction.LAUNCH_THEN_TYPE) {
            val intent = ctx.packageManager.getLaunchIntentForPackage(t.app) ?: return "not_launchable"
            svc.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val input = await { findControl(svc, t.app, t.input, null) { it.isEditable } } ?: return "input_not_found"
        val window = input.windowId
        // A draft already in the input is saved, the input is cleared for the phrase, and the draft is put back after the send.
        val draft = wakeDraftOf(input.text, input.isShowingHintText)
        if (draft.isNotEmpty() && !put(input, "")) return if (put(input, draft)) "draft_clear_failed" else "draft_restore_failed"
        // Whatever fails before the send, the input goes back to what it held: the draft, or empty when there was none.
        fun failBeforeSend(reason: String): String =
            if (put(input, draft)) reason else if (draft.isEmpty()) "phrase_left_in_input" else "draft_restore_failed"
        if (!put(input, t.text)) return failBeforeSend("type_rejected")
        // The send control is looked for in the same window as the input, not in the first window that happens to have the id.
        val send = await { findControl(svc, t.app, t.send, window) } ?: return failBeforeSend("send_not_found")
        var node: AccessibilityNodeInfo? = send
        while (node != null && !node.isClickable) node = node.parent
        if (node == null || !node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return failBeforeSend("send_rejected")
        if (draft.isNotEmpty()) {
            Thread.sleep(600)
            val again = await { findControl(svc, t.app, t.input, window) { it.isEditable } }
            if (again == null || !put(again, draft)) return "draft_restore_failed"
        }
        if (action == WakeAction.LAUNCH_THEN_TYPE) restore(ctx, svc, previous, t.app)
        return "sent"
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

    /** Polls [find] for up to 8 s (the launched app needs a moment to show its window). */
    private fun <T> await(find: () -> T?): T? {
        val end = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < end) {
            find()?.let { return it }
            Thread.sleep(250)
        }
        return null
    }

    /**
     * A visible, enabled node of [pkg] that [id] names: its resource id (full, or the part after `:id/`), or exactly its visible text,
     * content description or hint. With [windowId] only that window is searched. What Android does with the write is the answer.
     */
    internal fun findControl(svc: AppBotA11yService, pkg: String, id: String, windowId: Int?,
                             accept: (AccessibilityNodeInfo) -> Boolean = { true }): AccessibilityNodeInfo? {
        var left = 3000
        fun names(n: AccessibilityNodeInfo): Boolean {
            val rid = n.viewIdResourceName
            return (rid != null && (rid == id || rid.substringAfter(":id/") == id)) ||
                n.text?.toString() == id || n.contentDescription?.toString() == id || n.hintText?.toString() == id
        }
        fun walk(n: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (n == null || left-- <= 0 || depth > 40) return null
            if (names(n) && n.isVisibleToUser && n.isEnabled && accept(n)) return n
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)?.let { return it }
            return null
        }
        for ((_, windows) in WindowInventory.displays(svc)) for (w in windows) {
            if (windowId != null && w.id != windowId) continue
            val root = w.root ?: continue
            if (root.packageName?.toString() != pkg) continue
            walk(root, 0)?.let { return it }
        }
        return null
    }
}
