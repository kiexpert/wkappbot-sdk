package kr.kivilab.appbot

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Python and Node on the phone. Executables and native modules stay in the APK's read-only native library folder
 * (Android will not execute a file the app wrote); the app unpacks only the Python stdlib (data) and makes links with
 * the names Python asks for. What the code may write and start is enforced inside those binaries (runtimes/wkfs.c),
 * not here. While the service is up, one idle process of each waits for the next call.
 */
object RuntimeHost {
    private const val TAG = "AppBotRuntime"
    const val KEY_KEEP_WARM = "warm_runtimes"
    private const val OFF_FLAG = "runtimes-off"
    private const val FILL_DELAY_MS = 5_000L
    private const val PRESSURE_DELAY_MS = 60_000L

    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "appbot-runtimes").apply { isDaemon = true } }
    @Volatile private var app: Context? = null
    @Volatile private var serviceUp = false
    private var receiver: BroadcastReceiver? = null
    private val unpack = Any() // its own lock: nothing on the main thread may wait for the unpack

    @Volatile private var starting = false
    @Volatile private var lastError: String? = null
    @Volatile private var unpackMs: Long? = null
    private var check: ScheduledFuture<*>? = null // worker thread only, as is checkDelay
    private var checkDelay = FILL_DELAY_MS

    private val slots: Map<Runtime, WarmSlot<Process>> = Runtime.values().associateWith { runtime ->
        WarmSlot(start = { app?.let { ctx -> runCatching { spawn(ctx, runtime) }.onFailure { failed(runtime, it) }.getOrNull() } },
            alive = { it.isAlive }, kill = { discard(runtime, it) })
    }

    private fun failed(runtime: Runtime, error: Throwable) {
        lastError = "${runtime.command} could not start: ${error.message}"
        Log.w(TAG, lastError, error)
    }

    /** A waiting process we are done with. One that had already ended on its own says why on stderr. */
    private fun discard(runtime: Runtime, process: Process) {
        if (process.isAlive) {
            process.destroyForcibly()
            return
        }
        val said = runCatching { process.errorStream.bufferedReader().readText().takeLast(300).trim() }.getOrDefault("")
        lastError = "${runtime.command} exited ${process.exitValue()} while waiting: $said"
        Log.w(TAG, lastError!!)
    }

    private fun nativeDir(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir)

    fun installed(ctx: Context): Boolean =
        Runtime.values().all { File(nativeDir(ctx), it.launcher).isFile } && index(ctx) != null

    private fun index(ctx: Context): JSONObject? =
        runCatching { JSONObject(ctx.assets.open("runtimes/index.json").bufferedReader().use { it.readText() }) }.getOrNull()

    private fun abi(ctx: Context) = when (nativeDir(ctx).name) { "arm64" -> "arm64-v8a"; else -> nativeDir(ctx).name }

    /** The small command line tools this build stages into runtimes/bin (tools.py index keys `bin/<name>`), by name. */
    private fun toolIndex(ctx: Context): JSONObject? =
        index(ctx)?.optJSONObject("tools")?.optJSONObject(abi(ctx))

    /** The names of the bundled small tools in this build (gh, jq, rg, ...); empty when it ships none. */
    fun bundledTools(ctx: Context): Set<String> =
        toolIndex(ctx)?.keys()?.asSequence()?.filter { it.startsWith("bin/") && it.indexOf('/', 4) < 0 }
            ?.map { it.removePrefix("bin/") }?.toSet() ?: emptySet()

    /**
     * The runtimes bin link of a bundled tool (files/runtimes/bin/<name>, a link to its file in the native library
     * folder: for a guarded tool such as gh the wkguard-tool.sh script), or null when this build does not ship it.
     * Makes sure the links exist ([prepare]) before it answers.
     */
    fun bundledTool(ctx: Context, name: String): File? {
        if (name.isEmpty() || '/' in name || name == "." || name == "..") return null
        if (toolIndex(ctx)?.has("bin/$name") != true || !installed(ctx)) return null
        val root = runCatching { prepare(ctx) }.getOrNull() ?: return null
        return File(root, "bin/$name").takeIf { it.exists() }
    }

    /** Unpacks the stdlib and makes the links; redone when the runtimes or the APK's install folder change. */
    private fun prepare(ctx: Context): File = synchronized(unpack) {
        val index = index(ctx) ?: error("the runtimes are not packaged in this build")
        val root = File(ctx.filesDir, "runtimes")
        val stamp = index.getString("stamp") + " " + nativeDir(ctx).path
        val ready = File(root, ".ready")
        if (ready.isFile && ready.readText() == stamp) return@synchronized root
        val began = SystemClock.elapsedRealtime()
        root.deleteRecursively()
        val python = File(root, "python").apply { mkdirs() }
        ZipInputStream(ctx.assets.open("runtimes/python-stdlib.zip")).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = File(python, entry.name)
                require(target.canonicalPath.startsWith(python.canonicalPath + File.separator)) { "bad stdlib entry" }
                target.parentFile?.mkdirs()
                target.outputStream().use { zip.copyTo(it) }
            }
        }
        fun link(at: File, lib: String) {
            at.parentFile?.mkdirs()
            Os.symlink(File(nativeDir(ctx), lib).path, at.path)
        }
        val links = index.getJSONObject("abis").getJSONObject(abi(ctx))
        links.keys().forEach { link(File(python, it), links.getString(it)) }
        link(File(root, "bin/python3"), Runtime.PYTHON.launcher)
        link(File(root, "bin/python"), Runtime.PYTHON.launcher)
        link(File(root, "bin/node"), Runtime.NODE.launcher)
        // the small command line tools (runtimes/tools.py): each name is a link to its file in the native library folder
        index.optJSONObject("tools")?.optJSONObject(abi(ctx))?.let { tools ->
            tools.keys().forEach { link(File(root, it), tools.getString(it)) }
        }
        ready.writeText(stamp)
        unpackMs = SystemClock.elapsedRealtime() - began
        Log.i(TAG, "unpacked the runtimes in $unpackMs ms")
        root
    }

    /** The variables the launchers need, with `python3` and `node` first on PATH. Empty when not packaged. */
    fun environment(ctx: Context, workDir: File): Map<String, String> {
        if (!installed(ctx)) return emptyMap()
        val root = prepare(ctx)
        // Under the runtimes folder: wkfs.c lets node and python read there and never write; the rest of files/ is refused.
        val bundle = SystemCaBundle.ensure(root, build = buildStamp(ctx))
        return mapOf(
            "PATH" to File(root, "bin").path + ":" + (System.getenv("PATH") ?: "/system/bin"),
            "WKRT_HOME" to File(root, "python").path,
            "HOME" to ExecTool.home(ctx.filesDir).path,
            "WK_PROC" to ProcBroker.name(ctx),
        ) + SystemCaBundle.environmentFor(bundle) + toolEnvironment()
    }

    /** openssl was built for another app's folders; less may start a program unless it is told not to. */
    private fun toolEnvironment(): Map<String, String> = mapOf("OPENSSL_CONF" to "/dev/null", "LESSSECURE" to "1")

    /** The phone build and the app's last install time: a new build or an app update rewrites the certificate bundle. */
    private fun buildStamp(ctx: Context): String = runCatching {
        Build.FINGERPRINT + " " + ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
    }.getOrDefault(Build.FINGERPRINT)

    private fun spawn(ctx: Context, runtime: Runtime, script: Map<String, String> = emptyMap()): Process {
        val dir = ExecTool.workDir(ctx)
        val builder = ProcessBuilder(File(nativeDir(ctx), runtime.launcher).path, "--wait").directory(dir)
        builder.environment().putAll(environment(ctx, dir))
        builder.environment().putAll(script)
        // python3, node and wasm never get the Owner Git token variables (only the bundled gh child is handed them).
        ExecGhAuth.clear(builder.environment())
        return builder.start()
    }

    /**
     * Runs already harness-approved code in a process of its own; the answer is ShellTool's JSON plus how it started.
     * A script ([file] set) always gets a fresh process that is told its path and arguments: a waiting one cannot be.
     */
    fun execute(ctx: Context, runtime: Runtime, code: String, dir: File, timeoutSec: Long,
                args: List<String> = emptyList(), file: String? = null,
                modules: List<ExecModules.Module> = emptyList()): JSONObject {
        app = ctx.applicationContext
        if (!enabled(ctx)) return JSONObject().put("ok", false)
            .put("error", "${runtime.command} is switched off in the app's settings; nothing was run")
        if (!installed(ctx)) return JSONObject().put("ok", false)
            .put("error", "${runtime.command} is not installed in this build (arm64 phones only); nothing was run")
        val request = RuntimePolicy.request(dir.path, code)
        val began = SystemClock.elapsedRealtime()
        fun send(p: Process): Process? = runCatching { p.outputStream.use { it.write(request) }; p }.getOrElse {
            // The class only: nothing of the request may reach the log.
            Log.w(TAG, "${runtime.command} did not take the request: ${it.javaClass.name}")
            p.destroyForcibly()
            null
        }
        var how = "waiting"
        val waiting = if (file == null) slots.getValue(runtime).take() else null
        val process = waiting?.let(::send) ?: run {
            how = "fresh"
            val script = if (file == null) emptyMap()
                else buildMap {
                    put("WKRT_FILE", file)
                    put("WKRT_ARGV", ExecTool.encodeArgs(args))
                    // the judged bytes of each local module, as JSON: node-boot.js serves these instead of the disk
                    if (modules.isNotEmpty()) put("WKRT_MODULES", JSONArray(modules.map {
                        JSONObject().put("path", it.path).put("text", it.text)
                    }).toString())
                }
            val fresh = runCatching { spawn(ctx, runtime, script) }.getOrElse {
                return JSONObject().put("ok", false).put("error", "could not start ${runtime.command}: ${it.message}")
            }
            send(fresh) ?: return JSONObject().put("ok", false).put("error", "${runtime.command} did not take the request")
        }
        val out = ShellTool.collect(process, timeoutSec)
            .put("started", how).put("runtimeMs", SystemClock.elapsedRealtime() - began)
        worker.execute { fill() }
        return out
    }

    fun keepWarm(ctx: Context): Boolean =
        ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).getBoolean(KEY_KEEP_WARM, true)

    fun setKeepWarm(ctx: Context, on: Boolean) {
        app = ctx.applicationContext
        ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_KEEP_WARM, on).apply()
        worker.execute { if (on) fill() else drop() }
    }

    private fun lowMemory(ctx: Context): Boolean =
        ActivityManager.MemoryInfo().also { ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.lowMemory

    private fun powerSave(ctx: Context): Boolean = ctx.getSystemService(PowerManager::class.java).isPowerSaveMode

    private fun allowed(ctx: Context): Boolean =
        enabled(ctx) && RuntimePolicy.mayWait(installed(ctx), keepWarm(ctx), serviceUp, powerSave(ctx), lowMemory(ctx))

    /** The Settings switch, on by default. The launchers read the same file, so a call by path is refused too. */
    fun enabled(ctx: Context): Boolean = !File(ctx.filesDir, OFF_FLAG).exists()

    fun setEnabled(ctx: Context, on: Boolean) {
        app = ctx.applicationContext
        val flag = File(ctx.filesDir, OFF_FLAG)
        if (on) flag.delete() else flag.writeText("off")
        worker.execute { if (on) fill() else drop() }
    }

    /** Worker thread only. Starts what is missing and comes back later to see that it is still there. */
    private fun fill() {
        val ctx = app ?: return
        runCatching {
            val ok = allowed(ctx)
            starting = ok
            slots.values.forEach { it.fill(ok) }
        }.onFailure { lastError = it.message; Log.w(TAG, "could not start a waiting runtime", it) }
        starting = false
        checkLater()
    }

    /**
     * A failed start, a process that died and one dropped under pressure are all tried again, less and less often. The same
     * look gives waiting processes back when they may no longer wait, in case the battery saver broadcast was late or lost.
     */
    private fun checkLater() {
        check?.cancel(false)
        if (!serviceUp) return
        check = worker.schedule({
            val ctx = app ?: return@schedule
            if (slots.values.all { it.peek() != null } && allowed(ctx)) {
                lastError = null
                checkDelay = FILL_DELAY_MS
            } else if (keepWarm(ctx) && enabled(ctx) && installed(ctx)) {
                checkDelay = RuntimePolicy.nextCheckDelay(checkDelay)
                fill()
            }
        }, checkDelay, TimeUnit.MILLISECONDS)
    }

    private fun drop() = slots.values.forEach { it.drop() }

    /** Callers may be on the main thread: nothing here waits. */
    private fun dropSoon(thenCheckAgain: Boolean) {
        worker.execute {
            drop()
            check?.cancel(false)
            if (thenCheckAgain) {
                checkDelay = PRESSURE_DELAY_MS
                checkLater()
            }
        }
    }

    /** The service is up: start the waiting processes once the start-up work is over. */
    @Synchronized
    fun serviceStarted(ctx: Context) {
        val application = ctx.applicationContext
        app = application
        serviceUp = true
        if (receiver == null) {
            receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) { worker.execute { fill() } }
            }.also { application.registerReceiver(it, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)) }
        }
        worker.schedule({ fill() }, FILL_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun serviceStopped() {
        serviceUp = false
        receiver?.let { r -> runCatching { app?.unregisterReceiver(r) } }
        receiver = null
        dropSoon(thenCheckAgain = false)
    }

    /** [trimLevel] is null for onLowMemory, which has none. */
    fun memoryPressure(trimLevel: Int?) {
        Log.i(TAG, "memory pressure (trim level ${trimLevel ?: "none, low memory"}): giving back the waiting processes")
        dropSoon(thenCheckAgain = true)
    }

    fun status(ctx: Context): JSONObject {
        val index = index(ctx)
        return JSONObject()
            .put("installed", installed(ctx))
            .put("python", index?.optString("python") ?: JSONObject.NULL)
            .put("node", index?.optString("node") ?: JSONObject.NULL)
            .put("enabled", enabled(ctx))
            .put("keepWaiting", keepWarm(ctx))
            .put("waiting", JSONObject().also { o -> slots.forEach { (r, s) -> o.put(r.command, s.peek() != null) } })
            .put("waitingReason", if (slots.values.all { it.peek() != null }) JSONObject.NULL else
                RuntimePolicy.waitingReason(installed(ctx), keepWarm(ctx), serviceUp, powerSave(ctx), lowMemory(ctx),
                    starting, lastError) ?: JSONObject.NULL)
            .put("powerSave", powerSave(ctx))
            .put("unpackMs", unpackMs ?: JSONObject.NULL)
    }
}
