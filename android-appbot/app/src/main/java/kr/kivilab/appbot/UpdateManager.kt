package kr.kivilab.appbot

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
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
    private const val KEY_DEBUG_BASE_URL = "debugBaseUrlOverride"

    private const val RELEASES_API = "https://api.github.com/repos/kiexpert/wkappbot-sdk/releases/tags/android-appbot-v0.1.0-debug"
    private const val RELEASE_VERSION_ASSET_NAME = "appbot-version.json"
    private const val DEBUG_VERSION_ASSET_NAME = "appbot-debug-version.json"

    @Volatile
    private var checking = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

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
            .put("installPhase", installPhase.name)
            .put("downloadPercent", downloadPercent)
    }

    /** Fire-and-forget: spawns a background thread. Safe to call from the main thread. */
    fun checkNow(ctx: Context, force: Boolean = false) {
        if (Distribution.PLAY) return // Google Play is the only update channel of the Play build
        if (checking) return
        checking = true
        installPhase = InstallPhase.CHECKING
        val appCtx = ctx.applicationContext
        thread(name = "appbot-update-check") {
            try {
                performCheck(appCtx, force)
            } finally {
                checking = false
            }
        }
    }

    /**
     * Settings screen's "새 버전 설치" button: the exact same check/download/verify/install
     * pipeline as [checkNow], except that a missing "install unknown apps" permission opens that
     * system settings screen immediately instead of just recording an error and stopping --
     * MainActivity's own onResume calls this again automatically once the owner grants it and
     * comes back, so the flow actually resumes rather than silently staying stuck at CHECKING.
     */
    fun installNow(ctx: Context) {
        if (Distribution.PLAY) return
        if (!DeviceChecks.canInstallUnknownApps(ctx)) {
            installPhase = InstallPhase.AWAITING_PERMISSION
            return
        }
        checkNow(ctx, force = true)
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
        installPhase = if (success) InstallPhase.DONE else InstallPhase.ERROR
    }

    /** Synchronous -- call off the main thread (WorkManager's Worker already runs off it). */
    fun performCheck(ctx: Context, force: Boolean = false) {
        val p = prefs(ctx)
        p.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
        try {
            val debugOverride = if (DeviceChecks.isDebugBuild(ctx)) p.getString(KEY_DEBUG_BASE_URL, null) else null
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
                httpGetJson(assetUrl ?: throw Exception("no $assetName asset on the latest release"))
            }
            val latestCode = versionJson.getLong("versionCode")
            val latestName = versionJson.optString("versionName")
            p.edit()
                .putLong(KEY_LATEST_VERSION_CODE, latestCode)
                .putString(KEY_LATEST_VERSION_NAME, latestName)
                .putString(KEY_LAST_ERROR, null)
                .apply()
            if (latestCode > installedVersionCode(ctx) || (force && latestCode == installedVersionCode(ctx))) {
                downloadAndInstall(ctx, versionJson.getString("url"), versionJson.getString("sha256"))
            } else {
                if (force) throw Exception("Refusing to install an older version")
                installPhase = InstallPhase.IDLE
            }
        } catch (e: Exception) {
            recordError(ctx, e.message ?: e.toString())
            installPhase = InstallPhase.ERROR
        }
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

    private fun downloadAndInstall(ctx: Context, apkUrl: String, expectedSha256: String) {
        if (!DeviceChecks.canInstallUnknownApps(ctx)) {
            recordError(ctx, "update available but \"install unknown apps\" is not granted for WKAppBot")
            installPhase = InstallPhase.AWAITING_PERMISSION
            return
        }
        installPhase = InstallPhase.DOWNLOADING
        downloadPercent = 0
        val file = File(ctx.cacheDir, "appbot-update.apk")
        val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }
        val totalBytes = conn.contentLengthLong
        var downloadedBytes = 0L
        conn.inputStream.use { input ->
            file.outputStream().use { output ->
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } >= 0) {
                    output.write(buf, 0, n)
                    downloadedBytes += n
                    if (totalBytes > 0) downloadPercent = ((downloadedBytes * 100) / totalBytes).toInt()
                }
            }
        }

        installPhase = InstallPhase.VERIFYING
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            var n: Int
            while (input.read(buf).also { n = it } >= 0) digest.update(buf, 0, n)
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            file.delete()
            recordError(ctx, "sha256 mismatch: expected $expectedSha256, got $actual -- refusing to install")
            installPhase = InstallPhase.ERROR
            return
        }
        // PackageInstaller can reject an incompatible package only after a large
        // download and owner approval. Reject it before asking the owner instead.
        // This also prevents a debug build downloading the release package and
        // losing its existing package identity, settings and accessibility grants.
        val archive = ctx.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            ?: throw Exception("Downloaded file is not a valid APK")
        if (archive.packageName != ctx.packageName) {
            file.delete()
            throw Exception("Update package differs from installed app: refusing uninstall/reinstall")
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            archive.longVersionCode else archive.versionCode.toLong()
        if (archiveCode < installedVersionCode(ctx)) {
            file.delete()
            throw Exception("Update APK would downgrade the installed app")
        }
        installApk(ctx, file)
    }

    private fun installApk(ctx: Context, file: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            .apply {
                // Identity must match the currently installed package. A second
                // app cannot be installed as a substitute during auto-update.
                setAppPackageName(ctx.packageName)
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
                ctx, sessionId, Intent(ctx, UpdateInstallReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            installPhase = InstallPhase.AWAITING_CONFIRMATION
            // Only an owner-approved in-app install may request opening the UI afterwards.
            // This survives the process being killed by PackageManager.
            check(prefs(ctx).edit().putBoolean(KEY_OPEN_AFTER_UPDATE, true).commit())
            try {
                session.commit(pi.intentSender)
            } catch (e: Exception) {
                clearOpenAfterUpdate(ctx)
                throw e
            }
        }
    }
}
