package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * The loaded JS core, its updates and its status. The Kotlin side owns only the host API (HostApi.kt); the tool registry and
 * every tool's logic live in the core, which is replaced by a signed update with no APK reinstall. An update is checked, never
 * trusted: unsigned, altered, too new for this host or failing its own selftest, it is refused and the running core stays.
 */
object CoreHost {
    /** Where a release app looks for a core update (manifest.json and core-VERSION.js beside it, signed and published by the build on the rolling release tag); a debug build may override it per call. */
    const val DEFAULT_UPDATE_URL = "https://github.com/kiexpert/wkappbot-sdk/releases/download/android-appbot-v0.1.0-debug"

    @Volatile
    private var active: CoreRuntime? = null

    @Volatile
    private var lastCheck: JSONObject = JSONObject().put("outcome", "never")

    private val loadLock = Any()
    private val checkLock = Any()

    /** The active runtime; on first use prefer the newest usable core. */
    private fun runtime(ctx: Context): CoreRuntime? {
        val now = active
        if (now != null) return now
        return synchronized(loadLock) { active ?: loadFirst(ctx) }
    }

    private fun loadFirst(ctx: Context): CoreRuntime? {
        val rt = firstUsableCore(CoreStore.installed(ctx), CoreStore.bundled(ctx), { it.version }) { bundle ->
            if (bundle.minHostApi > HOST_API_VERSION) null
            else CoreRuntime(bundle, HostApi(ctx.applicationContext)).let { candidate ->
                if (candidate.load() == "") candidate
                else { candidate.retire(); null }
            }
        }
        active = rt
        return rt
    }

    // Emulator proof installs this private sentinel before first launch. It cannot affect a signed release.
    internal fun automaticCheckEnabled(ctx: Context): Boolean =
        !Distribution.PLAY && !(DeviceChecks.isDebugBuild(ctx) &&
            java.io.File(ctx.filesDir, "qa-offline-core-start").isFile)

    /** Non-blocking: the manifest/script fetch and signature check in [checkNow] are network I/O,
     *  never call that directly from the main thread. Used by the on-start and 6h periodic auto-check. */
    fun checkNowAsync(ctx: Context) {
        if (!automaticCheckEnabled(ctx)) return
        val appCtx = ctx.applicationContext
        thread(name = "appbot-core-check") { checkNow(appCtx, null, null) }
    }

    fun toolsListJson(ctx: Context): String? = runtime(ctx)?.toolsList()

    fun callTool(ctx: Context, name: String, argsJson: String): String? = runtime(ctx)?.callTool(name, argsJson)

    /** The active core's harness verdict JSON and that core's version, or null when no core decides. */
    fun harness(ctx: Context, inputJson: String): Pair<String, String>? {
        val rt = runtime(ctx) ?: return null
        return rt.harness(inputJson)?.let { it to rt.bundle.version }
    }

    /** The active core's pre-call harness gate over the caller session [scope]: its JSON answer, or null when no core (or an older core without core.review) can judge. */
    fun review(ctx: Context, inputJson: String, scope: TrailScope?): String? = runtime(ctx)?.review(inputJson, scope)


    /** The active core's output budget stage: its JSON answer, or null when no core (or an older core) has one. */
    fun budget(ctx: Context, inputJson: String): String? = runtime(ctx)?.budget(inputJson)

    fun status(ctx: Context): JSONObject {
        val b = runtime(ctx)?.bundle
        return JSONObject()
            .put("hostApi", HOST_API_VERSION)
            .put("coreVersion", b?.version ?: JSONObject.NULL)
            .put("coreOrigin", b?.origin ?: JSONObject.NULL)
            .put("minHostApi", b?.minHostApi ?: JSONObject.NULL)
            .put("lastCheck", lastCheck)
            .put("distribution", if (Distribution.PLAY) "play" else "direct")
            .put("license", License.status(ctx))
    }

    private fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 15000
        try {
            if (c.responseCode != 200) throw IOException("HTTP " + c.responseCode + " for " + url)
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun result(outcome: String, version: String?, reason: String): JSONObject {
        val r = JSONObject().put("outcome", outcome).put("version", version ?: JSONObject.NULL).put("reason", reason)
        lastCheck = r
        return r
    }

    /**
     * Check now: fetch the manifest, then switch to the new core atomically or refuse it with the reason.
     * Only a debug build honours the url and trustKey arguments (a CI emulator test signs its own cores); a release app
     * always checks DEFAULT_UPDATE_URL and trusts only the release key shipped in the APK.
     */
    fun checkNow(ctx: Context, urlArg: String?, trustKey: String?): JSONObject {
        return synchronized(checkLock) { checkLocked(ctx, urlArg, trustKey) }
    }

    private fun checkLocked(ctx: Context, urlArg: String?, trustKey: String?): JSONObject {
        if (Distribution.PLAY) return result("disabled", null, Distribution.OTA_OFF_REASON)
        val debug = DeviceChecks.isDebugBuild(ctx)
        if (debug && trustKey != null) {
            val bad = CoreStore.trustForSession(trustKey)
            if (bad != "") return result("refused", null, bad)
        }
        val base = (if (debug && urlArg != null) urlArg else DEFAULT_UPDATE_URL).trimEnd('/')
        val current = runtime(ctx)?.bundle?.version ?: "0"
        try {
            val manifestText = get("$base/manifest.json").toString(Charsets.UTF_8)
            val m = JSONObject(manifestText)
            val ver = m.optString("version")
            val minApi = m.optInt("minHostApi", 1)
            if (!isNewerCoreVersion(ver, current)) return result("uptodate", ver, "running core $current is not older than $ver")
            if (minApi > HOST_API_VERSION) {
                return result("skipped", ver, "needs host API $minApi, this APK has $HOST_API_VERSION: update the APK")
            }
            if (!m.has("sha256") || !m.has("signature")) {
                // The channel names a version but publishes no signed bundle (core-$ver.js is a 404): nothing to install, not a failure.
                return result("uptodate", ver, "channel lists $ver but publishes no signed bundle yet; keeping core $current")
            }
            val js = get("$base/core-$ver.js")
            val why = CoreStore.verify(m, js, CoreStore.trustedKeys(ctx))
            if (why != "") return result("refused", ver, why)
            val bundle = CoreBundle(ver, minApi, js.toString(Charsets.UTF_8), "installed", manifestText)
            val rt = CoreRuntime(bundle, HostApi(ctx.applicationContext))
            val loadErr = rt.load()
            if (loadErr != "") {
                rt.retire()
                return result("refused", ver, loadErr)
            }
            val saved = CoreStore.persist(ctx, bundle)
            if (saved != "") {
                rt.retire()
                return result("refused", ver, saved)
            }
            val old = active
            active = rt
            old?.retire()
            return result("switched", ver, "now running core $ver")
        } catch (e: Exception) {
            return result("error", null, "check failed: " + e.message)
        }
    }
}
