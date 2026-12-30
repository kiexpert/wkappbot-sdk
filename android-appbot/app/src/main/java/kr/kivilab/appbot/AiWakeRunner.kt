package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Types a recipient's fixed wake phrase into its app and presses send ([WakeSession]). The queue stays as it is. */
internal object AiWakeRunner {
    private const val TAG = "AppBotWake"
    private const val CHANNEL = "appbot-notice-wake"
    private val debounce = WakeDebounce()
    private val pool = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ai-wake").apply { isDaemon = true } }
    private val trailing = TrailingWake(debounce) { ms, task -> pool.schedule({ task() }, ms, TimeUnit.MILLISECONDS) }
    /** Recipients with a wake or its retry chain in flight, so two never run for one recipient. */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** After a queued ai_send: wake the recipient (at most once a minute), in the background. Returns at once. */
    /** [quiet]: a notice never brings the app up; a hidden app gets one ordinary notification instead. */
    fun onQueued(ctx: Context, recipientId: String, target: WakeTarget, quiet: Boolean = false) {
        val app = ctx.applicationContext
        fun start(to: WakeTarget) { if (inFlight.add(recipientId)) pool.execute { attempt(app, recipientId, to, 1, quiet) } }
        if (!quiet) { if (debounce.tryAcquire(recipientId)) start(target); return }
        val mailbox = AiNotificationTools.mailbox
        fun still() = mailbox.wakeFor(recipientId)?.takeIf { mailbox.hasPending(recipientId) }
        trailing.offer(recipientId, { still() != null }) { start(still() ?: target) }
    }

    private fun attempt(app: Context, recipientId: String, first: WakeTarget, n: Int, quiet: Boolean) {
        val mailbox = AiNotificationTools.mailbox
        // A retry looks again: the message may be fetched, the recipient polling, or its wake target changed.
        val target = if (n == 1) first else mailbox.wakeFor(recipientId)?.takeIf { mailbox.hasPending(recipientId) }
        if (target == null) { inFlight.remove(recipientId); return }
        // Types and clicks outside the MCP tool call that queued it, so it counts as tool activity on its own.
        val outcome = runCatching { WindowCapture.activity.during { run(app, target, quiet) } }.getOrElse { "error" }
        mailbox.noteWake(recipientId, outcome)
        Log.i(TAG, "wake ${target.app} try $n: $outcome")
        if (WakeRetry.retryable(outcome) && n < WakeRetry.MAX_ATTEMPTS)
            pool.schedule({ attempt(app, recipientId, target, n + 1, quiet) }, WakeRetry.DELAY_MS, TimeUnit.MILLISECONDS)
        else inFlight.remove(recipientId)
    }

    internal fun run(ctx: Context, t: WakeTarget, quiet: Boolean = false): String {
        val svc = AppBotA11yService.instance ?: return "accessibility_unavailable"
        val previous = svc.rootInActiveWindow?.packageName?.toString()
        val screen = Screen(ctx, svc, t)
        val action = WakePolicy.decide(screen.inputs().isNotEmpty())
        if (action == WakeAction.LAUNCH_THEN_TYPE && quiet) return tap(ctx, t.app)
        if (action == WakeAction.LAUNCH_THEN_TYPE) {
            val intent = ctx.packageManager.getLaunchIntentForPackage(t.app) ?: return "not_launchable"
            svc.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        // Whatever the outcome, an app AppBot brought up gives the screen back to what the owner had.
        return try {
            await { screen.inputs().ifEmpty { null } }
            WakeSession.run(screen, t.text)
        } finally {
            if (action == WakeAction.LAUNCH_THEN_TYPE) restore(ctx, svc, previous, t.app)
        }
    }

    /** One notification that opens the chat app when the owner taps it. */
    private fun tap(ctx: Context, pkg: String): String {
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return "not_launchable"
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.notice_wake_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(ctx, pkg.hashCode(), intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return runCatching {
            nm.notify(pkg.hashCode(), Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(ctx.getString(R.string.notice_wake_title)).setContentText(ctx.getString(R.string.notice_wake_text))
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build())
            "notified"
        }.getOrDefault("notification_refused")
    }

    /** Back to what the user had on screen before the wake (best effort; skipped when it was AppBot or the target). */
    private fun restore(ctx: Context, svc: AppBotA11yService, previous: String?, target: String) {
        if (previous == null || previous == target || previous == ctx.packageName) return
        Thread.sleep(800)
        ctx.packageManager.getLaunchIntentForPackage(previous)
            ?.let { svc.startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Polls [find] for up to 8 s (a launched app needs a moment to show its window). */
    private fun <T> await(find: () -> T?): T? {
        val end = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < end) {
            find()?.let { return it }
            Thread.sleep(250)
        }
        return null
    }

    private class Screen(private val ctx: Context, private val svc: AppBotA11yService, private val t: WakeTarget) : WakeScreen {
        private class Hit(val node: AccessibilityNodeInfo, val rank: Int, val title: String)

        /** The best-ranked visible, enabled matches of [name] in the target's windows (only [windowId] when given). */
        private fun find(name: String, windowId: Int?, editable: Boolean): List<Hit> {
            val hits = ArrayList<Hit>()
            for ((_, windows) in WindowInventory.displays(svc)) for (w in windows) {
                if (windowId != null && w.id != windowId) continue
                val root = w.root ?: continue
                if (root.packageName?.toString() != t.app) continue
                val title = w.title?.toString().orEmpty()
                var left = 3000
                fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                    if (n == null || left-- <= 0 || depth > 40) return
                    val r = wakeRank(name, n.viewIdResourceName, n.contentDescription, n.hintText, n.text, n.isPassword)
                    if (r >= 0 && n.isVisibleToUser && n.isEnabled && (!editable || n.isEditable)) hits.add(Hit(n, r, title))
                    for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
                }
                walk(root, 0)
            }
            val best = hits.minOfOrNull { it.rank } ?: return emptyList()
            return hits.filter { it.rank == best }
        }

        private fun typed(n: AccessibilityNodeInfo) = if (n.isShowingHintText) "" else n.text?.toString().orEmpty()

        // The conversation is told apart by the window's title and the input's hint; a switch that changes neither is not seen.
        override fun inputs() = find(t.input, null, true).map {
            WakeField(it.node.windowId, "${it.title}\u0000${it.node.hintText ?: ""}", typed(it.node))
        }

        override fun activeWindow() = svc.rootInActiveWindow?.windowId

        override fun write(windowId: Int, text: String): Boolean {
            val node = find(t.input, windowId, true).singleOrNull()?.node ?: return false
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
            node.refresh()
            return true
        }

        /** The send control nearest to the input of the same window: some apps show it only once there is text, so it is awaited. */
        override fun send(windowId: Int): WakeClick {
            val input = find(t.input, windowId, true).singleOrNull()?.node ?: return WakeClick.NOT_FOUND
            val near = bounds(input)
            val found = await { find(t.send, windowId, false).ifEmpty { null } } ?: return WakeClick.NOT_FOUND
            var node: AccessibilityNodeInfo? = found.minByOrNull {
                val b = bounds(it.node)
                val dx = (b.centerX() - near.centerX()).toLong()
                val dy = (b.centerY() - near.centerY()).toLong()
                dx * dx + dy * dy
            }?.node
            while (node != null && !node.isClickable) node = node.parent
            return if (node != null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) WakeClick.CLICKED else WakeClick.REFUSED
        }

        private fun bounds(n: AccessibilityNodeInfo) = Rect().also { n.getBoundsInScreen(it) }

        override fun keepForOwner(draft: String) {
            val clip = ClipData.newPlainText("draft", draft)
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        }

        override fun pause(ms: Long) = Thread.sleep(ms)
    }
}
