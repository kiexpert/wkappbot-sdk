package kr.kivilab.appbot

import app.cash.quickjs.QuickJs
import org.json.JSONArray
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * One loaded JS core. QuickJs is not thread safe and must be driven from the thread that created it, so the engine lives
 * on one thread of its own and every call is a task on it. The core is plain data (a script), so it may be replaced while
 * the APK stays; retire() closes the old engine after any task already running, which lets a core retire itself from
 * inside its own call (core_check runs inside a core call and switches to the new core).
 */
class CoreRuntime(val bundle: CoreBundle, private val host: HostApi) {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "appbot-core-" + bundle.version) }
    private var js: QuickJs? = null

    private fun <T> onThread(block: () -> T): T {
        try {
            return exec.submit(Callable { block() }).get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        }
    }

    /** Evaluates the core source and runs its selftest. "" when the core is usable, else the reason it is refused. */
    fun load(): String {
        return try {
            onThread {
                val q = QuickJs.create()
                js = q
                q.set("host", HostBridge::class.java, host)
                q.evaluate(bundle.source, "core.js")
                val selftest = q.evaluate("core.selftest()", "selftest")
                val list = q.evaluate("core.toolsList()", "tools")
                if (selftest != "ok") {
                    "selftest said: $selftest"
                } else {
                    val n = try { JSONArray(list as String).length() } catch (e: Exception) { -1 }
                    if (n < 1) "core.toolsList() is not a non-empty JSON array"
                    else {
                        val runningVersion = q.evaluate("core.version()", "version") as? String
                        if (runningVersion != bundle.version)
                            "runtime version does not match verified bundle manifest"
                        else ""
                    }
                }
            }
        } catch (e: Throwable) {
            "load failed: ${e.message}"
        }
    }

    fun toolsList(): String? {
        return try {
            onThread { js?.evaluate("core.toolsList()", "tools") as? String }
        } catch (e: Throwable) {
            null
        }
    }

    fun callTool(name: String, argsJson: String): String? {
        return try {
            onThread {
                host.pending = arrayOf(name, argsJson)
                js?.evaluate("core.callTool(host.arg(0), host.arg(1))", "call") as? String
            }
        } catch (e: Throwable) {
            null
        }
    }

    /** The harness gate inside this core: the JSON verdict, or null when this core has no usable core.harness (the host then falls back). */
    fun harness(inputJson: String): String? {
        return try {
            onThread {
                host.pending = arrayOf(inputJson, "")
                js?.evaluate("core.harness(host.arg(0))", "harness") as? String
            }
        } catch (e: Throwable) {
            null
        }
    }

    /** The pre-call harness gate inside this core (core.review), with the trail.* host ops scoped to [scope] while it runs: its JSON answer, "{}" when
     *  the gate failed open, or null when this core has none (an older core: no review). */
    fun review(inputJson: String, scope: TrailScope?): String? {
        return try {
            onThread {
                host.pending = arrayOf(inputJson, "")
                host.trail = scope
                try { js?.evaluate("core.review(host.arg(0))", "review") as? String } finally { host.trail = null }
            }
        } catch (e: Throwable) {
            null
        }
    }

    /** The output stage inside this core (core.budget): JSON {text,truncated,bytes,dropped,budgetVersion}, or null when this core has none (an older core: the host falls back). */
    fun budget(inputJson: String): String? {
        return try {
            onThread {
                host.pending = arrayOf(inputJson, "")
                js?.evaluate("core.budget(host.arg(0))", "budget") as? String
            }
        } catch (e: Throwable) {
            null
        }
    }

    fun retire() {
        try {
            exec.execute {
                try { js?.close() } catch (e: Throwable) { /* a failed close only leaks the engine */ }
                js = null
            }
            exec.shutdown()
        } catch (e: Throwable) {
            // already shut down
        }
    }
}
