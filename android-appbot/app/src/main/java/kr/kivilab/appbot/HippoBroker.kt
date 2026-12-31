package kr.kivilab.appbot

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.util.UUID
import java.util.concurrent.Semaphore

/**
 * The phone's `wkhippo` command for the shells the app starts: the read-only session reader ([HippoCore]) over the
 * app's own recorded session files. The `wkhippo` link in PATH and `runtimes/bin/wkhippo` are libwkhippo.so
 * (runtimes/wkcli.c compiled again with its own name and socket variable); it sends its arguments over an abstract
 * socket and prints the answer.
 *
 * Same wire as [CliBroker] (each argument, then a NUL, then one more NUL; back: '0' (ok) or '1' (failed), then the
 * UTF-8 text) and the same bounds: peer uid checked, four requests at a time, a 64 KB request. Nothing else reaches the
 * app: every verb [HippoCore] does not answer read-only is refused there with a fixed text. This road writes nothing,
 * starts no program, reads no file but the session folder and reaches the network never.
 */
internal object HippoBroker {
    /** The environment variable of a launch's own token; `wkhippo` sends it ahead of its arguments. */
    const val TOKEN = "WKHIPPO_TOKEN"
    private val running = Semaphore(4)
    private var name: String? = null

    /** What the `wkhippo` link needs, in the environment of a shell the app starts. Starts the socket on first use. */
    fun environment(ctx: Context): Map<String, String> =
        mapOf("WKHIPPO_SOCKET" to name(ctx), TOKEN to (HippoCallers.issue() ?: "-"))

    @Synchronized
    private fun name(ctx: Context): String = name ?: run {
        val app = ctx.applicationContext
        val fresh = "wkhippo-" + UUID.randomUUID().toString()
        val server = LocalServerSocket(fresh)
        Thread({
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread({ serve(app, client) }, "appbot-hippo").apply { isDaemon = true }.start()
            }
        }, "appbot-hippo-accept").apply { isDaemon = true }.start()
        fresh.also { name = it }
    }

    private fun serve(ctx: Context, client: LocalSocket) {
        client.use {
            // the name is random, but a name is not a lock: only this app's own processes are answered
            if (runCatching { client.peerCredentials.uid }.getOrNull() != android.os.Process.myUid()) return
            if (!running.tryAcquire()) return
            try {
                client.soTimeout = 10_000
                val fields = CliBroker.readArgs(client.inputStream) ?: return
                val (text, failed) = answer(fields) { argv, scope -> HippoCore.run(SessionLogs.root(ctx), argv, scope) }
                CliBroker.writeReply(client.outputStream, text, failed)
            } catch (e: Exception) {
                Log.w("AppBotShell", "the wkhippo command was not answered", e) // no reply: the client says so
            } finally {
                running.release()
            }
        }
    }

    /**
     * The answer for one request: [fields] is the launch token and then the command line; the caller is looked up by the
     * token, and nobody for one the app did not give out. [run] is [HippoCore.run] over the session folder.
     */
    internal fun answer(fields: List<String>, run: (List<String>, CallerScope?) -> Pair<String, Boolean>): Pair<String, Boolean> =
        runCatching { run(fields.drop(1), HippoCallers.scopeOf(fields.firstOrNull())) }
            .getOrElse { "wkhippo could not read the session folder" to true }
}
