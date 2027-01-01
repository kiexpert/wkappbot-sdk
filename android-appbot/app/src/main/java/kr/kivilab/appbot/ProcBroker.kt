package kr.kivilab.appbot

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Semaphore

/**
 * The only way `subprocess` in python3 starts a program: it asks the app, which writes the request as one command
 * ([ProcCommand]), judges it like `exec bash -c` and runs it there. python3 itself still starts nothing (wkfs.c).
 * One JSON line in; `{"refused":why}` or `{"started":true}` and then the result come back. Hanging up stops the program.
 */
internal object ProcBroker {
    private const val MAX_REQUEST = 64 * 1024
    private const val MAX_RUNNING = 8
    private val running = Semaphore(MAX_RUNNING) // a program may start python3, which may start a program ...
    private var name: String? = null

    /** How many python3-requested programs are running right now (a count only, never what they are). */
    fun activeProgramCount(): Int = MAX_RUNNING - running.availablePermits()

    /** The abstract socket name the runtimes get as WK_PROC; the first call starts listening. */
    @Synchronized
    fun name(ctx: Context): String = name ?: run {
        val app = ctx.applicationContext
        val fresh = "wkproc-" + UUID.randomUUID().toString()
        val server = LocalServerSocket(fresh)
        Thread({
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread({ serve(app, client) }, "appbot-proc").apply { isDaemon = true }.start()
            }
        }, "appbot-proc-accept").apply { isDaemon = true }.start()
        fresh.also { name = it }
    }

    private fun serve(ctx: Context, client: LocalSocket) {
        client.use {
            // the name is random, but a name is not a lock: only this app's own processes are answered
            if (runCatching { client.peerCredentials.uid }.getOrNull() != android.os.Process.myUid()) return
            fun answer(line: JSONObject) = runCatching {
                client.outputStream.write((line.toString() + "\n").toByteArray(Charsets.UTF_8))
                client.outputStream.flush()
            }
            fun refuse(why: String) { answer(JSONObject().put("refused", why)) }
            if (!running.tryAcquire()) return refuse("too many programs are running at once")
            try {
                val command = try {
                    command(ctx, request(client))
                } catch (e: Exception) {
                    return refuse(e.message ?: "the request could not be read")
                }
                CoreCommandGate.refusal(ctx, command, command)?.let { return refuse(it) }
                answer(JSONObject().put("started", true))
                var process: Process? = null
                var hungUp = false
                val lock = Any()
                Thread({
                    runCatching { while (client.inputStream.read() >= 0) Unit }
                    synchronized(lock) { hungUp = true; process?.destroyForcibly() }
                }, "appbot-proc-hangup").apply { isDaemon = true }.start()
                val out = ExecTool.run(ctx, command, exact = true) { p -> synchronized(lock) { process = p; if (hungUp) p.destroyForcibly() } }
                answer(JSONObject(out))
                runCatching { client.shutdownInput() }
            } catch (e: Exception) {
                Log.w("AppBotShell", "a program python3 asked for did not run", e)
                answer(JSONObject().put("error", e.message ?: e.javaClass.simpleName))
            } finally {
                running.release()
            }
        }
    }

    private fun request(client: LocalSocket): JSONObject {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = client.inputStream.read()
            if (b < 0 || b == '\n'.code) break
            require(line.size() < MAX_REQUEST) { "the command is longer than the gate can judge" }
            line.write(b)
        }
        return JSONObject(line.toString("UTF-8"))
    }

    private fun command(ctx: Context, request: JSONObject): String {
        val argv = request.getJSONArray("argv").let { a -> List(a.length()) { a.getString(it) } }
        val env = request.optJSONObject("env")?.let { o -> o.keys().asSequence().associateWith { o.getString(it) } }.orEmpty()
        fun text(key: String) = if (request.isNull(key)) null else request.getString(key)
        return ProcCommand.build(argv, text("cwd"), ExecTool.workDir(ctx).path, env, text("input"))
    }
}
