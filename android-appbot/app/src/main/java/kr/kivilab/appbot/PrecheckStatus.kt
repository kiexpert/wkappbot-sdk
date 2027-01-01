package kr.kivilab.appbot

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The precheck block of core_status: process facts, bundled runtime files, child-process counts, permission state,
 * mailbox counts (recipients, live receive leases, whether any wake target is set, queued messages), the skills-lock
 * list version, the Owner Git login state word and the display/focus summary.
 *
 * Reporting, with two mailbox side effects: nothing here grants a permission, opens a prompt, starts a process, sends
 * a message, reads message text or switches the screen. But [read] is not read-only: it first refreshes the registered
 * recipient list from the pairings (AiNotificationTools.syncRegistered), and the queued count purges expired mailbox
 * entries and stale subscription seats (AiMailbox.queuedCount). Secret values (tokens, session ids, cookies, passwords,
 * keys, message or notification text, wake targets, recipient ids or names) never enter this block: mail fields are
 * counts and one boolean.
 */
internal object PrecheckStatus {
    /** Fixed files looked for in the APK native library folder: JSON field -> file name. */
    private val NATIVE_FILES = linkedMapOf(
        "libwkcli" to "libwkcli.so",
        "libwkhippo" to "libwkhippo.so",
        "libwksh" to "libwksh.so",
        "libwkpython" to "libwkpython.so",
        "libwknode_run" to "libwknode_run.so",
        "libwkt_gh" to "libwkt_gh.so",
    )
    /** The same lookup folders and extensions as `exec <name>` (ExecTool): $HOME/bin, then $HOME/.local/bin. */
    private val HOME_BIN_FOLDERS = listOf("bin", ".local/bin")
    private val HOME_BIN_EXTS = listOf("wasm", "js", "mjs")
    private const val MAX_TEXT = 120

    fun homeProgramAvailable(home: File, name: String): Boolean =
        HOME_BIN_FOLDERS.any { dir -> HOME_BIN_EXTS.any { ext -> File(File(home, dir), "$name.$ext").isFile } }

    fun processJson(pid: Int, processName: String, versionName: String, versionCode: Long, play: Boolean,
                    abis: List<String>, heapMaxBytes: Long, heapTotalBytes: Long, heapFreeBytes: Long,
                    availMemBytes: Long, totalMemBytes: Long, lowMemory: Boolean,
                    startedElapsedRealtimeMs: Long, uptimeMs: Long, startedAtEpochMs: Long): JSONObject =
        JSONObject()
            .put("pid", pid)
            .put("processName", processName.take(MAX_TEXT))
            .put("versionName", versionName.take(MAX_TEXT))
            .put("versionCode", versionCode)
            .put("play", play)
            .put("abis", JSONArray(abis.take(16)))
            .put("memory", JSONObject()
                .put("heapMaxBytes", heapMaxBytes)
                .put("heapTotalBytes", heapTotalBytes)
                .put("heapFreeBytes", heapFreeBytes)
                .put("availMemBytes", availMemBytes)
                .put("totalMemBytes", totalMemBytes)
                .put("lowMemory", lowMemory))
            .put("startedElapsedRealtimeMs", startedElapsedRealtimeMs)
            .put("uptimeMs", uptimeMs)
            .put("startedAtEpochMs", startedAtEpochMs)

    fun runtimeFilesJson(nativeDir: File, home: File, runtimesInstalled: Boolean, bundledTools: Set<String>): JSONObject {
        val o = JSONObject()
        for ((key, file) in NATIVE_FILES) o.put(key, File(nativeDir, file).isFile)
        o.put("wkhush", homeProgramAvailable(home, "wkhush"))
        o.put("python3", runtimesInstalled && File(nativeDir, "libwkpython.so").isFile)
        o.put("node", runtimesInstalled && File(nativeDir, "libwknode_run.so").isFile)
        o.put("gh", "gh" in bundledTools)
        return o
    }

    fun childrenJson(waitingRuntimes: Int, backgroundTasks: Int, procPrograms: Int): JSONObject {
        val waiting = waitingRuntimes.coerceAtLeast(0)
        val tasks = backgroundTasks.coerceAtLeast(0)
        val programs = procPrograms.coerceAtLeast(0)
        return JSONObject()
            .put("waitingRuntimes", waiting)
            .put("backgroundTasks", tasks)
            .put("procPrograms", programs)
            .put("total", waiting + tasks + programs)
    }

    fun permissionsJson(accessibilityEnabled: Boolean, accessibilityBound: Boolean, canDrawOverlays: Boolean,
                        notificationPermissionGranted: Boolean, shizukuInstalled: Boolean,
                        batteryOptimizationExempt: Boolean): JSONObject = JSONObject()
        .put("accessibilityServiceEnabled", accessibilityEnabled)
        .put("accessibilityServiceBound", accessibilityBound)
        .put("canDrawOverlays", canDrawOverlays)
        .put("notificationPermissionGranted", notificationPermissionGranted)
        .put("shizukuInstalled", shizukuInstalled)
        .put("batteryOptimizationExempt", batteryOptimizationExempt)

    fun mailJson(recipients: Int, activeLeases: Int, wakeTargetSet: Boolean, queued: Int): JSONObject = JSONObject()
        .put("recipients", recipients.coerceAtLeast(0))
        .put("activeLeases", activeLeases.coerceAtLeast(0))
        .put("wakeTargetSet", wakeTargetSet)
        .put("queued", queued.coerceAtLeast(0))

    fun skillsLockJson(listVersion: String?, listRequired: Boolean): JSONObject = JSONObject()
        .put("listVersion", listVersion ?: JSONObject.NULL)
        .put("listRequired", listRequired)

    fun ownerGitJson(loginState: String): JSONObject = JSONObject().put("loginState", loginState)

    /** The post-subscribe display block: display ids plus the screen/focus/IME metadata. */
    fun displayJson(displayIds: List<Int>, meta: ScreenMeta, changes: JSONObject = JSONObject()): JSONObject {
        val o = JSONObject().put("displayIds", JSONArray(displayIds.distinct().sorted().take(32)))
        val metaJson = ScreenMetaCore.json(meta)
        for (key in metaJson.keys()) o.put(key, metaJson.get(key))
        return o.put("changes", changes)
    }

    /**
     * The pre-subscribe display block: display ids only. core_status is open before the subscribe step
     * (OPEN_BEFORE_SUBSCRIBE), so the focus/IME screen fields of a11y_windows stay out until the session subscribed;
     * [SCREEN_META_AFTER_SUBSCRIBE] tells why the screen fields are missing.
     */
    fun preSubscribeDisplayJson(displayIds: List<Int>): JSONObject = JSONObject()
        .put("displayIds", JSONArray(displayIds.distinct().sorted().take(32)))
        .put("screenMeta", SCREEN_META_AFTER_SUBSCRIBE)

    const val SCREEN_META_AFTER_SUBSCRIBE = "after_subscribe"

    fun json(process: JSONObject, runtimeFiles: JSONObject, children: JSONObject, permissions: JSONObject,
             mail: JSONObject, skillsLock: JSONObject, ownerGit: JSONObject, display: JSONObject): JSONObject =
        JSONObject()
            .put("process", process)
            .put("runtimeFiles", runtimeFiles)
            .put("children", children)
            .put("permissions", permissions)
            .put("mail", mail)
            .put("skillsLock", skillsLock)
            .put("ownerGit", ownerGit)
            .put("display", display)

    /**
     * Reads the facts for core_status and never throws. Not read-only: it syncs the registered recipient list
     * (AiNotificationTools.syncRegistered) and its mailbox count purges expired entries. It sends nothing and grants
     * nothing. [subscribed] says the calling session passed the subscribe step: only then are the focus/IME screen
     * fields (the a11y_windows view) included.
     */
    fun read(ctx: Context, backgroundTasks: Int, procPrograms: Int, subscribed: Boolean = false): JSONObject {
        val app = ctx.applicationContext ?: ctx
        val mem = ActivityManager.MemoryInfo()
        runCatching { app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem) }
        val rt = java.lang.Runtime.getRuntime()
        val startedElapsed = Process.getStartElapsedRealtime()
        val elapsed = SystemClock.elapsedRealtime()
        val uptimeMs = (elapsed - startedElapsed).coerceAtLeast(0L)
        val nativeDir = File(app.applicationInfo.nativeLibraryDir)
        val home = File(app.filesDir, "work/home")
        val runtimes = runCatching { RuntimeHost.status(app) }.getOrDefault(JSONObject())
        val waiting = runtimes.optJSONObject("waiting")?.let { w ->
            w.keys().asSequence().count { w.optBoolean(it) }
        } ?: 0
        val bundled = runCatching { RuntimeHost.bundledTools(app) }.getOrDefault(emptySet())

        val a11yEnabled = runCatching { DeviceChecks.isAccessibilityServiceEnabled(app) }.getOrDefault(false)
        val a11yBound = AppBotA11yService.instance != null
        val overlay = runCatching { DeviceChecks.canDrawOverlays(app) }.getOrDefault(false)
        val notify = runCatching { DeviceChecks.hasNotificationPermission(app) }.getOrDefault(false)
        val shizuku = runCatching { DeviceChecks.isShizukuInstalled(app) }.getOrDefault(false)
        val battery = runCatching { DeviceChecks.isIgnoringBatteryOptimizations(app) }.getOrDefault(false)

        // Registered pairings are the recipients ai_list shows; the counts below carry no ids, names or text.
        runCatching { AiNotificationTools.syncRegistered(app) }
        val mailbox = AiNotificationTools.mailbox
        val recipients = runCatching { mailbox.recipientCount() }.getOrDefault(0)
        val leases = runCatching { mailbox.activeLeaseCount() }.getOrDefault(0)
        val wakeSet = runCatching { mailbox.anyWakeTarget() }.getOrDefault(false)
        val queued = runCatching { mailbox.queuedCount() }.getOrDefault(0)

        val gate = ClientSessions.gate
        val listVersion = gate.requiredVersion()
        val listRequired = runCatching { gate.listRequired }.getOrDefault(false)
        // The store is read only: no renewal attempt, no prompt and no GitHub request from a status call.
        val ownerGit = runCatching { OwnerGitWorkspace.loginState(app) }.getOrDefault("none")
        val display = if (subscribed) {
            val svc = AppBotA11yService.instance
            // Metadata only: focused package/window/display and the input-method window (package, bounds) when it is up.
            val screen = svc?.let { runCatching { ScreenMetaReader.read(it) }.getOrNull() } ?: NO_SCREEN_META
            // Focus and keyboard changes against the previous snapshot (also recorded from the accessibility event stream).
            val screenChanges = runCatching { ScreenMetaWatch.describe(screen, SystemClock.elapsedRealtime()) }
                .getOrDefault(JSONObject())
            displayJson(displayIds(app, svc), screen, screenChanges)
        } else {
            // Before the subscribe step: no screen read, no change history, display ids from DisplayManager only.
            preSubscribeDisplayJson(displayIds(app, null))
        }

        return json(
            processJson(Process.myPid(), processName(app), BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(),
                BuildConfig.PLAY, Build.SUPPORTED_ABIS.toList(), rt.maxMemory(), rt.totalMemory(), rt.freeMemory(),
                mem.availMem, mem.totalMem, mem.lowMemory, startedElapsed, uptimeMs, System.currentTimeMillis() - uptimeMs),
            runtimeFilesJson(nativeDir, home, runtimes.optBoolean("installed", false), bundled),
            childrenJson(waiting, backgroundTasks, procPrograms),
            permissionsJson(a11yEnabled, a11yBound, overlay, notify, shizuku, battery),
            mailJson(recipients, leases, wakeSet, queued),
            skillsLockJson(listVersion, listRequired),
            ownerGitJson(ownerGit),
            display,
        )
    }

    private fun processName(app: Context): String {
        val fallback = app.applicationInfo.processName?.takeIf { it.isNotBlank() } ?: app.packageName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { android.app.Application.getProcessName() }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return fallback
    }

    private fun displayIds(ctx: Context, svc: AppBotA11yService?): List<Int> {
        val ids = sortedSetOf<Int>()
        runCatching { ctx.getSystemService(DisplayManager::class.java)?.displays?.forEach { ids.add(it.displayId) } }
        if (svc != null) runCatching { WindowInventory.displays(svc).forEach { ids.add(it.first) } }
        if (ids.isEmpty()) ids.add(0)
        return ids.toList()
    }
}
