package kr.kivilab.appbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import kr.kivilab.appbot.ui.DictationAutoStartup
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Checks GitHub Releases for a newer signed build, downloads it, verifies its sha256, and opens
 * a PackageInstaller session -- the final system confirmation tap always stays the device owner's;
 * this never silently installs anything. Runs on app open (MainActivity.onCreate), once a day via
 * WorkManager (UpdateCheckWorker), and on demand via the Settings screen's "새 버전 설치" button
 * ([installNow]). Never touches the Play Store.
 *
 * Debug builds only: [setDebugBaseUrlOverride] lets CI point this at a local test server instead
 * of the real GitHub API, so the emulator leg can prove the download/verify/install-trigger path
 * without depending on a real release existing. A release build ignores it entirely -- no other
 * app could use it to redirect a real device's update checks, since DeviceChecks.isDebugBuild
 * reads AGP's own manifest flag, not anything this override itself could influence.
 */
object UpdateManager {

    /**
     * Live progress for the Settings screen's "새 버전 설치" button -- a superset of what the
     * silent automatic check (app open, daily WorkManager) also drives through, since both paths
     * share [performCheck]/[downloadAndInstall]/[installApk]. A background automatic check
     * passing through DOWNLOADING/VERIFYING while the owner happens to be looking at Settings is
     * harmless -- it is real, true progress either way, not a fabricated manual-only state.
     */
    enum class InstallPhase { IDLE, CHECKING, DOWNLOADING, VERIFYING, AWAITING_PERMISSION, AWAITING_CONFIRMATION, DONE, ERROR }

    @Volatile
    var installPhase: InstallPhase = InstallPhase.IDLE
        private set

    /** Only meaningful while [installPhase] is DOWNLOADING. */
    @Volatile
    var downloadPercent: Int = 0
        private set

    private const val PREFS = "appbot_update"
    private const val KEY_LAST_CHECK_MS = "lastCheckMs"
    private const val KEY_LATEST_VERSION_CODE = "latestVersionCode"
    private const val KEY_LATEST_VERSION_NAME = "latestVersionName"
    private const val KEY_LAST_ERROR = "lastError"
    private const val KEY_OPEN_AFTER_UPDATE = "openAfterUpdate"
    private const val KEY_MCP_INSTALL = "mcpInstallEnabled"
    private const val KEY_LATEST_SHA256 = "latestSha256"
    private const val UPDATE_CHANNEL = "owner-apk-update"
    internal const val UPDATE_NOTICE_ID = 7741
    internal const val EXTRA_MCP_UPDATE = "wkappbotMcpUpdate"
    internal const val ACTION_DISMISS_UPDATE = "kr.kivilab.appbot.DISMISS_MCP_UPDATE"
    private val attempts = UpdateAttemptGate()
    @Volatile private var explicitPermissionPending = false
    private var lastMcpRequestMs: Long? = null
    private data class Expected(val versionCode: Long, val sha256: String)
    private const val DOWNLOAD_ROOT = "https://github.com/kiexpert/wkappbot-sdk/releases/download/android-appbot-v0.1.0-debug/"

    private const val KEY_DEBUG_BASE_URL = "debugBaseUrlOverride"

    /** One release per build, never replaced: what it serves cannot be stale. */
    private const val NUMBERED_ROOT = "https://github.com/kiexpert/wkappbot-sdk/releases/download/android-appbot-r"
    private const val RELEASES_API = "https://api.github.com/repos/kiexpert/wkappbot-sdk/releases/tags/android-appbot-v0.1.0-debug"
    private const val RELEASE_VERSION_ASSET_NAME = "appbot-version.json"
    private const val DEBUG_VERSION_ASSET_NAME = "appbot-debug-version.json"


    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mcpInstallEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_MCP_INSTALL, false)

    fun setMcpInstallEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_MCP_INSTALL, enabled).apply()
        if (!enabled) ctx.getSystemService(NotificationManager::class.java).cancel(UPDATE_NOTICE_ID)
    }

    private fun ensureUpdateChannel(ctx: Context): NotificationManager {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(UPDATE_CHANNEL, "WKAppBot 업데이트", NotificationManager.IMPORTANCE_DEFAULT))
        return nm
    }

    private fun canNotifyOwner(ctx: Context): Boolean {
        val nm = ensureUpdateChannel(ctx)
        return nm.areNotificationsEnabled() && nm.getNotificationChannel(UPDATE_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private data class PendingConfirmation(val sessionId: Int, val intent: Intent, val versionCode: Long)

    /** Build of the installer session committed last; read when its confirmation arrives. */
    @Volatile private var committedVersion = -1L
    private val supersededSessions = java.util.Collections.synchronizedSet(HashSet<Int>())

    /** The installer still reports the end of a session we withdrew; that report says nothing about the newer one. */
    internal fun isSuperseded(sessionId: Int) = sessionId in supersededSessions

    /** Withdraw an unanswered confirmation of an older build so that the newer published one can be offered. */
    @Synchronized private fun supersedePending(ctx: Context, requested: Long): Boolean {
        val pending = pendingConfirmation ?: return false
        if (installPhase != InstallPhase.AWAITING_CONFIRMATION || attempts.busy()) return false
        val published = prefs(ctx).getLong(KEY_LATEST_VERSION_CODE, -1)
        if (!AutomaticUpdatePolicy.supersedes(pending.versionCode, requested, published)) return false
        supersededSessions.add(pending.sessionId)
        pendingConfirmation = null
        installPhase = InstallPhase.IDLE
        clearOpenAfterUpdate(ctx)
        ctx.getSystemService(NotificationManager::class.java).cancel(UPDATE_NOTICE_ID)
        runCatching { ctx.packageManager.packageInstaller.abandonSession(pending.sessionId) }
        return true
    }

    @Volatile
    private var pendingConfirmation: PendingConfirmation? = null

    internal fun rememberConfirmation(sessionId: Int, confirmIntent: Intent) {
        require(sessionId >= 0) { "install confirmation session was missing" }
        pendingConfirmation = PendingConfirmation(sessionId, Intent(confirmIntent), committedVersion)
        installPhase = InstallPhase.AWAITING_CONFIRMATION
    }

    /** A deliberate tap in Settings reopens the original system prompt, never approves it. */
    private fun reopenConfirmation(ctx: Context) {
        val pending = pendingConfirmation ?: return
        try {
            check(ctx.packageManager.packageInstaller.getSessionInfo(pending.sessionId) != null) {
                "install session ended; tap install again to retry"
            }
            ctx.startActivity(Intent(pending.intent))
        } catch (e: Exception) {
            recordError(ctx, "could not reopen install confirmation: ${e.message}")
            markInstallResult(success = false)
            clearOpenAfterUpdate(ctx)
            ctx.getSystemService(NotificationManager::class.java).cancel(UPDATE_NOTICE_ID)
            runCatching { ctx.packageManager.packageInstaller.abandonSession(pending.sessionId) }
        }
    }

    /** Post only the system's confirmation Intent, not a custom confirmation or a synthetic tap. */
    internal fun notifyMcpConfirmation(ctx: Context, confirmIntent: Intent, sessionId: Int): Boolean {
        if (!mcpInstallEnabled(ctx) || !canNotifyOwner(ctx)) return false
        val pending = PendingIntent.getActivity(ctx, sessionId, confirmIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val dismiss = PendingIntent.getBroadcast(ctx, sessionId, Intent(ctx, UpdateInstallReceiver::class.java)
            .setAction(ACTION_DISMISS_UPDATE).putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val notification = Notification.Builder(ctx, UPDATE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            // Keep this distinct owner action out of Android auto-group summaries.
            .setGroup("owner-apk-confirmation")
            .setContentTitle("WKAppBot 업데이트하시겠습니까?")
            .setContentText("눌러서 Android 설치 확인을 여세요. 자동으로 설치되지 않습니다.")
            .setContentIntent(pending).setDeleteIntent(dismiss).setAutoCancel(true).build()
        ensureUpdateChannel(ctx).notify(UPDATE_NOTICE_ID, notification)
        rememberConfirmation(sessionId, confirmIntent)
        return true
    }

    /** Debug builds only -- a release build silently ignores this (see class doc). */
    fun setDebugBaseUrlOverride(ctx: Context, url: String?) {
        if (!DeviceChecks.isDebugBuild(ctx)) return
        prefs(ctx).edit().putString(KEY_DEBUG_BASE_URL, url).apply()
    }

    fun recordError(ctx: Context, message: String?) {
        prefs(ctx).edit().putString(KEY_LAST_ERROR, message).apply()
    }

    /** Public: the Settings screen's own update card needs this to decide the button's state. */
    fun installedVersionCode(ctx: Context): Long = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    } catch (_: Exception) {
        -1
    }

    /** Never includes anything beyond version/check-status info -- no token, no screen data. */
    fun statusJson(ctx: Context): JSONObject {
        val p = prefs(ctx)
        return JSONObject()
            .put("installedVersionCode", installedVersionCode(ctx))
            .put("installedVersionName", DeviceChecks.appVersionName(ctx))
            .put("latestVersionCode", if (p.contains(KEY_LATEST_VERSION_CODE)) p.getLong(KEY_LATEST_VERSION_CODE, -1) else JSONObject.NULL)
            .put("latestVersionName", p.getString(KEY_LATEST_VERSION_NAME, null) ?: JSONObject.NULL)
            .put("lastCheckAtEpochMs", if (p.contains(KEY_LAST_CHECK_MS)) p.getLong(KEY_LAST_CHECK_MS, 0) else JSONObject.NULL)
            .put("lastError", p.getString(KEY_LAST_ERROR, null) ?: JSONObject.NULL)
            .put("canInstallUnknownApps", DeviceChecks.canInstallUnknownApps(ctx))
            .put("latestSha256", p.getString(KEY_LATEST_SHA256, null) ?: JSONObject.NULL)
            .put("mcpInstallEnabled", mcpInstallEnabled(ctx))
            .put("installPhase", installPhase.name)
            .put("downloadPercent", downloadPercent).also { out ->
                if (DeviceChecks.isDebugBuild(ctx)) out.put("debugOwnInstallSessionCount",
                    runCatching { ctx.packageManager.packageInstaller.mySessions.size }.getOrNull() ?: JSONObject.NULL)
            }
    }

    /** Fire-and-forget: spawns a background thread. Safe to call from the main thread. */
    fun checkNow(ctx: Context, force: Boolean = false, automatic: Boolean = false) {
        launchCheck(ctx, force, metadataOnly = false, expected = null, automatic = automatic)
    }

    fun checkMetadata(ctx: Context): Boolean =
        launchCheck(ctx, force = false, metadataOnly = true, expected = null)

    /** Accept only one exact already-published newer AppBot build, with owner opt-in. */
    @Synchronized
    fun requestFromMcp(ctx: Context, versionCode: Long, sha256: String): String? {
        if (Distribution.PLAY) return "unsupported_in_play_build" // Google Play is the only update channel of the Play build
        if (!mcpInstallEnabled(ctx)) return "owner_opt_in_required"
        if (versionCode <= installedVersionCode(ctx) || !sha256.matches(Regex("[0-9a-f]{64}")))
            return "exact_newer_build_and_sha256_required"
        if (!DeviceChecks.canInstallUnknownApps(ctx)) return "owner_install_permission_required"
        if (!canNotifyOwner(ctx)) return "owner_notifications_required"
        val now = SystemClock.elapsedRealtime()
        if (lastMcpRequestMs?.let { now - it < 60_000 } == true) return "request_throttled"
        val offered = pendingConfirmation?.versionCode ?: 0
        if (!supersedePending(ctx, versionCode) && installPhase == InstallPhase.AWAITING_CONFIRMATION &&
            AutomaticUpdatePolicy.waitsForView(offered, versionCode, prefs(ctx).getLong(KEY_LATEST_VERSION_CODE, -1))) {
            launchCheck(ctx, false, true, null) // read the view again; not counted against the request throttle
            return "published_build_not_visible_yet_retry"
        }
        if (!launchCheck(ctx, false, false, Expected(versionCode, sha256))) return "update_already_in_progress"
        lastMcpRequestMs = now
        return null
    }

    @Synchronized
    private fun launchCheck(ctx: Context, force: Boolean, metadataOnly: Boolean, expected: Expected?, automatic: Boolean = false): Boolean {
        if (Distribution.PLAY) return false
        if (metadataOnly && !canCheckMetadata()) return false
        if (!metadataOnly && !canEnterPreparation()) { if (automatic && explicitPermissionPending) UpdateCheckWorker.retryWhenIdle(ctx); return false }
        val attempt = attempts.claim() ?: run { if (automatic) UpdateCheckWorker.retryWhenIdle(ctx); return false }
        val appCtx = ctx.applicationContext
        try { thread(name = "appbot-update-check") {
            try {
                if (metadataOnly && installPhase == InstallPhase.AWAITING_CONFIRMATION) refreshMetadata(appCtx)
                else if (enterPreparation()) {
                    if (performCheckLocked(appCtx, force, metadataOnly, expected, automatic)) UpdateCheckWorker.retryWhenIdle(appCtx)
                } else if (automatic && explicitPermissionPending) UpdateCheckWorker.retryWhenIdle(appCtx)
            } finally { attempts.release(attempt) }
        } } catch (e: Exception) { attempts.release(attempt); throw e }
        return true
    }

    /**
     * Settings screen's "새 버전 설치" button: the exact same check/download/verify/install
     * pipeline as [checkNow], except that a missing "install unknown apps" permission opens that
     * system settings screen immediately instead of just recording an error and stopping --
     * MainActivity's own onResume calls this again automatically once the owner grants it and
     * comes back, so the flow actually resumes rather than silently staying stuck at CHECKING.
     */
    @Synchronized fun installNow(ctx: Context) {
        if (Distribution.PLAY || attempts.busy()) return
        if (installPhase == InstallPhase.AWAITING_CONFIRMATION &&
            !supersedePending(ctx, prefs(ctx).getLong(KEY_LATEST_VERSION_CODE, -1))) {
            reopenConfirmation(ctx)
            return
        }
        if (!DeviceChecks.canInstallUnknownApps(ctx)) {
            explicitPermissionPending = true
            installPhase = InstallPhase.AWAITING_PERMISSION
            return
        }
        explicitPermissionPending = false
        checkNow(ctx, force = true)
    }

    @Synchronized fun consumeExplicitPermissionReturn(ctx: Context): Boolean {
        if (!explicitPermissionPending) return false
        explicitPermissionPending = false
        return DeviceChecks.canInstallUnknownApps(ctx)
    }

    /** A successful same-package replacement can consume this once, without persisting a launch loop. */
    fun consumeOpenAfterUpdate(ctx: Context): Boolean {
        val p = prefs(ctx)
        val requested = p.getBoolean(KEY_OPEN_AFTER_UPDATE, false)
        if (requested) p.edit().remove(KEY_OPEN_AFTER_UPDATE).commit()
        return requested
    }

    fun clearOpenAfterUpdate(ctx: Context) {
        prefs(ctx).edit().remove(KEY_OPEN_AFTER_UPDATE).commit()
    }

    /** [UpdateInstallReceiver]'s own callback once the system reports the install's real outcome. */
    fun markInstallResult(success: Boolean) {
        pendingConfirmation = null
        installPhase = if (success) InstallPhase.DONE else InstallPhase.ERROR
    }

    /** Synchronous -- call off the main thread (WorkManager's Worker already runs off it). */
    @Synchronized private fun canEnterPreparation() = AutomaticUpdatePolicy.canEnter(
        installPhase == InstallPhase.VERIFYING, installPhase == InstallPhase.AWAITING_CONFIRMATION, explicitPermissionPending)

    @Synchronized private fun canCheckMetadata() = AutomaticUpdatePolicy.canCheckMetadata(
        installPhase == InstallPhase.VERIFYING, explicitPermissionPending)

    @Synchronized private fun enterPreparation(): Boolean {
        if (!canEnterPreparation()) return false
        installPhase = InstallPhase.CHECKING
        return true
    }

    /** true means automatic preparation was deferred, not a successful installation. */
    fun performCheck(ctx: Context): Boolean {
        if (Distribution.PLAY) return false
        if (!canEnterPreparation()) return explicitPermissionPending
        val attempt = attempts.claim() ?: return true
        try {
            if (!enterPreparation()) return explicitPermissionPending
            return performCheckLocked(ctx, false, metadataOnly = false, expected = null, automatic = true)
        } finally { attempts.release(attempt) }
    }

    private class DeferredAutomaticUpdate : RuntimeException()
    private fun requireIdleForAutomatic(automatic: Boolean) {
        if (!automatic) return
        val setup = DictationAutoStartup.setup
        if (AutomaticUpdatePolicy.defer(true, McpServer.instance?.dictationCanaryPhase,
                setup == DictationAutoStartup.Setup.MODELS || setup == DictationAutoStartup.Setup.CONNECTION))
            throw DeferredAutomaticUpdate()
    }

    private fun debugOverride(ctx: Context): String? =
        if (DeviceChecks.isDebugBuild(ctx)) prefs(ctx).getString(KEY_DEBUG_BASE_URL, null) else null

    /** The check beside an open confirmation: new metadata only, the install phase stays what it is. */
    private fun refreshMetadata(ctx: Context) {
        try { fetchMetadata(ctx) } catch (e: Exception) { recordError(ctx, e.message ?: e.toString()) }
    }

    /** Reads the published build and stores it for the status. */
    private fun fetchMetadata(ctx: Context): JSONObject {
        val p = prefs(ctx)
        p.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
        val debugOverride = debugOverride(ctx)
        // The debug override points straight at a version.json-shaped response, skipping the
        // real GitHub "latest release" asset-list hop entirely -- that hop is plain JSON
        // parsing, not Android-specific; what the emulator leg needs to prove is the
        // Android-side mechanics below (compare, download, verify, install-trigger).
        val versionJson = if (debugOverride != null) {
            httpGetJson(debugOverride)
        } else {
            val assetName = if (DeviceChecks.isDebugBuild(ctx)) DEBUG_VERSION_ASSET_NAME
                            else RELEASE_VERSION_ASSET_NAME
            val releaseJson = httpGetJson(RELEASES_API)
            val assets = releaseJson.optJSONArray("assets") ?: throw Exception("latest release has no assets")
            var assetUrl: String? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name") == assetName) {
                    assetUrl = a.optString("browser_download_url")
                    break
                }
            }
            check(assetUrl == DOWNLOAD_ROOT + assetName) { "unexpected_release_metadata_asset" }
            httpGetJson(requireNotNull(assetUrl))
        }
        val latestCode = versionJson.getLong("versionCode")
        val latestName = versionJson.optString("versionName")
        p.edit()
            .putLong(KEY_LATEST_VERSION_CODE, latestCode)
            .putString(KEY_LATEST_VERSION_NAME, latestName)
            .putString(KEY_LATEST_SHA256, versionJson.optString("sha256").takeIf { it.matches(Regex("[a-f0-9]{64}")) })
            .putString(KEY_LAST_ERROR, null)
            .apply()
        return versionJson
    }

    private fun performCheckLocked(ctx: Context, force: Boolean, metadataOnly: Boolean, expected: Expected?, automatic: Boolean): Boolean {
        if (installPhase in setOf(InstallPhase.VERIFYING, InstallPhase.AWAITING_CONFIRMATION)) return false
        val p = prefs(ctx)
        try {
            val debugOverride = debugOverride(ctx)
            var versionJson = fetchMetadata(ctx)
            var latestCode = versionJson.getLong("versionCode")
            // where this build's files are read from; the numbered release when the rolling one is behind an exact request
            var root = DOWNLOAD_ROOT
            if (expected != null && debugOverride == null && AutomaticUpdatePolicy.isBehind(latestCode, expected.versionCode)) {
                root = "$NUMBERED_ROOT${expected.versionCode}/"
                val asset = if (DeviceChecks.isDebugBuild(ctx)) DEBUG_VERSION_ASSET_NAME else RELEASE_VERSION_ASSET_NAME
                versionJson = try { httpGetJson(root + asset) }
                    catch (_: Exception) { throw Exception("published_build_not_visible_yet_retry") }
                latestCode = versionJson.getLong("versionCode")
            }
            if (metadataOnly) {
                installPhase = InstallPhase.IDLE
                return false
            }
            if (expected != null) {
                if (!mcpInstallEnabled(ctx)) throw Exception("owner_opt_in_required")
                if (latestCode != expected.versionCode || versionJson.optString("sha256") != expected.sha256 ||
                    latestCode <= installedVersionCode(ctx)) throw Exception("published_build_changed")
            }
            if (automatic && latestCode <= installedVersionCode(ctx)) AutoUpdateStage.discard(ctx)
            if (latestCode > installedVersionCode(ctx) || (force && latestCode == installedVersionCode(ctx))) {
                val asset = if (DeviceChecks.isDebugBuild(ctx)) "appbot-debug.apk" else "appbot-release.apk"
                // the metadata names the rolling address; a build read from its numbered release is downloaded from there
                val url = if (root == DOWNLOAD_ROOT) versionJson.getString("url") else root + asset
                val digest = versionJson.getString("sha256")
                check(AutomaticUpdatePolicy.exactCandidate(installedVersionCode(ctx), latestCode, digest, url,
                    root + asset, debugOverride != null, force)) { "unexpected_release_candidate" }
                if (automatic) {
                    requireIdleForAutomatic(true)
                    // Never compete with an existing owner PackageInstaller session after process death.
                    if (ctx.packageManager.packageInstaller.mySessions.isNotEmpty()) {
                        installPhase = InstallPhase.IDLE
                        return false
                    }
                    if (!canNotifyOwner(ctx)) throw Exception("owner_notifications_required")
                    val cached = AutoUpdateStage.cached(ctx, latestCode, digest)
                    if (cached != null) {
                        try { verifyCandidate(ctx, cached, latestCode, digest, false, true) }
                        catch (e: DeferredAutomaticUpdate) { throw e }
                        catch (e: Exception) { AutoUpdateStage.discard(ctx); throw e }
                    } else {
                        val downloaded = downloadCandidate(ctx, url, latestCode, digest, false, true)
                        try {
                            requireIdleForAutomatic(true)
                            AutoUpdateStage.store(ctx, downloaded, latestCode, digest)
                        } finally { downloaded.delete() }
                    }
                    requireIdleForAutomatic(true)
                    AutoUpdateStage.notifyPrepared(ctx, latestCode, digest)
                    installPhase = InstallPhase.IDLE
                } else downloadAndInstall(ctx, url, latestCode, digest, force, expected, debugOverride != null && expected == null)
            } else {
                if (force) throw Exception("Refusing to install an older version")
                installPhase = InstallPhase.IDLE
            }
        } catch (_: DeferredAutomaticUpdate) {
            recordError(ctx, "update_deferred_dictation_busy")
            installPhase = InstallPhase.IDLE
            return true
        } catch (e: Exception) {
            recordError(ctx, e.message ?: e.toString())
            installPhase = InstallPhase.ERROR
        }
        return false
    }

    private fun httpGetJson(url: String): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "appbot-android-update-check")
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        if (code !in 200..299) throw Exception("GET $url -> HTTP $code")
        return JSONObject(body)
    }

    private fun downloadAndInstall(ctx: Context, url: String, published: Long, digest: String,
                                   force: Boolean, expected: Expected?, debugLegacyReinstall: Boolean) {
        if (!DeviceChecks.canInstallUnknownApps(ctx)) {
            recordError(ctx, "update available but install unknown apps is not granted for WKAppBot")
            installPhase = InstallPhase.IDLE
            return
        }
        val cached = AutoUpdateStage.cached(ctx, published, digest)
        val file = cached ?: downloadCandidate(ctx, url, published, digest, force, false,
            strictVersion = !debugLegacyReinstall)
        try {
            if (cached != null) verifyCandidate(ctx, file, published, digest, force, false)
            if (expected != null && (!mcpInstallEnabled(ctx) || !canNotifyOwner(ctx)))
                throw Exception("owner_update_controls_unavailable")
            AutoUpdateStage.cancelNotice(ctx)
            installApk(ctx, file, published, fromMcp = expected != null)
        } finally {
            if (cached != null) AutoUpdateStage.discard(ctx) else file.delete()
        }
    }

    private fun downloadCandidate(ctx: Context, url: String, published: Long, digest: String,
                                  force: Boolean, automatic: Boolean, strictVersion: Boolean = true): File {
        requireIdleForAutomatic(automatic)
        installPhase = InstallPhase.DOWNLOADING
        downloadPercent = 0
        val file = File(ctx.cacheDir, "appbot-update.apk")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }
        var complete = false
        try {
            val totalBytes = conn.contentLengthLong
            var downloadedBytes = 0L
            conn.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buf = ByteArray(8192)
                    var n: Int
                    while (input.read(buf).also { n = it } >= 0) {
                        requireIdleForAutomatic(automatic)
                        output.write(buf, 0, n)
                        downloadedBytes += n
                        if (totalBytes > 0) downloadPercent = ((downloadedBytes * 100) / totalBytes).toInt()
                    }
                }
            }
            verifyCandidate(ctx, file, published, digest, force, automatic, strictVersion)
            complete = true
            return file
        } finally {
            conn.disconnect()
            if (!complete) file.delete()
        }
    }

    private fun verifyCandidate(ctx: Context, file: File, published: Long, digest: String,
                                force: Boolean, automatic: Boolean, strictVersion: Boolean = true) {
        requireIdleForAutomatic(automatic)
        installPhase = InstallPhase.VERIFYING
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            var n: Int
            while (input.read(buf).also { n = it } >= 0) {
                requireIdleForAutomatic(automatic)
                md.update(buf, 0, n)
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        check(actual == digest) { "update APK sha256 mismatch" }
        val archive = ctx.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            ?: throw Exception("Downloaded file is not a valid APK")
        check(archive.packageName == ctx.packageName) { "Update package differs from installed app" }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            archive.longVersionCode else archive.versionCode.toLong()
        // The existing explicit debug fixture reuses its installed APK with fake
        // higher metadata to test the real reinstall confirmation. No production,
        // MCP, automatic or cached route may use that fixture allowance.
        check(if (strictVersion) AutomaticUpdatePolicy.archiveMatches(installedVersionCode(ctx), published, archiveCode, force)
            else DeviceChecks.isDebugBuild(ctx) && !automatic && archiveCode >= installedVersionCode(ctx)) {
            "Update APK version differs from published build"
        }
        checkSameSigner(ctx, file)
    }

    @Suppress("DEPRECATION")
    private fun checkSameSigner(ctx: Context, file: File) {
        val pm = ctx.packageManager
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val flag = if (modern) android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                   else android.content.pm.PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(ctx.packageName, flag)
        val candidate = pm.getPackageArchiveInfo(file.absolutePath, flag)
            ?: throw Exception("Unable to read update APK signing certificate")
        val currentSigner = if (modern) installed.signingInfo?.apkContentsSigners else installed.signatures
        val newSigner = if (modern) candidate.signingInfo?.apkContentsSigners else candidate.signatures
        if (currentSigner.isNullOrEmpty() || newSigner.isNullOrEmpty() || currentSigner.toSet() != newSigner.toSet()) {
            file.delete()
            throw Exception("Update APK signer differs from installed app")
        }
    }

    private fun installApk(ctx: Context, file: File, versionCode: Long, fromMcp: Boolean) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            .apply {
                // Identity must match the currently installed package. A second
                // app cannot be installed as a substitute during auto-update.
                setAppPackageName(ctx.packageName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
            }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            file.inputStream().use { input ->
                session.openWrite("appbot-update", 0, file.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val pi = PendingIntent.getBroadcast(
                ctx, sessionId, Intent(ctx, UpdateInstallReceiver::class.java).putExtra(EXTRA_MCP_UPDATE, fromMcp),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            // Stay busy until PackageInstaller supplies the actual confirmation Intent.
            // Only an owner-approved in-app install may request opening the UI afterwards.
            // This survives the process being killed by PackageManager.
            check(prefs(ctx).edit().putBoolean(KEY_OPEN_AFTER_UPDATE, true).commit())
            // Tell the subscribed AIs before PackageManager replaces (and kills) this process; best effort, bounded to 1.5 s.
            AiLifecycleHost.stopping(ctx, "update")
            try {
                committedVersion = versionCode
                session.commit(pi.intentSender)
            } catch (e: Exception) {
                clearOpenAfterUpdate(ctx)
                throw e
            }
        }
    }
}
