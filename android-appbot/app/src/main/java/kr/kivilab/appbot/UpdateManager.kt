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
 * this never silently installs anything. Runs on app open (MainActivity.onCreate) and once a day
 * via WorkManager (UpdateCheckWorker). Never touches the Play Store.
 *
 * Debug builds only: [setDebugBaseUrlOverride] lets CI point this at a local test server instead
 * of the real GitHub API, so the emulator leg can prove the download/verify/install-trigger path
 * without depending on a real release existing. A release build ignores it entirely -- no other
 * app could use it to redirect a real device's update checks, since DeviceChecks.isDebugBuild
 * reads AGP's own manifest flag, not anything this override itself could influence.
 */
object UpdateManager {

    private const val PREFS = "appbot_update"
    private const val KEY_LAST_CHECK_MS = "lastCheckMs"
    private const val KEY_LATEST_VERSION_CODE = "latestVersionCode"
    private const val KEY_LATEST_VERSION_NAME = "latestVersionName"
    private const val KEY_LAST_ERROR = "lastError"
    private const val KEY_DEBUG_BASE_URL = "debugBaseUrlOverride"

    private const val RELEASES_API = "https://api.github.com/repos/kiexpert/wkappbot-sdk/releases/latest"
    private const val VERSION_ASSET_NAME = "appbot-version.json"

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

    private fun installedVersionCode(ctx: Context): Long = try {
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
    }

    /** Fire-and-forget: spawns a background thread. Safe to call from the main thread. */
    fun checkNow(ctx: Context) {
        if (checking) return
        checking = true
        val appCtx = ctx.applicationContext
        thread(name = "appbot-update-check") {
            try {
                performCheck(appCtx)
            } finally {
                checking = false
            }
        }
    }

    /** Synchronous -- call off the main thread (WorkManager's Worker already runs off it). */
    fun performCheck(ctx: Context) {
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
                val releaseJson = httpGetJson(RELEASES_API)
                val assets = releaseJson.optJSONArray("assets") ?: throw Exception("latest release has no assets")
                var assetUrl: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name") == VERSION_ASSET_NAME) {
                        assetUrl = a.optString("browser_download_url")
                        break
                    }
                }
                httpGetJson(assetUrl ?: throw Exception("no $VERSION_ASSET_NAME asset on the latest release"))
            }
            val latestCode = versionJson.getLong("versionCode")
            val latestName = versionJson.optString("versionName")
            p.edit()
                .putLong(KEY_LATEST_VERSION_CODE, latestCode)
                .putString(KEY_LATEST_VERSION_NAME, latestName)
                .putString(KEY_LAST_ERROR, null)
                .apply()
            if (latestCode > installedVersionCode(ctx)) {
                downloadAndInstall(ctx, versionJson.getString("url"), versionJson.getString("sha256"))
            }
        } catch (e: Exception) {
            recordError(ctx, e.message ?: e.toString())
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
            return
        }
        val file = File(ctx.cacheDir, "appbot-update.apk")
        (URL(apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }.inputStream.use { input -> file.outputStream().use { output -> input.copyTo(output) } }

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
            return
        }
        installApk(ctx, file)
    }

    private fun installApk(ctx: Context, file: File) {
        val installer = ctx.packageManager.packageInstaller
        val sessionId = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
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
            session.commit(pi.intentSender)
        }
    }
}
