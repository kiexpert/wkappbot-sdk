package kr.kivilab.appbot

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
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
    private const val FILL_DELAY_MS = 5_000L

    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "appbot-runtimes").apply { isDaemon = true } }
    @Volatile private var app: Context? = null
    @Volatile private var serviceUp = false
    private var receiver: BroadcastReceiver? = null
    private val unpack = Any() // its own lock: nothing on the main thread may wait for the unpack

    private val slots: Map<Runtime, WarmSlot<Process>> = Runtime.values().associateWith { runtime ->
        WarmSlot(start = { app?.let { ctx -> runCatching { spawn(ctx, runtime) }.getOrNull() } },
            alive = { it.isAlive }, kill = { it.destroyForcibly() })
    }

    private fun nativeDir(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir)

    fun installed(ctx: Context): Boolean =
        Runtime.values().all { File(nativeDir(ctx), it.launcher).isFile } && index(ctx) != null

    private fun index(ctx: Context): JSONObject? =
        runCatching { JSONObject(ctx.assets.open("runtimes/index.json").bufferedReader().use { it.readText() }) }.getOrNull()

    private fun abi(ctx: Context) = when (nativeDir(ctx).name) { "arm64" -> "arm64-v8a"; else -> nativeDir(ctx).name }

    /** Unpacks the stdlib and makes the links; redone when the runtimes or the APK's install folder change. */
    private fun prepare(ctx: Context): File = synchronized(unpack) {
        val index = index(ctx) ?: error("the runtimes are not packaged in this build")
        val root = File(ctx.filesDir, "runtimes")
        val stamp = index.getString("stamp") + " " + nativeDir(ctx).path
        val ready = File(root, ".ready")
        if (ready.isFile && ready.readText() == stamp) return@synchronized root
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
        ready.writeText(stamp)
        root
    }

    /** The variables the launchers need, with `python3` and `node` first on PATH. Empty when not packaged. */
    fun environment(ctx: Context, workDir: File): Map<String, String> {
        if (!installed(ctx)) return emptyMap()
        val root = prepare(ctx)
        val certs = listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts").first { File(it).isDirectory }
        return mapOf(
            "PATH" to File(root, "bin").path + ":" + (System.getenv("PATH") ?: "/system/bin"),
            "WKRT_HOME" to File(root, "python").path,
            "SSL_CERT_DIR" to certs,
            "HOME" to workDir.path,
        )
    }

    private fun spawn(ctx: Context, runtime: Runtime): Process {
        val dir = ExecTool.workDir(ctx)
        val builder = ProcessBuilder(File(nativeDir(ctx), runtime.launcher).path, "--wait").directory(dir)
        builder.environment().putAll(environment(ctx, dir))
        return builder.start()
    }

    /** Runs already harness-approved code in a process of its own; the answer is ShellTool's JSON plus how it started. */
    fun execute(ctx: Context, runtime: Runtime, code: String, dir: File, timeoutSec: Long): JSONObject {
        app = ctx.applicationContext
        if (!installed(ctx)) return JSONObject().put("ok", false)
            .put("error", "${runtime.command} is not installed in this build (arm64 phones only); nothing was run")
        val request = RuntimePolicy.request(dir.path, code)
        val began = SystemClock.elapsedRealtime()
        fun send(p: Process): Process? = runCatching { p.outputStream.use { it.write(request) }; p }.getOrElse { p.destroyForcibly(); null }
        var how = "waiting"
        val process = slots.getValue(runtime).take()?.let(::send) ?: run {
            how = "fresh"
            val fresh = runCatching { spawn(ctx, runtime) }.getOrElse {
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

    private fun allowed(ctx: Context): Boolean {
        val memory = ActivityManager.MemoryInfo().also { ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        return RuntimePolicy.mayWait(installed(ctx), keepWarm(ctx), serviceUp,
            ctx.getSystemService(PowerManager::class.java).isPowerSaveMode, memory.lowMemory)
    }

    private fun fill() {
        val ctx = app ?: return
        runCatching { val ok = allowed(ctx); slots.values.forEach { it.fill(ok) } }
            .onFailure { Log.w(TAG, "could not start a waiting runtime: ${it.message}") }
    }

    private fun drop() = slots.values.forEach { it.drop() }

    /** Callers may be on the main thread: nothing here waits. */
    private fun dropSoon() {
        worker.execute { drop() }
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
        dropSoon()
    }

    fun memoryPressure() = dropSoon()

    fun status(ctx: Context): JSONObject {
        val index = index(ctx)
        return JSONObject()
            .put("installed", installed(ctx))
            .put("python", index?.optString("python") ?: JSONObject.NULL)
            .put("node", index?.optString("node") ?: JSONObject.NULL)
            .put("keepWaiting", keepWarm(ctx))
            .put("waiting", JSONObject().also { o -> slots.forEach { (r, s) -> o.put(r.command, s.peek() != null) } })
    }
}
