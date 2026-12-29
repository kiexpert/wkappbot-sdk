package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A remote request can only ask; the owner must open the local screen themselves. */
internal object GitHubOwnerPrompt {
    private const val CHANNEL = "owner-github-sign-in"
    private const val NOTIFICATION = 7123

    private val main = Handler(Looper.getMainLooper())
    private val state = MutableStateFlow<Long?>(null)
    val request = state.asStateFlow()
    private val ledger = OwnerPromptLedger()
    private var lapse: Runnable? = null

    @Synchronized fun status(): String = ledger.status()

    @Synchronized fun inProgress(): Boolean = ledger.inProgress()

    @Synchronized fun lastOutcome(): String? = ledger.lastOutcome?.wire

    @Synchronized fun opened(id: Long?) = ledger.opened(id)

    @Synchronized fun lastReason(): String? = ledger.lastReason

    @Synchronized fun record(id: Long?, outcome: SignInOutcome, reason: String? = null) = ledger.record(id, outcome, reason)

    /** [codeLifetimeSeconds] comes with the code GitHub issued; the prompt then lives exactly as long as that code. */
    @Synchronized fun setPhase(ctx: Context, expected: Long?, next: OwnerPromptLedger.Phase, codeLifetimeSeconds: Long? = null) {
        if (expected == null || ledger.current != expected) return
        ledger.setPhase(expected, next)
        arm(ctx.applicationContext, expected, ledger.timeoutMs(codeLifetimeSeconds))
    }

    @Synchronized fun requestOwner(ctx: Context) {
        val id = ledger.raise() ?: return // bounded, do not spam repeated MCP calls
        state.value = id
        val app = ctx.applicationContext
        arm(app, id, ledger.timeoutMs())
        // Straight to the enrollment screen: it is not exported, and it closes itself when no request is pending.
        notifyOwner(app, "앱봇에서 GitHub 연결", "요청하신 연결이라면 이 알림을 열어 진행해 주세요.",
            OwnerGitEnrollmentActivity::class.java)
    }

    /** GitHub approved while the browser is in front: the repository choice is one tap behind this notification. */
    fun grantArrived(ctx: Context) {
        notifyOwner(ctx.applicationContext, "GitHub 승인 완료", "눌러서 저장소를 고르면 연결이 끝나요.",
            OwnerGitEnrollmentActivity::class.java)
    }

    @Synchronized fun clear(ctx: Context, expected: Long? = null) = finish(ctx.applicationContext, expected, lapsed = false)

    private fun finish(ctx: Context, expected: Long?, lapsed: Boolean) {
        if (!ledger.end(expected, lapsed)) return
        lapse?.let(main::removeCallbacks)
        lapse = null
        state.value = null
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION) }
    }

    private fun arm(ctx: Context, id: Long, delayMs: Long?) {
        lapse?.let(main::removeCallbacks)
        lapse = delayMs?.let { delay ->
            Runnable { synchronized(this) { finish(ctx, id, lapsed = true) } }.also { main.postDelayed(it, delay) }
        }
    }

    fun openOwnerScreen(ctx: Context) {
        if (request.value == null) return
        // Reuse the private enrollment task, not MainActivity’s task; relaunching MainActivity clears its child activities.
        ctx.startActivity(Intent(ctx, OwnerGitEnrollmentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun notifyOwner(ctx: Context, title: String, text: String, screen: Class<*>): Boolean = runCatching {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "GitHub 로그인",
            NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val open = PendingIntent.getActivity(ctx, NOTIFICATION,
            Intent(ctx, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(NOTIFICATION, Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open).setAutoCancel(true).build())
        true
    }.getOrDefault(false)
}
