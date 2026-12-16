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

    private const val TIMEOUT_MS = 5 * 60 * 1_000L
    private val main = Handler(Looper.getMainLooper())
    private val state = MutableStateFlow<Long?>(null)
    val request = state.asStateFlow()
    private var generation = 0L
    internal enum class Phase(val wire: String) {
        OWNER_APPROVAL_REQUIRED("owner_approval_required"),
        GITHUB_VERIFICATION_PENDING("github_verification_pending"),
        REPOSITORY_SELECTION_REQUIRED("repository_selection_required"),
        SAVING("saving")
    }
    private var phase = Phase.OWNER_APPROVAL_REQUIRED

    @Synchronized fun status(): String = if (state.value == null) "not_enrolled" else phase.wire

    @Synchronized fun setPhase(expected: Long?, next: Phase) {
        if (expected != null && state.value == expected) phase = next
    }

    @Synchronized fun requestOwner(ctx: Context) {
        if (state.value != null) return // bounded, do not spam repeated MCP calls
        val id = ++generation
        phase = Phase.OWNER_APPROVAL_REQUIRED
        state.value = id
        val app = ctx.applicationContext
        main.postDelayed({ clear(app, id) }, TIMEOUT_MS)
        notifyOwner(app)
    }

    @Synchronized fun clear(ctx: Context, expected: Long? = null) {
        if (expected != null && state.value != expected) return
        state.value = null
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION) }
    }

    fun openOwnerScreen(ctx: Context) {
        if (request.value == null) return
        // Reuse the private enrollment task, not MainActivity’s task; relaunching MainActivity clears its child activities.
        ctx.startActivity(Intent(ctx, OwnerGitEnrollmentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun notifyOwner(ctx: Context): Boolean = runCatching {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "GitHub 로그인",
            NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val open = PendingIntent.getActivity(ctx, NOTIFICATION,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(NOTIFICATION, Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("앱봇에서 GitHub 연결")
            .setContentText("요청하신 연결이라면 이 알림을 열어 진행해 주세요.")
            .setContentIntent(open).setAutoCancel(true).build())
        true
    }.getOrDefault(false)
}
