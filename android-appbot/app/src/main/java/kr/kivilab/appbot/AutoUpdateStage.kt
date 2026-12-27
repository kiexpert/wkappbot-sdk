package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.io.File

/** One exact app-private cache, never a PackageInstaller session. No automatic install intent.
 * An explicit owner Settings tap revalidates and hands it to the unchanged installer. */
internal object AutoUpdateStage {
    private const val PREFS = "appbot_auto_update_stage"
    private const val VERSION = "version"
    private const val SHA = "sha256"
    private const val NOTICE_VERSION = "noticeVersion"
    private const val NOTICE_SHA = "noticeSha256"
    private const val NOTICE_ID = 7742
    private const val CHANNEL = "owner-apk-update"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun file(ctx: Context) = File(ctx.cacheDir, "appbot-auto-verified.apk")

    fun cached(ctx: Context, version: Long, digest: String): File? = file(ctx).takeIf {
        it.isFile && AutomaticUpdatePolicy.matchesCached(
            prefs(ctx).getLong(VERSION, -1), prefs(ctx).getString(SHA, "") ?: "", version, digest)
    }

    fun store(ctx: Context, source: File, version: Long, digest: String): File {
        check(source.isFile && AutomaticUpdatePolicy.matchesCached(version, digest, version, digest))
        val target = file(ctx)
        // Only this cache file is replaced; an interrupted write cannot become a trusted stage.
        check(!target.exists() || target.delete()) { "old_update_cache_unavailable" }
        check(source.renameTo(target)) { "update_cache_move_failed" }
        check(prefs(ctx).edit().putLong(VERSION, version).putString(SHA, digest).commit())
        return target
    }

    fun discard(ctx: Context) {
        file(ctx).delete()
        prefs(ctx).edit().remove(VERSION).remove(SHA).apply()
        cancelNotice(ctx)
    }

    fun cancelNotice(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
    }

    /** A tap only opens the normal UI. It cannot auto-install or simulate the owner. */
    fun notifyPrepared(ctx: Context, version: Long, digest: String) {
        val p = prefs(ctx)
        if (AutomaticUpdatePolicy.matchesCached(
                p.getLong(NOTICE_VERSION, -1), p.getString(NOTICE_SHA, "") ?: "", version, digest)) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "WKAppBot 업데이트", NotificationManager.IMPORTANCE_DEFAULT))
        check(nm.areNotificationsEnabled() && nm.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE) {
            "owner_notifications_required"
        }
        val open = PendingIntent.getActivity(ctx, NOTICE_ID,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(NOTICE_ID, Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            // Keep this distinct owner action out of Android auto-group summaries.
            .setGroup("owner-apk-prepared")
            .setContentTitle("WKAppBot 새 버전 준비 완료")
            .setContentText("앱에서 새 버전 설치를 선택하고 Android 설치 확인을 해 주세요.")
            .setContentIntent(open).setAutoCancel(true).build())
        // Same notice ID means a crash before committing this marker cannot stack notices.
        check(p.edit().putLong(NOTICE_VERSION, version).putString(NOTICE_SHA, digest).commit())
    }
}
