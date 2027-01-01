package kr.kivilab.appbot

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The phone side of a notice wake ([ChatWakeRule]): it never launches or leaves an app, and falls back to one notification. */
internal object NoticeWaker {
    private const val TAG = "AppBotWake"
    private const val CHANNEL = "appbot-notice-wake"
    private const val MAX_TRIES = 10
    private val pool = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "notice-wake").apply { isDaemon = true } }
    // Its own limit, apart from ai_send wakes, one per chat app: a notice cannot swallow the wake of a message.
    private val trailing = TrailingWake(WakeDebounce()) { ms, task -> pool.schedule({ task() }, ms, TimeUnit.MILLISECONDS) }

    fun offer(ctx: Context, target: NoticeTarget, stillWanted: () -> Boolean, tellOnce: () -> Boolean, memory: WakeMemory, tries: Int = 0) {
        fun notify(app: Context) { if (tellOnce()) tap(app, target.app) }
        val app = ctx.applicationContext
        trailing.offer(target.app, stillWanted) {
            pool.execute {
                val screen = Screen.of() ?: return@execute notify(app)
                val outcome = runCatching { WindowCapture.activity.during { ChatWakeRule.wake(screen, target.app, target.title, memory) } }
                    .getOrElse { ChatWakeRule.Outcome.NOT_SENT }
                Log.i(TAG, "notice wake ${target.app}: $outcome")
                if (outcome.notify) notify(app)
                if (outcome.again && tries + 1 < MAX_TRIES && stillWanted()) offer(app, target, stillWanted, tellOnce, memory, tries + 1)
            }
        }
    }

    /** The focused application window now, or null without the accessibility service. */
    fun snapshot(): ChatSnap? = Screen.of()?.read()

    /**
     * The window in front as the notice wake reads and writes it (nothing is launched, a locked screen has no window), for another
     * front-of-screen user: the bell nudge ([AiBellNudge]). Null without the accessibility service.
     */
    internal fun device(): ChatDevice? = Screen.of()

    private class Screen(private val svc: AppBotA11yService) : ChatDevice {
        private var nodes = emptyList<AccessibilityNodeInfo>()

        override fun read(): ChatSnap? {
            // Behind the lock screen nothing is in front.
            if (svc.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
            val window = svc.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused } ?: return null
            val root = window.root ?: return null
            val kept = ArrayList<AccessibilityNodeInfo>()
            val out = ArrayList<ChatNode>()
            var left = 3000
            fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || left-- <= 0 || depth > 40) return
                val r = Rect().also { n.getBoundsInScreen(it) }
                out.add(ChatNode(kept.size, n.className?.toString().orEmpty(), n.contentDescription?.toString().orEmpty(),
                    if (n.isPassword || n.isShowingHintText) "" else n.text?.toString().orEmpty(), r.left, r.top, r.right, r.bottom,
                    n.isEditable, n.isFocused, n.isClickable, n.isPassword, n.isVisibleToUser && n.isEnabled))
                kept.add(n)
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
            }
            walk(root, 0)
            nodes = kept
            return ChatSnap(root.packageName?.toString().orEmpty(), svc.resources.displayMetrics.heightPixels, out)
        }

        // Check and write on the same node object, with nothing between.
        override fun write(input: ChatNode, expected: String, text: String): Boolean {
            val node = nodes.getOrNull(input.id) ?: return false
            if (!node.refresh()) return false
            if ((if (node.isShowingHintText) "" else node.text?.toString().orEmpty()) != expected) return false
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) })
        }

        override fun click(button: ChatNode) = nodes.getOrNull(button.id)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true

        override fun pause(ms: Long) = Thread.sleep(ms)

        companion object { fun of() = AppBotA11yService.instance?.let(::Screen) }
    }

    /**
     * One notification that opens the chat app when the owner taps it; it rings once while shown. Also the bell nudge's
     * fallback ([AiBellNudge]): AppBot's own channel and fixed text, never another app's name or any notice text.
     */
    internal fun tap(ctx: Context, pkg: String) {
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        runCatching {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.notice_wake_channel), NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(ctx, pkg.hashCode(), intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(pkg.hashCode(), Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(ctx.getString(R.string.notice_wake_title)).setContentText(ctx.getString(R.string.notice_wake_text))
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build())
        }
    }
}
