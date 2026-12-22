package kr.kivilab.appbot

import java.io.File

/** The Android-only edges of the session log (kept out of SessionLog.kt so the JVM host can share that file). */

/** The calling app's package for a uid, when the OS lets this app read it. */
fun CallerResolver.packageFor(ctx: android.content.Context, uid: Int): String? =
    runCatching { ctx.packageManager.getPackagesForUid(uid)?.firstOrNull() ?: ctx.packageManager.getNameForUid(uid) }.getOrNull()

/** The app-wide session log under files/sessions. */
object SessionLogs {
    @Volatile private var log: SessionLog? = null
    fun root(ctx: android.content.Context): File = File(ctx.filesDir, "sessions")
    fun get(ctx: android.content.Context): SessionLog = log ?: synchronized(this) {
        log ?: SessionLog(root(ctx), BuildConfig.VERSION_NAME).also { log = it }
    }
}
